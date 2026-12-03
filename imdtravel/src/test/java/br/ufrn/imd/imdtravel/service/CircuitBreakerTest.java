package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.fasterxml.jackson.databind.JsonNode;

import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;
import br.ufrn.imd.imdtravel.service.FakeServices.Fault;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P7, primeira metade: falha persistente abre o circuito e, aberto, nada mais chega à dependência
 * e a compra responde na hora. O circuito fica aberto por 1 h e as tarefas de segundo plano são
 * chamadas pelo teste: nada aqui depende do relógio. A volta sozinha está no CircuitRecoveryTest.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "imdtravel.breaker.open-duration=1h",
        "imdtravel.cache.rate-refresh-interval=1h",
        "imdtravel.bonus.poll-interval=1h"
})
class CircuitBreakerTest {

    private static final int FAILURES_TO_OPEN = 5;   // mínimo de chamadas do circuito
    private static final FakeServices fake = new FakeServices();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path dir = Files.createTempDirectory("imdtravel-p7");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
        r.add("imdtravel.airlineshub-url", fake::url);
        r.add("imdtravel.exchange-url", fake::url);
        r.add("imdtravel.fidelity-url", fake::url);
    }

    private static boolean started;

    @Autowired TestRestTemplate http;
    @Autowired CircuitBreakerRegistry breakers;
    @Autowired CacheService cache;
    @Autowired BonusService bonusService;
    @Autowired LastValidValueRepository values;
    @Autowired SaleRepository sales;
    @Autowired PendingBonusRepository bonuses;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean JsonLogger logger;

    @BeforeEach
    void setUp() {
        if (!started) {
            await().until(() -> values.existsById("taxa"));   // espera a renovação da subida
            started = true;
        }
        // O contexto é compartilhado: zera o circuito que o teste anterior deixou aberto.
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        fake.reset();
        buy(201);   // guarda o preço e a taxa
        sales.deleteAll();
        bonuses.deleteAll();
        // Começa a contar do zero, sem os sucessos da compra acima.
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        fake.reset();
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    // --- /flight -----------------------------------------------------------------------------

    @Test
    void flightPenduradoAbreOCircuitoEACompraPassaAResponderNaHora() {
        fake.flight = Fault.HANG;
        for (int i = 0; i < FAILURES_TO_OPEN; i++) {
            assertThat(state("flight")).isEqualTo(State.CLOSED);
            assertThat(timedBuyMs("FLIGHT_CACHED")).isGreaterThanOrEqualTo(1000);   // esgota o timeout
        }
        assertOpenAndLogged("flight");
        int before = fake.flights.get();

        for (int i = 0; i < 10; i++) {
            assertThat(timedBuyMs("FLIGHT_CACHED")).isLessThan(1000);   // não esperou o /flight
        }

        assertThat(fake.flights).hasValue(before);
        assertThat(state("convert")).isEqualTo(State.CLOSED);   // um circuito não afeta os outros
        assertThat(state("sell")).isEqualTo(State.CLOSED);
    }

    @Test
    void flightSemPrecoTambemAbreOCircuito() {
        fake.flightBody = "{\"flight\":\"IMD100\",\"day\":\"2026-12-01\",\"seatsAvailable\":20}";
        buyTimes(FAILURES_TO_OPEN, 201);
        assertOpenAndLogged("flight");
    }

    @Test
    void flightAbertoSemPrecoGuardadoRecusaSemVender() {
        fake.flight = Fault.ERROR_500;
        buyTimes(FAILURES_TO_OPEN, 201);
        values.deleteById("preco|IMD100|2026-12-01");

        assertRefusedWithoutSelling(fake.flights);
    }

    @Test
    void voosInexistentesNuncaAbremOCircuito() {
        fake.flight = Fault.NOT_FOUND;
        buyTimes(12, 404);

        assertThat(fake.flights).hasValue(12);
        assertNoFailureCounted("flight");
    }

    // --- /convert ----------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5.4784", "5478400000", "\"5,50\""})
    void taxaErradaAbreOCircuitoENadaMaisChegaAoExchange(String wrongRate) {
        fake.rate(wrongRate, "t-errado");   // Resposta: 200 com a taxa errada
        buyTimes(FAILURES_TO_OPEN, 201);
        assertOpenAndLogged("convert");
        int before = fake.converts.get();

        JsonNode body = buy(201);
        cache.refreshRate();   // a renovação em segundo plano também respeita o circuito

        assertDegradations(body, "RATE_CACHED");
        assertThat(body.get("rate").decimalValue()).isEqualByComparingTo("5.4784");
        assertThat(fake.converts).hasValue(before);
    }

    @Test
    void renovacaoDaTaxaAbreOCircuitoMesmoSemCompras() {
        fake.rate("0", "t-errado");
        for (int i = 0; i < FAILURES_TO_OPEN + 3; i++) {
            cache.refreshRate();
        }

        assertOpenAndLogged("convert");
        assertThat(fake.converts).hasValue(FAILURES_TO_OPEN);
    }

    @Test
    void convertAbertoComTaxaVencidaRecusaSemVender() {
        fake.convert = Fault.ERROR_500;
        buyTimes(FAILURES_TO_OPEN, 201);
        values.save(new LastValidValue("taxa", new BigDecimal("5.5"), "t", System.currentTimeMillis() - 300_001));

        assertRefusedWithoutSelling(fake.converts);
    }

    // --- /sell -------------------------------------------------------------------------------

    @Test
    void vendasIncertasAbremOCircuitoEAProximaCompraERecusadaSemVenderNemGravar() {
        fake.sell = Fault.CUT;   // Omissão: cada uma pode ter vendido
        buyTimes(FAILURES_TO_OPEN, 200);
        assertOpenAndLogged("sell");
        assertThat(sales.count()).isEqualTo(FAILURES_TO_OPEN);   // as incertas ficam gravadas

        for (int i = 0; i < 3; i++) {
            assertThat(buy(503).get("error").asText()).isEqualTo("dependency-unavailable");
        }

        assertThat(fake.sells).hasValue(FAILURES_TO_OPEN);
        assertThat(sales.count()).isEqualTo(FAILURES_TO_OPEN);
        assertThat(bonuses.count()).isZero();
    }

    @Test
    void pedidoRecusadoCom400NaoAbreOCircuitoParaOsOutros() {
        fake.flight = Fault.BAD_REQUEST;
        buyTimes(FAILURES_TO_OPEN * 2, 201);   // com o preço guardado

        assertThat(fake.flights).hasValue(FAILURES_TO_OPEN * 2);   // nenhuma chamada foi recusada
    }

    @Test
    void erroHttpDoSellTambemAbreOCircuito() {
        fake.sell = Fault.ERROR_500;
        buyTimes(FAILURES_TO_OPEN, 200);   // venda incerta
        buy(503);
        assertThat(fake.sells).hasValue(FAILURES_TO_OPEN);
    }

    @Test
    void voosEsgotadosNuncaAbremOCircuito() {
        fake.sell = Fault.SOLD_OUT;
        buyTimes(12, 409);

        assertThat(fake.sells).hasValue(12);
        assertNoFailureCounted("sell");
    }

    // --- /bonus ------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(names = {"CUT", "ERROR_500"})
    void fidelityForaAbreOCircuitoEACompraConcluiSemEsperarPorEle(Fault fault) {
        fake.fidelity = fault;
        for (int i = 0; i < FAILURES_TO_OPEN; i++) {
            assertDegradations(buy(201), "BONUS_PENDING");
        }
        assertOpenAndLogged("bonus");

        assertDegradations(buy(201), "BONUS_PENDING");

        assertThat(fake.fidelityCalls).hasValue(FAILURES_TO_OPEN);
        assertThat(sales.count()).isEqualTo(FAILURES_TO_OPEN + 1);
        PendingBonus refused = bonuses.findAll().get(FAILURES_TO_OPEN);
        assertThat(refused.getStatus()).isEqualTo(BonusStatus.PENDING);
        assertThat(refused.isUncertain()).isFalse();   // com certeza não foi enviado
    }

    @Test
    void bonusRecusadoEsperaOCircuitoEEntraUmaVezSemConferirNoPoints() {
        breakers.circuitBreaker("bonus").transitionToOpenState();
        assertDegradations(buy(201), "BONUS_PENDING");

        resend(5);   // circuito ainda aberto: nada sai e o bônus não se perde
        assertThat(fake.fidelityCalls).hasValue(0);
        PendingBonus waiting = bonuses.findAll().get(0);
        assertThat(waiting.getStatus()).isEqualTo(BonusStatus.PENDING);
        assertThat(waiting.isUncertain()).isFalse();
        assertThat(waiting.getAttempts()).isZero();   // recusa não aumenta a espera

        breakers.circuitBreaker("bonus").transitionToHalfOpenState();
        resend(3);

        assertThat(bonuses.findAll().get(0).getStatus()).isEqualTo(BonusStatus.CREDITED);
        assertThat(fake.credits).hasSize(1);
        assertThat(fake.fidelityCalls).hasValue(1);   // um POST /bonus, nenhum /points
    }

    @Test
    void bonusIncertoEConferidoMesmoComOCircuitoAberto() {
        fake.fidelity = Fault.LOST_ANSWER;
        buy(201);                                   // creditado, mas a resposta se perdeu
        fake.fidelity = Fault.CUT;
        buy(201);                                   // não creditado, e o IMDTravel não sabe
        fake.fidelity = Fault.NONE;
        breakers.circuitBreaker("bonus").transitionToOpenState();

        resend(4);   // conferências no /points; o envio do segundo é recusado

        assertThat(bonuses.findAll()).extracting(PendingBonus::getStatus)
                .containsExactly(BonusStatus.CREDITED, BonusStatus.PENDING);
        assertThat(bonuses.findAll().get(1).isUncertain()).isFalse();   // ausente e não reenviado
        assertThat(fake.credits).hasSize(1);

        breakers.circuitBreaker("bonus").transitionToHalfOpenState();
        resend(3);

        assertThat(bonuses.findAll()).allMatch(b -> b.getStatus() == BonusStatus.CREDITED);
        assertThat(fake.credits).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    void comOCircuitoAbertoOReenvioParaNoPrimeiroRecusado() {
        breakers.circuitBreaker("bonus").transitionToOpenState();
        buyTimes(3, 201);
        long refusedBefore = breakers.circuitBreaker("bonus").getMetrics().getNumberOfNotPermittedCalls();

        resend(1);

        assertThat(breakers.circuitBreaker("bonus").getMetrics().getNumberOfNotPermittedCalls())
                .isEqualTo(refusedBefore + 1);
    }

    // --- apoio ---------------------------------------------------------------------------------

    private JsonNode buy(int expectedStatus) {
        ResponseEntity<JsonNode> resp = http.postForEntity("/buyTicket",
                Map.of("flight", "IMD100", "day", "2026-12-01", "user", "ana"), JsonNode.class);
        assertThat(resp.getStatusCode().value()).isEqualTo(expectedStatus);
        return resp.getBody();
    }

    private void buyTimes(int times, int expectedStatus) {
        for (int i = 0; i < times; i++) {
            buy(expectedStatus);
        }
    }

    private long timedBuyMs(String... degradations) {
        long start = System.nanoTime();
        JsonNode body = buy(201);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertDegradations(body, degradations);
        return ms;
    }

    /** Roda o reenvio com todos os bônus já na hora de tentar. */
    private void resend(int times) {
        for (int i = 0; i < times; i++) {
            jdbc.update("UPDATE pending_bonus SET next_attempt_at = 0");
            bonusService.processPending();
        }
    }

    private State state(String name) {
        return breakers.circuitBreaker(name).getState();
    }

    private void assertOpenAndLogged(String name) {
        assertThat(state(name)).isEqualTo(State.OPEN);
        verify(logger).log("circuito.mudou", 0, Map.of("nome", name, "de", "CLOSED", "para", "OPEN"));
    }

    private void assertNoFailureCounted(String name) {
        assertThat(state(name)).isEqualTo(State.CLOSED);
        assertThat(breakers.circuitBreaker(name).getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(breakers.circuitBreaker(name).getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(10);
    }

    private void assertRefusedWithoutSelling(AtomicInteger dependencyCalls) {
        int calls = dependencyCalls.get();
        int sells = fake.sells.get();
        long recorded = sales.count();
        assertThat(buy(503).get("error").asText()).isEqualTo("dependency-unavailable");
        assertThat(dependencyCalls).hasValue(calls);
        assertThat(fake.sells).hasValue(sells);
        assertThat(sales.count()).isEqualTo(recorded);
    }

    private static void assertDegradations(JsonNode body, String... expected) {
        assertThat(body.get("degraded").asBoolean()).isEqualTo(expected.length > 0);
        assertThat(body.get("degradations")).extracting(JsonNode::asText).containsExactly(expected);
    }
}
