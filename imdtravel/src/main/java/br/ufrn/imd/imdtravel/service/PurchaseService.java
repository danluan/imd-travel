package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.CallTimeout;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.FidelityClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.client.dto.SellResult;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.controller.dto.BuyTicketResponse;

/**
 * Orquestra a compra: 4 chamadas síncronas, em ordem, sem paralelismo (R-02).
 *
 * P1: a compra tem um orçamento de tempo (Deadline); cada chamada recebe como
 * timeout o menor valor entre o configurado para ela e o que resta do orçamento.
 * P2: a taxa é validada antes de qualquer cálculo ou venda.
 *
 * Sem @Transactional aqui (D-07): o pool do SQLite tem 1 conexão, e uma transação
 * aberta durante o /sell serializaria todas as compras. A transação cobre só o save.
 */
@Service
public class PurchaseService {

    private final AirlinesHubClient airlines;
    private final ExchangeClient exchange;
    private final FidelityClient fidelity;
    private final SaleService saleService;
    private final RateValidator rateValidator;
    private final ImdTravelProperties.Deadline deadlineConfig;
    private final ImdTravelProperties.Timeouts timeouts;

    public PurchaseService(AirlinesHubClient airlines, ExchangeClient exchange,
                           FidelityClient fidelity, SaleService saleService,
                           RateValidator rateValidator, ImdTravelProperties props) {
        this.airlines = airlines;
        this.exchange = exchange;
        this.fidelity = fidelity;
        this.saleService = saleService;
        this.rateValidator = rateValidator;
        this.deadlineConfig = props.deadline();
        this.timeouts = props.timeouts();
    }

    public BuyTicketResponse buy(String flight, String day, String user, String correlationId) {
        // P1: o prazo começa a contar aqui; o filtro e o controller gastam poucos ms,
        // cobertos pela reserva do orçamento.
        Deadline deadline = Deadline.start(deadlineConfig.total(), deadlineConfig.reserve());

        // 1. consulta o voo (404 -> FlightNotFoundException)
        FlightInfo info = call(deadline, timeouts.flight(), () -> airlines.getFlight(flight, day));

        // 2. taxa de câmbio (P2: validada antes de qualquer cálculo ou venda)
        ExchangeRate rate = call(deadline, timeouts.convert(), exchange::getRate);
        BigDecimal validRate = rateValidator.validate(rate);

        // 3. efetiva a venda (409 -> SoldOutException)
        SellResult sell = call(deadline, timeouts.sell(), () -> airlines.sell(flight, day));

        // 4. cálculos
        BigDecimal valueUSD = info.priceUSD();
        BigDecimal valueBRL = valueUSD.multiply(validRate).setScale(2, RoundingMode.HALF_UP);
        int bonus = valueUSD.setScale(0, RoundingMode.FLOOR).intValueExact();

        // 5. bônus de fidelidade (ainda no caminho crítico; o P5 vai tirá-lo daqui)
        call(deadline, timeouts.bonus(), () -> fidelity.addBonus(user, bonus));

        // 6. registro local: só depois do passo 5 (defeito observado na Parte 1; o P5 trata)
        saleService.record(correlationId, sell.transactionId(), flight, day, user,
                valueUSD, valueBRL, Instant.now());

        return new BuyTicketResponse(sell.transactionId(), flight, day, user,
                valueUSD, valueBRL, validRate, rate.asOf(), bonus);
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