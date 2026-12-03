package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.CallTimeout;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.client.dto.SellResult;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.controller.dto.BuyTicketResponse;
import br.ufrn.imd.imdtravel.domain.Degradation;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * Orquestra a compra: 4 chamadas síncronas, em ordem, sem paralelismo (R-02).
 *
 * P1: orçamento de tempo (Deadline); cada chamada recebe o menor entre o timeout
 *     configurado e o que resta do orçamento.
 * P2: a taxa é validada antes de qualquer cálculo ou venda.
 * P3: o /sell é chamado no máximo uma vez, nunca repetido.
 * P4: venda sem resposta vira resposta 200 com SALE_UNCERTAIN, e não 201 nem 500.
 * P5: venda e bônus devido são gravados juntos logo após o /sell; falha do Fidelity
 *     não derruba a compra, e o bônus pendente é reenviado pelo BonusService.
 * P6: se o /flight ou o /convert falha, a compra usa o último valor válido guardado pelo
 *     CacheService e declara a degradação. Sem preço guardado, espera o /flight por mais tempo;
 *     se nem assim houver valor, o erro propaga sem vender.
 * P7: cada chamada passa pelo seu circuito. Aberto, ele recusa na hora (CallNotPermittedException):
 *     no /flight e no /convert vale o P6; no /sell a compra é recusada, com certeza sem vender.
 *
 * Sem @Transactional aqui (D-07): a transação cobre só o save, dentro do SaleService.
 */
@Service
public class PurchaseService {

    private final AirlinesHubClient airlines;
    private final ExchangeClient exchange;
    private final BonusService bonusService;
    private final SaleService saleService;
    private final RateValidator rateValidator;
    private final CacheService cache;
    private final CircuitBreaker flightBreaker;
    private final CircuitBreaker convertBreaker;
    private final CircuitBreaker sellBreaker;
    private final ImdTravelProperties.Deadline deadlineConfig;
    private final ImdTravelProperties.Timeouts timeouts;

    public PurchaseService(AirlinesHubClient airlines, ExchangeClient exchange,
                           BonusService bonusService, SaleService saleService,
                           RateValidator rateValidator, CacheService cache,
                           CircuitBreakerRegistry breakers, ImdTravelProperties props) {
        this.airlines = airlines;
        this.exchange = exchange;
        this.bonusService = bonusService;
        this.saleService = saleService;
        this.rateValidator = rateValidator;
        this.cache = cache;
        this.flightBreaker = breakers.circuitBreaker("flight");
        this.convertBreaker = breakers.circuitBreaker("convert");
        this.sellBreaker = breakers.circuitBreaker("sell");
        this.deadlineConfig = props.deadline();
        this.timeouts = props.timeouts();
    }

    public BuyTicketResponse buy(String flight, String day, String user, String correlationId) {
        Deadline deadline = Deadline.start(deadlineConfig.total(), deadlineConfig.reserve());

        List<Degradation> degradations = new ArrayList<>();

        // 1. consulta o voo (404 -> FlightNotFoundException)
        BigDecimal valueUSD = currentOrCachedPrice(flight, day, deadline, degradations);

        // 2. taxa de câmbio (P2: validada antes de qualquer cálculo ou venda)
        ExchangeRate rate = currentOrCachedRate(deadline, degradations);

        // cálculos (não dependem do /sell)
        BigDecimal valueBRL = valueUSD.multiply(rate.rate()).setScale(2, RoundingMode.HALF_UP);
        int bonus = valueUSD.setScale(0, RoundingMode.FLOOR).intValueExact();

        // 3. efetiva a venda: UMA chamada, nunca repetida (P3). 409 -> SoldOutException.
        SellResult sell;
        try {
            sell = call(deadline, timeouts.sell(), sellBreaker, () -> airlines.sell(flight, day));
        } catch (SaleUncertainException e) {
            return uncertainSale(flight, day, user, correlationId, valueUSD, valueBRL, rate, degradations);
        }

        // 4. registro local: venda e bônus devido, na mesma transação, antes do Fidelity (P5)
        PendingBonus pending = saleService.recordWithBonus(correlationId, sell.transactionId(),
                flight, day, user, valueUSD, valueBRL, Instant.now(), bonus);

        // 5. uma tentativa de creditar o bônus; se falhar, a compra continua valendo
        if (!bonusService.tryCredit(pending, deadline)) {
            degradations.add(Degradation.BONUS_PENDING);
        }

        return new BuyTicketResponse(sell.transactionId(), flight, day, user, valueUSD, valueBRL,
                rate.rate(), rate.asOf(), bonus, !degradations.isEmpty(), degradations);
    }

