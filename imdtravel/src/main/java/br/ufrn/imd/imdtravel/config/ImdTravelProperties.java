package br.ufrn.imd.imdtravel.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import br.ufrn.imd.imdtravel.config.ImdTravelProperties.Bonus;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties.Breaker;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties.Rate;

@ConfigurationProperties(prefix = "imdtravel")
public record ImdTravelProperties(
        String airlineshubUrl, String exchangeUrl, String fidelityUrl, String salesDir,
        @DefaultValue Deadline deadline,
        @DefaultValue Timeouts timeouts,
        @DefaultValue Cache cache,
        @DefaultValue Breaker breaker,
        @DefaultValue Bonus bonus,
        @DefaultValue Rate rate) {

    /** P1: prazo total da compra e reserva para gravar e responder. */
    public record Deadline(
            @DefaultValue("5s") Duration total,
            @DefaultValue("300ms") Duration reserve) {}

    /**
     * P1: timeout máximo de cada chamada (também limitado pelo orçamento restante).
     * P6: flightCold vale quando não há preço guardado para usar no lugar; flightBackground é o
     * da busca do preço em segundo plano, fora da compra.
     */
    public record Timeouts(
            @DefaultValue("1s") Duration flight,
            @DefaultValue("1s") Duration convert,
            @DefaultValue("2500ms") Duration sell,
            @DefaultValue("2s") Duration bonus,
            @DefaultValue("500ms") Duration connect,
            @DefaultValue("3300ms") Duration flightCold,
            @DefaultValue("30s") Duration flightBackground) {}

    /**
     * P6: idade máxima do dado guardado que pode ser usado numa compra degradada e
     * intervalo em que a taxa é renovada em segundo plano.
     */
    public record Cache(
            @DefaultValue("5m") Duration rateMaxAge,
            @DefaultValue("1h") Duration flightMaxAge,
            @DefaultValue("10s") Duration rateRefreshInterval) {}

    /** P7: circuit breaker (um por chamada, mesmos parâmetros no início). */
    public record Breaker(
            @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("10") int slidingWindowSize,
            @DefaultValue("5") int minimumCalls,
            @DefaultValue("10s") Duration openDuration,
            @DefaultValue("3") int halfOpenCalls) {}

    /** P5: reenvio do bônus pendente, com espera crescente. */
    public record Bonus(
            @DefaultValue("1s") Duration retryInitialDelay,
            @DefaultValue("30s") Duration retryMaxDelay,
            @DefaultValue("2.0") double retryMultiplier,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("2s") Duration verifyDelay) {}

/** P2: faixa de taxa aceita (contrato do Exchange: 5,00 a 6,00). */
    public record Rate(
        @DefaultValue("5.0") java.math.BigDecimal min,
        @DefaultValue("6.0") java.math.BigDecimal max) {}
}