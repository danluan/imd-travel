package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;

import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;
import br.ufrn.imd.imdtravel.service.FakeServices.Fault;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.StateTransition;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P7, segunda metade: passada a espera, o circuito testa a dependência, reabre se ela ainda
 * falha e volta ao normal sozinho. Esperas curtas e agendador real; o teste só espera por estados.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "imdtravel.breaker.open-duration=200ms",
        "imdtravel.cache.rate-refresh-interval=50ms",
        "imdtravel.timeouts.bonus=500ms",
        "imdtravel.bonus.poll-interval=50ms",
        "imdtravel.bonus.retry-initial-delay=50ms",
        "imdtravel.bonus.retry-max-delay=200ms",
        "imdtravel.bonus.verify-delay=50ms"
})
class CircuitRecoveryTest {

    private static final FakeServices fake = new FakeServices();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path dir = Files.createTempDirectory("imdtravel-p7-volta");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
        r.add("imdtravel.airlineshub-url", fake::url);
        r.add("imdtravel.exchange-url", fake::url);
        r.add("imdtravel.fidelity-url", fake::url);
    }

    private static final Map<String, List<StateTransition>> transitions = Map.of(
            "flight", new CopyOnWriteArrayList<>(), "convert", new CopyOnWriteArrayList<>(),
            "sell", new CopyOnWriteArrayList<>(), "bonus", new CopyOnWriteArrayList<>());

    @BeforeAll
    static void recordTransitions(@Autowired CircuitBreakerRegistry breakers) {
        transitions.forEach((name, seen) -> breakers.circuitBreaker(name).getEventPublisher()
                .onStateTransition(e -> seen.add(e.getStateTransition())));
    }

    @Autowired TestRestTemplate http;
    @Autowired CircuitBreakerRegistry breakers;
    @Autowired LastValidValueRepository values;
    @Autowired SaleRepository sales;
    @Autowired PendingBonusRepository bonuses;

    @BeforeEach
    void setUp() {
        fake.reset();
        bonuses.deleteAll();
        sales.deleteAll();
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        buy();   // guarda o preço e a taxa
        bonuses.deleteAll();
        fake.credits.clear();
        transitions.values().forEach(List::clear);
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Test
    void semNenhumaCompraARenovacaoTestaOExchangeEACompraVoltaAUsarATaxaAtual() {
        fake.rate("0", "t-errado");
        awaitTransition("convert", StateTransition.HALF_OPEN_TO_OPEN);   // abriu, testou e reabriu

        fake.rate("5.7", "t-novo");
        awaitTransition("convert", StateTransition.HALF_OPEN_TO_CLOSED);

        assertThat(transitions.get("convert")).startsWith(StateTransition.CLOSED_TO_OPEN,
                StateTransition.OPEN_TO_HALF_OPEN, StateTransition.HALF_OPEN_TO_OPEN,
                StateTransition.OPEN_TO_HALF_OPEN);
        JsonNode body = buy().getBody();
        assertThat(body.get("degraded").asBoolean()).isFalse();
        assertThat(body.get("rate").decimalValue()).isEqualByComparingTo("5.7");
    }

    @Test
    void flightESellReabremEnquantoFalhamEVoltamComAsPropriasCompras() {
        fake.flight = fake.sell = Fault.CUT;
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            buy();
            return transitions.get("flight").contains(StateTransition.HALF_OPEN_TO_OPEN)
                    && transitions.get("sell").contains(StateTransition.HALF_OPEN_TO_OPEN);
        });

        fake.flight = fake.sell = Fault.NONE;

        await().atMost(Duration.ofSeconds(10)).until(() -> {
            ResponseEntity<JsonNode> resp = buy();
            return resp.getStatusCode().value() == 201 && !resp.getBody().get("degraded").asBoolean()
                    && state("flight") == State.CLOSED && state("sell") == State.CLOSED;
        });
    }

    @Test
    void semNovasComprasOReenvioTestaOFidelityEFechaOCircuito() {
        fake.fidelity = Fault.CUT;
        for (int i = 0; i < 6; i++) {
            assertThat(buy().getStatusCode().value()).isEqualTo(201);
        }
        assertThat(transitions.get("bonus")).contains(StateTransition.CLOSED_TO_OPEN);

        fake.fidelity = Fault.NONE;

        assertEveryBonusCreditedOnce(6);
        assertThat(state("bonus")).isEqualTo(State.CLOSED);
    }

    /** Compras e reenvio disputam as chamadas de teste enquanto o Fidelity cai e volta. */
    @Test
    void comprasSimultaneasEReenvioNaoPerdemNemDuplicamBonus() throws Exception {
        Fault[] faults = {Fault.CUT, Fault.LOST_ANSWER, Fault.ERROR_500, Fault.NONE};
        List<Future<?>> buyers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(5)) {
            for (int b = 0; b < 5; b++) {
                buyers.add(pool.submit(() -> {
                    for (int i = 0; i < 20; i++) {
                        fake.fidelity = faults[i % faults.length];
                        assertThat(buy().getStatusCode().value()).isEqualTo(201);
                        Thread.sleep(40);
                    }
                    return null;
                }));
            }
            for (Future<?> buyer : buyers) {
                buyer.get();
            }
        }
        assertThat(transitions.get("bonus")).contains(StateTransition.CLOSED_TO_OPEN);

        fake.fidelity = Fault.NONE;

        assertEveryBonusCreditedOnce(100);
    }

    // --- apoio ---------------------------------------------------------------------------------

    private ResponseEntity<JsonNode> buy() {
        return http.postForEntity("/buyTicket",
                Map.of("flight", "IMD100", "day", "2026-12-01", "user", "ana"), JsonNode.class);
    }

    private State state(String name) {
        return breakers.circuitBreaker(name).getState();
    }

    private static void awaitTransition(String name, StateTransition expected) {
        await().atMost(Duration.ofSeconds(10)).until(() -> transitions.get(name).contains(expected));
    }

    /** Cada compra tem um correlationId próprio: um crédito para cada, sem repetição. */
    private void assertEveryBonusCreditedOnce(int expected) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(bonuses.findAll())
                .hasSize(expected).allMatch(b -> b.getStatus() == BonusStatus.CREDITED));
        assertThat(fake.credits).hasSize(expected).doesNotHaveDuplicates();
    }
}
