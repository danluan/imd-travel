package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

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

import com.fasterxml.jackson.databind.JsonNode;

import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.domain.SaleStatus;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;
import br.ufrn.imd.imdtravel.service.FakeServices.Fault;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P6 de ponta a ponta, com os parâmetros padrão: POST /buyTicket real, SQLite real e
 * dependências falsas em HTTP. A renovação em segundo plano fica parada (RateRefreshTest).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "imdtravel.cache.rate-refresh-interval=1h",
        "imdtravel.bonus.poll-interval=1h"
})
class DegradedPurchaseTest {

    private static final String RATE = "taxa";
    private static final String PRICE = "preco|IMD100|2026-12-01";
    private static final FakeServices fake = new FakeServices();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        fake.rate("0", "t");   // a renovação da subida não pode guardar nada no meio de um teste
        Path dir = Files.createTempDirectory("imdtravel-p6");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
        r.add("imdtravel.airlineshub-url", fake::url);
        r.add("imdtravel.exchange-url", fake::url);
        r.add("imdtravel.fidelity-url", fake::url);
    }

    private static boolean started;

    @Autowired TestRestTemplate http;
    @Autowired LastValidValueRepository values;
    @Autowired SaleRepository sales;
    @Autowired JdbcTemplate jdbc;
    @Autowired CircuitBreakerRegistry breakers;

    @BeforeEach
    void setUp() {
        if (!started) {
            await().until(() -> fake.converts.get() > 0);   // espera a renovação da subida
            started = true;
        }
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);   // falhas de outro teste
        fake.reset();
        values.deleteAll();
        sales.deleteAll();
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Test
    void semFalhaUsaOsValoresAtuaisENaoDeclaraDegradacao() {
        store(RATE, "5.1", "t-velho", 1_000);

        JsonNode body = buy(201);

        assertThat(body.get("rate").decimalValue()).isEqualByComparingTo("5.4784");
        assertThat(body.get("rateAsOf").asText()).isEqualTo("t-atual");
        assertDegradations(body);
    }

    // --- /flight -----------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(names = {"HANG", "CUT", "ERROR_500"})
    void flightLentoOuForaUsaOPrecoGuardado(Fault fault) {
        buy(201);   // guarda o preço
        fake.flight = fault;

        JsonNode body = buy(201);

        assertDegradations(body, "FLIGHT_CACHED");
        assertThat(body.get("valueUSD").decimalValue()).isEqualByComparingTo("350.50");
        assertThat(body.get("valueBRL").decimalValue()).isEqualByComparingTo("1920.18");
        assertThat(body.get("bonus").asInt()).isEqualTo(350);
        assertThat(sales.count()).isEqualTo(2);
    }

    @Test
    void flightSemPrecoUsaOPrecoGuardado() {
        buy(201);
        fake.flightBody = "{\"flight\":\"IMD100\",\"day\":\"2026-12-01\",\"seatsAvailable\":20}";

        assertDegradations(buy(201), "FLIGHT_CACHED");
    }

    @Test
    void precoVencidoNaoEUsadoENadaEVendido() {
        fake.flight = Fault.ERROR_500;

        store(PRICE, "350.50", null, Duration.ofMinutes(59).toMillis());
        assertDegradations(buy(201), "FLIGHT_CACHED");

        store(PRICE, "350.50", null, Duration.ofMinutes(60).toMillis() + 1);
        assertFailsWithoutSelling();
    }

    /** Sistema recém-instalado: sem plano B, a compra espera mais pelo /flight, dentro do prazo. */
    @Test
    void semPrecoGuardadoACompraEsperaOFlightLentoEConclui() {
        FakeServices.lateMs = 3000;   // a janela padrão do cenario.sh tempo
        fake.flight = Fault.LATE;

        long start = System.nanoTime();
        JsonNode body = buy(201);

        assertDegradations(body);   // a resposta é a atual, só demorou
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5000);
    }

    /** Janela maior que o prazo: a 1ª compra não tem como, mas o preço chega para as próximas. */
    @Test
    void precoQueChegaTardeDemaisServeParaAsProximasCompras() {
        FakeServices.lateMs = 4500;
        fake.flight = Fault.LATE;
        assertFailsWithoutSelling();

        await().atMost(Duration.ofSeconds(15)).until(() -> values.findById(PRICE).isPresent());

        assertDegradations(buy(201), "FLIGHT_CACHED");
        assertThat(fake.flights).hasValue(3);   // 2 compras e uma única busca em segundo plano
    }

    @Test
    void precoDeOutroDiaNaoEUsado() {
        store("preco|IMD100|2026-12-02", "362.75", null, 0);
        fake.flight = Fault.ERROR_500;

        assertFailsWithoutSelling();
    }

    @Test
    void vooInexistenteContinua404MesmoComPrecoGuardado() {
        buy(201);
        fake.flight = Fault.NOT_FOUND;

        assertThat(buy(404).get("error").asText()).isEqualTo("not-found");
        assertThat(fake.sells).hasValue(1);
    }

    // --- /convert ----------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5.4784", "5478400000", "\"5,50\"", "\"NaN\"", "\"abc\"", "\"\"", "null"})
    void taxaErradaUsaAUltimaValidaENaoEGuardada(String wrongRate) {
        buy(201);   // guarda a taxa
        fake.rate(wrongRate, "t-errado");

        JsonNode body = buy(201);

        assertDegradations(body, "RATE_CACHED");
        assertThat(body.get("rate").decimalValue()).isEqualByComparingTo("5.4784");
        assertThat(body.get("rateAsOf").asText()).isEqualTo("t-atual");
        assertThat(body.get("valueBRL").decimalValue()).isEqualByComparingTo("1920.18");
        assertThat(values.findById(RATE).orElseThrow().getAmount()).isEqualByComparingTo("5.4784");
    }

    @ParameterizedTest
    @EnumSource(names = {"HANG", "CUT", "ERROR_500"})
    void convertLentoOuForaUsaATaxaGuardada(Fault fault) {
        buy(201);
        fake.convert = fault;

        assertDegradations(buy(201), "RATE_CACHED");
    }

    @Test
    void taxaVencidaNaoEUsadaENadaEVendido() {
        fake.rate("0", "t-errado");

        store(RATE, "5.5", "t", Duration.ofMinutes(5).toMillis() - 10_000);
        assertDegradations(buy(201), "RATE_CACHED");

        store(RATE, "5.5", "t", Duration.ofMinutes(5).toMillis() + 1);
        assertFailsWithoutSelling();
    }

    // --- sem valor guardado, degradações juntas e volta ao normal ------------------------------

    @Test
    void semValorGuardadoOErroPropagaSemVender() {
        fake.flight = Fault.HANG;
        assertFailsWithoutSelling();

        fake.flight = Fault.NONE;
        fake.rate("\"abc\"", "t-errado");
        assertFailsWithoutSelling();
    }

    /** P4: sem confirmação legível do /sell, a venda pode ter acontecido. */
    @Test
    void sellCom500RespondeVendaIncertaEGravaComoTal() {
        fake.sell = Fault.ERROR_500;

        assertDegradations(buy(200), "SALE_UNCERTAIN");
        assertThat(sales.findAll()).singleElement()
                .satisfies(s -> assertThat(s.getStatus()).isEqualTo(SaleStatus.UNCERTAIN));
    }

    @Test
    void degradacoesSeAcumulamNaVendaConfirmada() {
        buy(201);
        fake.flight = Fault.CUT;
        fake.rate("0", "t-errado");
        fake.fidelity = Fault.CUT;

        JsonNode body = buy(201);

        assertDegradations(body, "FLIGHT_CACHED", "RATE_CACHED", "BONUS_PENDING");
        assertThat(body.get("transactionId").asText()).isEqualTo("tx");
    }

    /** Também é o pior caso da P1: três chamadas seguidas esgotam os seus timeouts. */
    @Test
    void vendaIncertaDeclaraTambemOsValoresGuardadosEContinua200DentroDoPrazo() {
        buy(201);
        fake.flight = fake.convert = fake.sell = Fault.HANG;

        long start = System.nanoTime();
        JsonNode body = buy(200);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertDegradations(body, "FLIGHT_CACHED", "RATE_CACHED", "SALE_UNCERTAIN");
        assertThat(body.get("transactionId").isNull()).isTrue();
        assertThat(ms).isLessThan(5000);
        assertThat(fake.sells).hasValue(2);   // um por compra: o /sell incerto não é repetido
    }

    @Test
    void depoisDasFalhasACompraVoltaAUsarOsValoresAtuais() {
        buy(201);
        fake.flight = Fault.CUT;
        fake.convert = Fault.CUT;
        assertDegradations(buy(201), "FLIGHT_CACHED", "RATE_CACHED");

        fake.reset();
        fake.rate("5.6", "t-novo");
        JsonNode body = buy(201);

        assertDegradations(body);
        assertThat(body.get("rate").decimalValue()).isEqualByComparingTo("5.6");
    }

    @Test
    void erroNoBancoDoCacheNaoDerrubaACompra() {
        jdbc.execute("ALTER TABLE last_valid_value RENAME TO fora_do_ar");
        try {
            assertDegradations(buy(201));                        // gravar falha: a compra segue
            fake.flight = Fault.ERROR_500;
            assertThat(buy(500).get("error").asText()).isEqualTo("internal-error");   // ler falha
            assertThat(fake.sells).hasValue(1);
        } finally {
            jdbc.execute("ALTER TABLE fora_do_ar RENAME TO last_valid_value");
        }
    }

    // --- apoio ---------------------------------------------------------------------------------

    private JsonNode buy(int expectedStatus) {
        ResponseEntity<JsonNode> resp = http.postForEntity("/buyTicket",
                Map.of("flight", "IMD100", "day", "2026-12-01", "user", "ana"), JsonNode.class);
        assertThat(resp.getStatusCode().value()).isEqualTo(expectedStatus);
        return resp.getBody();
    }

    private void store(String name, String amount, String asOf, long ageMs) {
        values.save(new LastValidValue(name, new BigDecimal(amount), asOf,
                System.currentTimeMillis() - ageMs));
    }

    private void assertFailsWithoutSelling() {
        int sellsBefore = fake.sells.get();
        long salesBefore = sales.count();
        assertThat(buy(500).get("error").asText()).isEqualTo("internal-error");
        assertThat(fake.sells).hasValue(sellsBefore);
        assertThat(sales.count()).isEqualTo(salesBefore);
    }

    private static void assertDegradations(JsonNode body, String... expected) {
        assertThat(body.get("degraded").asBoolean()).isEqualTo(expected.length > 0);
        assertThat(body.get("degradations")).extracting(JsonNode::asText).containsExactly(expected);
    }
}