    /**
     * P6: preço atual ou, se o /flight falhou, o último guardado para esse voo e dia.
     * O 404 não passa por aqui: voo inexistente é uma resposta válida, não uma falha.
     */
    private BigDecimal currentOrCachedPrice(String flight, String day, Deadline deadline,
                                            List<Degradation> degradations) {
        // Sem preço guardado não há plano B: vale a pena esperar mais, dentro do prazo da compra.
        Duration timeout = cache.hasPrice(flight, day) ? timeouts.flight() : timeouts.flightCold();
        try {
            FlightInfo info = call(deadline, timeout, flightBreaker, () -> {
                FlightInfo received = airlines.getFlight(flight, day);
                if (received == null || received.priceUSD() == null) {
                    throw new RestClientException("Resposta do /flight sem preço");
                }
                return received;
            });
            cache.savePrice(flight, day, info.priceUSD());
            return info.priceUSD();
        } catch (RestClientException | CallNotPermittedException e) {
            Optional<BigDecimal> found = cache.findPrice(flight, day);
            if (found.isEmpty() && e instanceof ResourceAccessException) {
                cache.fetchPriceInBackground(flight, day);
            }
            BigDecimal cached = found.orElseThrow(() -> e);
            degradations.add(Degradation.FLIGHT_CACHED);
            return cached;
        }
    }

    /** P6: taxa atual ou, se o /convert falhou ou mandou taxa inválida (P2), a última válida. */
    private ExchangeRate currentOrCachedRate(Deadline deadline, List<Degradation> degradations) {
        try {
            // P7: valida dentro do circuito; senão um 200 com taxa errada contaria como sucesso.
            ExchangeRate rate = call(deadline, timeouts.convert(), convertBreaker, () -> {
                ExchangeRate received = exchange.getRate();
                rateValidator.validate(received);
                return received;
            });
            cache.saveRate(rate);
            return rate;
        } catch (RestClientException | InvalidRateException | CallNotPermittedException e) {
            ExchangeRate cached = cache.findRate().orElseThrow(() -> e);
            degradations.add(Degradation.RATE_CACHED);
            return cached;
        }
    }

    /**
     * P4: não se sabe se o assento foi vendido. Registra como UNCERTAIN e responde
     * sem transactionId e sem bônus (só se credita bônus de venda confirmada).
     */
    private BuyTicketResponse uncertainSale(String flight, String day, String user,
                                            String correlationId, BigDecimal valueUSD,
                                            BigDecimal valueBRL, ExchangeRate rate,
                                            List<Degradation> degradations) {
        saleService.recordUncertain(correlationId, flight, day, user, valueUSD, valueBRL, Instant.now());
        degradations.add(Degradation.SALE_UNCERTAIN);
        return new BuyTicketResponse(null, flight, day, user, valueUSD, valueBRL,
                rate.rate(), rate.asOf(), 0, true, degradations);
    }

    /**
     * Executa a chamada com o timeout calculado pelo orçamento, ou falha sem chamar. O timeout
     * sai antes do circuito: falta de prazo da compra não é falha da dependência (P7).
     */
    private <T> T call(Deadline deadline, Duration configured, CircuitBreaker breaker, Supplier<T> action) {
        CallTimeout.set(deadline.timeoutFor(configured));
        try {
            return breaker.executeSupplier(action);
        } finally {
            CallTimeout.clear();
        }
    }
}