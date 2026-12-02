package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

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
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;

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
    private final ImdTravelProperties.Deadline deadlineConfig;
    private final ImdTravelProperties.Timeouts timeouts;

    public PurchaseService(AirlinesHubClient airlines, ExchangeClient exchange,
                           BonusService bonusService, SaleService saleService,
                           RateValidator rateValidator, ImdTravelProperties props) {
        this.airlines = airlines;
        this.exchange = exchange;
        this.bonusService = bonusService;
        this.saleService = saleService;
        this.rateValidator = rateValidator;
        this.deadlineConfig = props.deadline();
        this.timeouts = props.timeouts();
    }

    public BuyTicketResponse buy(String flight, String day, String user, String correlationId) {
        Deadline deadline = Deadline.start(deadlineConfig.total(), deadlineConfig.reserve());

        // 1. consulta o voo (404 -> FlightNotFoundException)
        FlightInfo info = call(deadline, timeouts.flight(), () -> airlines.getFlight(flight, day));

        // 2. taxa de câmbio (P2: validada antes de qualquer cálculo ou venda)
        ExchangeRate rate = call(deadline, timeouts.convert(), exchange::getRate);
        BigDecimal validRate = rateValidator.validate(rate);

        // cálculos (não dependem do /sell)
        BigDecimal valueUSD = info.priceUSD();
        BigDecimal valueBRL = valueUSD.multiply(validRate).setScale(2, RoundingMode.HALF_UP);
        int bonus = valueUSD.setScale(0, RoundingMode.FLOOR).intValueExact();

        // 3. efetiva a venda: UMA chamada, nunca repetida (P3). 409 -> SoldOutException.
        SellResult sell;
        try {
            sell = call(deadline, timeouts.sell(), () -> airlines.sell(flight, day));
        } catch (SaleUncertainException e) {
            return uncertainSale(flight, day, user, correlationId, valueUSD, valueBRL, validRate, rate);
        }

        // 4. registro local: venda e bônus devido, na mesma transação, antes do Fidelity (P5)
        PendingBonus pending = saleService.recordWithBonus(correlationId, sell.transactionId(),
                flight, day, user, valueUSD, valueBRL, Instant.now(), bonus);

        // 5. uma tentativa de creditar o bônus; se falhar, a compra continua valendo
        boolean credited = bonusService.tryCredit(pending, deadline);
        List<Degradation> degradations = credited ? List.of() : List.of(Degradation.BONUS_PENDING);

        return new BuyTicketResponse(sell.transactionId(), flight, day, user, valueUSD, valueBRL,
                validRate, rate.asOf(), bonus, !degradations.isEmpty(), degradations);
    }

    /**
     * P4: não se sabe se o assento foi vendido. Registra como UNCERTAIN e responde
     * sem transactionId e sem bônus (só se credita bônus de venda confirmada).
     */
    private BuyTicketResponse uncertainSale(String flight, String day, String user,
                                            String correlationId, BigDecimal valueUSD,
                                            BigDecimal valueBRL, BigDecimal validRate,
                                            ExchangeRate rate) {
        saleService.recordUncertain(correlationId, flight, day, user, valueUSD, valueBRL, Instant.now());
        return new BuyTicketResponse(null, flight, day, user, valueUSD, valueBRL,
                validRate, rate.asOf(), 0, true, List.of(Degradation.SALE_UNCERTAIN));
    }

    /** Executa a chamada com o timeout calculado pelo orçamento, ou falha sem chamar. */
    private <T> T call(Deadline deadline, Duration configured, Supplier<T> action) {
        CallTimeout.set(deadline.timeoutFor(configured));
        try {
            return action.get();
        } finally {
            CallTimeout.clear();
        }
    }
}