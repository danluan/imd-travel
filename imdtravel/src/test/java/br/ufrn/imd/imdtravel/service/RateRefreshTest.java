package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.service.FakeServices.Fault;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/** P6: a taxa guardada é renovada em segundo plano, sem nenhuma compra, pelo agendador real. */
@SpringBootTest(properties = {
        "imdtravel.cache.rate-refresh-interval=100ms",
        "imdtravel.timeouts.convert=300ms",
        "imdtravel.bonus.poll-interval=50ms",
        "imdtravel.timeouts.bonus=5s",
        "imdtravel.breaker.open-duration=50ms"   // P7: aberto, o circuito só pausa as tentativas
})
class RateRefreshTest {

    private static final FakeServices fake = new FakeServices();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path dir = Files.createTempDirectory("imdtravel-renova");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
        r.add("imdtravel.airlineshub-url", fake::url);
        r.add("imdtravel.exchange-url", fake::url);
        r.add("imdtravel.fidelity-url", fake::url);
    }

    @Autowired LastValidValueRepository values;
    @Autowired PendingBonusRepository bonuses;
    @Autowired CircuitBreakerRegistry breakers;

    @BeforeEach
    void setUp() {
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        fake.reset();
        awaitRate("5.4784");
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Test
    void semNenhumaCompraATaxaEAIdadeSaoRenovadas() {
        long before = stored().getObtainedAt();

        fake.rate("5.6", "t-novo");

        awaitRate("5.6");
        assertThat(stored().getAsOf()).isEqualTo("t-novo");
        assertThat(stored().getObtainedAt()).isGreaterThan(before);
    }

    @Test
    void renovacaoComTaxaInvalidaOuFalhaMantemAAnteriorEContinuaTentando() {
        fake.rate("-5.4784", "t-errado");
        awaitConverts(2);   // a partir daqui nenhuma renovação com a taxa boa está em andamento
        LastValidValue kept = stored();

        awaitConverts(3);
        fake.convert = Fault.ERROR_500;
        awaitConverts(3);
        fake.convert = Fault.HANG;
        awaitConverts(2);   // o timeout do /convert solta a renovação

        assertThat(stored().getAmount()).isEqualByComparingTo("5.4784");
        assertThat(stored().getObtainedAt()).isEqualTo(kept.getObtainedAt());   // a idade continua contando

        fake.reset();
        fake.rate("5.7", "t-novo");
        awaitRate("5.7");
    }

    @Test
    void reenvioDeBonusPresoNoFidelityNaoAtrasaARenovacao() {
        fake.fidelity = Fault.HANG;
        bonuses.save(new PendingBonus("cid", "tx", "ana", 350, 0));
        await().until(() -> fake.fidelityCalls.get() == 1);   // o reenvio está preso por 5 s

        awaitConverts(5);

        assertThat(fake.fidelityCalls).hasValue(1);
        bonuses.deleteAll();
    }

    private LastValidValue stored() {
        return values.findById("taxa").orElseThrow();
    }

    private void awaitRate(String rate) {
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(values.findById("taxa"))
                .hasValueSatisfying(v -> assertThat(v.getAmount()).isEqualByComparingTo(new BigDecimal(rate))));
    }

    private static void awaitConverts(int more) {
        int target = fake.converts.get() + more;
        await().atMost(Duration.ofSeconds(3)).until(() -> fake.converts.get() >= target);
    }
}
