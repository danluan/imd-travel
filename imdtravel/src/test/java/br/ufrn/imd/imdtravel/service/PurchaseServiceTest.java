package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestClientException;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.client.dto.SellResult;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.controller.dto.BuyTicketResponse;
import br.ufrn.imd.imdtravel.domain.Degradation;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.service.exception.DeadlineExceededException;
import br.ufrn.imd.imdtravel.service.exception.FlightNotFoundException;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;
import br.ufrn.imd.imdtravel.service.exception.SoldOutException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;

@ExtendWith(MockitoExtension.class)
class PurchaseServiceTest {

    private static final String FLIGHT = "IMD100";
    private static final String DAY = "2026-12-01";
    private static final String USER = "ana";
    private static final String CID = "cid-1";

    @Mock AirlinesHubClient airlines;
    @Mock ExchangeClient exchange;
    @Mock BonusService bonusService;
    @Mock SaleService saleService;
    @Mock CacheService cache;   // sem valor guardado, a menos que o teste diga o contrário

    private final RateValidator rateValidator =
        new RateValidator(new BigDecimal("5.0"), new BigDecimal("6.0"));
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
private PurchaseService service;

    @BeforeEach
    void setUp() {
        service = serviceWithTotal(Duration.ofSeconds(5));
    }

    private PurchaseService serviceWithTotal(Duration total) {
        ImdTravelProperties props = new ImdTravelProperties(null, null, null, null,
                new ImdTravelProperties.Deadline(total, Duration.ofMillis(300)),
                new ImdTravelProperties.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(1),
                        Duration.ofMillis(2500), Duration.ofSeconds(2), Duration.ofMillis(500),
                        Duration.ofMillis(3300), Duration.ofSeconds(30)),
                null, null, null, null);
        return new PurchaseService(airlines, exchange, bonusService, saleService, rateValidator, cache,
                breakers, props);
    }

    /** Faz o registro da venda devolver um bônus pendente de "amount" pontos. */
    private PendingBonus bonusGravado(String tx, int amount) {
        PendingBonus pending = new PendingBonus(CID, tx, USER, amount, 0);
        when(saleService.recordWithBonus(eq(CID), eq(tx), eq(FLIGHT), eq(DAY), eq(USER),
                any(), any(), any(Instant.class), eq(amount))).thenReturn(pending);
        return pending;
    }

    private FlightInfo flightInfo(String price) {
        return new FlightInfo(FLIGHT, DAY, new BigDecimal(price), 20);
    }

    private ExchangeRate rate() {
        return new ExchangeRate(new BigDecimal("5.4784"), "2026-11-23T20:00:00Z");
    }

    @Test
    void caminhoFelizChamaNaOrdemECalculaValores() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY)).thenReturn(new SellResult("tx-1", 19));
        PendingBonus pending = bonusGravado("tx-1", 350);
        when(bonusService.tryCredit(eq(pending), any(Deadline.class))).thenReturn(true);

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        InOrder order = inOrder(airlines, exchange, saleService, bonusService);
        order.verify(airlines).getFlight(FLIGHT, DAY);
        order.verify(exchange).getRate();
        order.verify(airlines).sell(FLIGHT, DAY);
        // P5: a venda e o bônus são gravados ANTES de falar com o Fidelity
        order.verify(saleService).recordWithBonus(eq(CID), eq("tx-1"), eq(FLIGHT), eq(DAY), eq(USER),
                eq(new BigDecimal("350.50")), eq(new BigDecimal("1920.18")), any(Instant.class), eq(350));
        order.verify(bonusService).tryCredit(eq(pending), any(Deadline.class));

        assertThat(resp.transactionId()).isEqualTo("tx-1");
        assertThat(resp.flight()).isEqualTo(FLIGHT);
        assertThat(resp.day()).isEqualTo(DAY);
        assertThat(resp.user()).isEqualTo(USER);
        assertThat(resp.valueUSD()).isEqualByComparingTo("350.50");
        assertThat(resp.valueBRL()).isEqualByComparingTo("1920.18");
        assertThat(resp.rate()).isEqualByComparingTo("5.4784");
        assertThat(resp.rateAsOf()).isEqualTo("2026-11-23T20:00:00Z");
        assertThat(resp.bonus()).isEqualTo(350);
        assertThat(resp.degraded()).isFalse();
        assertThat(resp.degradations()).isEmpty();
    }

    @Test
    void bonusArredondaParaBaixo() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("99.99"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY)).thenReturn(new SellResult("tx-2", 18));
        PendingBonus pending = bonusGravado("tx-2", 99);
        when(bonusService.tryCredit(eq(pending), any(Deadline.class))).thenReturn(true);

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        assertThat(resp.bonus()).isEqualTo(99);
    }

    @Test
    void falhaNoFlightNaoChamaMaisNada() {
        when(airlines.getFlight(FLIGHT, DAY)).thenThrow(new FlightNotFoundException(FLIGHT, DAY));

        assertThatThrownBy(() -> service.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(FlightNotFoundException.class);

        verify(airlines, never()).sell(anyString(), anyString());
        verifyNoInteractions(exchange, bonusService, saleService);
    }

    @Test
    void falhaNoConvertNaoChamaSellNemRecord() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenThrow(new RestClientException("exchange fora do ar"));

        assertThatThrownBy(() -> service.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(RestClientException.class);

        verify(airlines, never()).sell(anyString(), anyString());
        verifyNoInteractions(bonusService, saleService);
    }

    @Test
    void falhaNoSellNaoChamaFidelityNemRecord() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY)).thenThrow(new SoldOutException(FLIGHT, DAY));

        assertThatThrownBy(() -> service.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(SoldOutException.class);

        verifyNoInteractions(bonusService, saleService);
    }

    @Test
    void falhaNoFidelityNaoDerrubaACompraEDeclaraBonusPendente() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY)).thenReturn(new SellResult("tx-3", 17));
        PendingBonus pending = bonusGravado("tx-3", 350);
        when(bonusService.tryCredit(eq(pending), any(Deadline.class))).thenReturn(false);

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        assertThat(resp.transactionId()).isEqualTo("tx-3");
        assertThat(resp.bonus()).isEqualTo(350);
        assertThat(resp.degraded()).isTrue();
        assertThat(resp.degradations()).containsExactly(Degradation.BONUS_PENDING);
    }

    @Test
    void taxaInvalidaNaoVendeNemGravaNada() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(new ExchangeRate(BigDecimal.ZERO, "2026-11-23T20:00:00Z"));

        assertThatThrownBy(() -> service.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(InvalidRateException.class);

        verify(airlines, never()).sell(anyString(), anyString());
        verifyNoInteractions(bonusService, saleService);
    }
    @Test
    void vendaIncertaResponde200ComSaleUncertainENaoRepeteOSell() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY))
                .thenThrow(new SaleUncertainException(FLIGHT, DAY, new IOException("sem resposta")));

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        assertThat(resp.transactionId()).isNull();
        assertThat(resp.degraded()).isTrue();
        assertThat(resp.degradations()).containsExactly(Degradation.SALE_UNCERTAIN);
        assertThat(resp.bonus()).isZero();
        verify(airlines, times(1)).sell(FLIGHT, DAY);
        verify(saleService).recordUncertain(eq(CID), eq(FLIGHT), eq(DAY), eq(USER),
                eq(new BigDecimal("350.50")), eq(new BigDecimal("1920.18")), any(Instant.class));
        verify(saleService, never()).recordWithBonus(any(), any(), any(), any(), any(), any(), any(), any(), anyInt());
        verifyNoInteractions(bonusService);
    }

    // --- P6 ------------------------------------------------------------------------------------

    @Test
    void valoresAtuaisSaoGuardadosENadaEDeclarado() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(rate());
        when(airlines.sell(FLIGHT, DAY)).thenReturn(new SellResult("tx-1", 19));
        PendingBonus pending = bonusGravado("tx-1", 350);
        when(bonusService.tryCredit(eq(pending), any(Deadline.class))).thenReturn(true);

        assertThat(service.buy(FLIGHT, DAY, USER, CID).degradations()).isEmpty();

        verify(cache).savePrice(FLIGHT, DAY, new BigDecimal("350.50"));
        verify(cache).saveRate(rate());
        verify(cache, never()).findPrice(any(), any());
        verify(cache, never()).findRate();
    }

    @Test
    void taxaInvalidaUsaAGuardadaENuncaEGuardada() {
        when(airlines.getFlight(FLIGHT, DAY)).thenReturn(flightInfo("350.50"));
        when(exchange.getRate()).thenReturn(new ExchangeRate(new BigDecimal("54784"), "t-errado"));
        when(cache.findRate()).thenReturn(Optional.of(rate()));
        when(airlines.sell(FLIGHT, DAY)).thenReturn(new SellResult("tx-1", 19));
        PendingBonus pending = bonusGravado("tx-1", 350);
        when(bonusService.tryCredit(eq(pending), any(Deadline.class))).thenReturn(true);

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        assertThat(resp.degradations()).containsExactly(Degradation.RATE_CACHED);
        assertThat(resp.rate()).isEqualByComparingTo("5.4784");
        assertThat(resp.rateAsOf()).isEqualTo(rate().asOf());
        assertThat(resp.valueBRL()).isEqualByComparingTo("1920.18");
        verify(cache, never()).saveRate(any());
    }

    @Test
    void voo404NaoConsultaOPrecoGuardado() {
        when(airlines.getFlight(FLIGHT, DAY)).thenThrow(new FlightNotFoundException(FLIGHT, DAY));

        assertThatThrownBy(() -> service.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(FlightNotFoundException.class);

        verify(cache, never()).findPrice(any(), any());
        verify(cache, never()).fetchPriceInBackground(any(), any());
    }

    @Test
    void valoresGuardadosEVendaIncertaSaoDeclaradosJuntos() {
        when(airlines.getFlight(FLIGHT, DAY)).thenThrow(new RestClientException("airlineshub lento"));
        when(cache.findPrice(FLIGHT, DAY)).thenReturn(Optional.of(new BigDecimal("350.50")));
        when(exchange.getRate()).thenThrow(new RestClientException("exchange fora do ar"));
        when(cache.findRate()).thenReturn(Optional.of(rate()));
        when(airlines.sell(FLIGHT, DAY))
                .thenThrow(new SaleUncertainException(FLIGHT, DAY, new IOException("sem resposta")));

        BuyTicketResponse resp = service.buy(FLIGHT, DAY, USER, CID);

        assertThat(resp.degradations()).containsExactly(
                Degradation.FLIGHT_CACHED, Degradation.RATE_CACHED, Degradation.SALE_UNCERTAIN);
    }

    // --- P7 ------------------------------------------------------------------------------------

    @Test
    void prazoEsgotadoNaoContaComoFalhaDaDependencia() {
        PurchaseService semPrazo = serviceWithTotal(Duration.ofMillis(100));   // menor que a reserva

        assertThatThrownBy(() -> semPrazo.buy(FLIGHT, DAY, USER, CID))
                .isInstanceOf(DeadlineExceededException.class);

        verifyNoInteractions(airlines);
        assertThat(breakers.circuitBreaker("flight").getMetrics().getNumberOfBufferedCalls()).isZero();
    }
}
