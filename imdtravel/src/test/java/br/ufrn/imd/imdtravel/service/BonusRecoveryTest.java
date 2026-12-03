package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.client.dto.SellResult;
import br.ufrn.imd.imdtravel.controller.dto.BuyTicketResponse;
import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.domain.Degradation;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.obs.CorrelationContext;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P5 de ponta a ponta: aplicação, SQLite e agendador reais contra um Fidelity falso em HTTP.
 * Em todas as falhas a compra conclui, e o bônus entra exatamente uma vez depois da volta.
 */
@SpringBootTest(properties = {
        "imdtravel.timeouts.bonus=400ms",
        "imdtravel.bonus.poll-interval=50ms",
        "imdtravel.bonus.retry-initial-delay=100ms",
        "imdtravel.bonus.retry-max-delay=400ms",
        "imdtravel.bonus.verify-delay=300ms",
        "imdtravel.breaker.open-duration=200ms"
})
class BonusRecoveryTest {

    private enum Mode {
        OK,                  // credita e responde
        CUT,                 // Crash: aceita a conexão, não credita e corta sem resposta
        CREDIT_NO_ANSWER,    // credita, mas a resposta não chega
        LATE_CREDIT,         // não responde e só credita depois (serviço pausado que volta)
        SERVER_ERROR         // 500 sem creditar
    }

    private record Credit(String user, int bonus, String cid) {}

    private static final int PORT = freePort();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path dir = Files.createTempDirectory("imdtravel-bonus");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
        r.add("imdtravel.fidelity-url", () -> "http://127.0.0.1:" + PORT);
    }

    @MockitoBean AirlinesHubClient airlines;
    @MockitoBean ExchangeClient exchange;
    @Autowired PurchaseService purchases;
    @Autowired SaleRepository sales;
    @Autowired PendingBonusRepository bonuses;
    @Autowired CircuitBreakerRegistry breakers;

    private final List<Credit> credits = new CopyOnWriteArrayList<>();
    private final AtomicInteger posts = new AtomicInteger();
    private volatile Mode mode = Mode.OK;
    private HttpServer server;
    private ExecutorService pool;

    @BeforeEach
    void setUp() throws IOException {
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);   // falhas de outro teste
        bonuses.deleteAll();
        sales.deleteAll();
        when(airlines.getFlight(anyString(), anyString()))
                .thenReturn(new FlightInfo("IMD100", "2026-12-01", new BigDecimal("350.50"), 20));
        when(exchange.getRate()).thenReturn(new ExchangeRate(new BigDecimal("5.4784"), "t"));
        when(airlines.sell(anyString(), anyString())).thenReturn(new SellResult("tx", 19));
        startFidelity();
    }

    @AfterEach
    void tearDown() {
        bonuses.deleteAll();
        stopFidelity();
        CorrelationContext.clear();
    }

    @Test
    void fidelityNoArCreditaNaHoraSemDegradacao() {
        BuyTicketResponse resp = buy("cid-ok");

        assertThat(resp.degraded()).isFalse();
        assertThat(credits).containsExactly(new Credit("ana", 350, "cid-ok"));
        assertThat(only().getStatus()).isEqualTo(BonusStatus.CREDITED);
    }

    @Test
    void conexaoRecusadaCompraConcluiEBonusEntraUmaVezQuandoOFidelityVolta() throws IOException {
        stopFidelity();

        for (int i = 1; i <= 3; i++) {
            BuyTicketResponse resp = buy("cid-" + i);
            assertThat(resp.transactionId()).isEqualTo("tx");
            assertThat(resp.degradations()).containsExactly(Degradation.BONUS_PENDING);
        }
        assertThat(sales.count()).isEqualTo(3);
        assertThat(bonuses.findAll()).allMatch(b -> b.getStatus() == BonusStatus.PENDING);

        startFidelity();

        assertCreditedExactlyOnce(3);
        assertThat(credits).extracting(Credit::cid).containsExactlyInAnyOrder("cid-1", "cid-2", "cid-3");
    }

    @Test
    void conexaoCortadaSemCreditarEReenviada() {
        mode = Mode.CUT;
        assertThat(buy("cid-cut").degradations()).containsExactly(Degradation.BONUS_PENDING);

        mode = Mode.OK;

        assertCreditedExactlyOnce(1);
    }

    @Test
    void bonusCreditadoSemRespostaNaoEReenviado() {
        mode = Mode.CREDIT_NO_ANSWER;
        assertThat(buy("cid-mudo").degradations()).containsExactly(Degradation.BONUS_PENDING);

        mode = Mode.OK;

        assertCreditedExactlyOnce(1);
        assertThat(posts).hasValue(1);   // a conferência no /points bastou
    }

    @Test
    void creditoQueSoEntraDepoisDaPrimeiraConferenciaNaoEDuplicado() {
        mode = Mode.LATE_CREDIT;
        assertThat(buy("cid-tarde").degradations()).containsExactly(Degradation.BONUS_PENDING);

        mode = Mode.OK;

        assertCreditedExactlyOnce(1);
        assertThat(posts).hasValue(1);
    }

    @Test
    void erro500DoFidelityTambemNaoDerrubaACompra() {
        mode = Mode.SERVER_ERROR;
        assertThat(buy("cid-500").degradations()).containsExactly(Degradation.BONUS_PENDING);

        mode = Mode.OK;

        assertCreditedExactlyOnce(1);
    }

    @Test
    void comprasComOMesmoCorrelationIdRecebemCadaUmaOSeuBonus() {
        buy("cid-igual");                      // creditada na hora
        mode = Mode.CUT;
        buy("cid-igual");                      // não creditada: o crédito da 1ª não pode valer por ela
        mode = Mode.CREDIT_NO_ANSWER;
        buy("cid-igual");                      // creditada sem resposta

        mode = Mode.OK;

        assertCreditedExactlyOnce(3);
    }

    @Test
    void quedaDoImdTravelNoMeioDoEnvioNaoPerdeNemDuplicaOBonus() {
        // Estado que fica no banco se o processo morre entre gravar a venda e receber a resposta:
        // num caso o POST não chegou a sair; no outro, já tinha sido creditado.
        credits.add(new Credit("ana", 350, "cid-enviado"));
        bonuses.save(new PendingBonus("cid-nao-enviado", "tx-1", "ana", 350, 0));
        bonuses.save(new PendingBonus("cid-enviado", "tx-2", "ana", 350, 0));

        assertCreditedExactlyOnce(2);
        assertThat(posts).hasValue(1);
    }

    // --- apoio ---------------------------------------------------------------------------

    private BuyTicketResponse buy(String cid) {
        CorrelationContext.set(cid);   // em produção quem faz isso é o CorrelationIdFilter
        try {
            return purchases.buy("IMD100", "2026-12-01", "ana", cid);
        } finally {
            CorrelationContext.clear();
        }
    }

    private PendingBonus only() {
        assertThat(bonuses.count()).isEqualTo(1);
        return bonuses.findAll().get(0);
    }

    private void assertCreditedExactlyOnce(int expected) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(bonuses.findAll())
                .hasSize(expected).allMatch(b -> b.getStatus() == BonusStatus.CREDITED));
        // nada é reenviado depois de creditado
        await().during(Duration.ofMillis(800)).atMost(Duration.ofSeconds(2))
                .until(() -> credits.size() == expected);
    }

    private void startFidelity() throws IOException {
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        server.setExecutor(pool);
        server.createContext("/bonus", this::handleBonus);
        server.createContext("/points", ex -> answer(ex, 200, pointsJson()));
        server.start();
    }

    private void stopFidelity() {
        server.stop(0);
        pool.shutdownNow();
    }

    private void handleBonus(HttpExchange ex) throws IOException {
        Mode current = mode;
        posts.incrementAndGet();
        ex.getRequestBody().readAllBytes();
        Credit credit = new Credit("ana", 350, ex.getRequestHeaders().getFirst("X-Correlation-Id"));
        switch (current) {
            case OK -> {
                credits.add(credit);
                answer(ex, 201, "{\"user\":\"ana\",\"totalPoints\":" + 350 * credits.size() + "}");
            }
            case CUT -> ex.close();
            case CREDIT_NO_ANSWER -> {
                credits.add(credit);
                sleep(1500);
                ex.close();
            }
            case LATE_CREDIT -> {
                // timeout da compra aos 400 ms; 1ª conferência por volta de 500 ms; 2ª, de 800 ms
                sleep(650);
                credits.add(credit);
                ex.close();
            }
            case SERVER_ERROR -> answer(ex, 500, "{}");
        }
    }

    private String pointsJson() {
        return credits.stream()
                .map(c -> "{\"bonus\":" + c.bonus() + ",\"cid\":\"" + c.cid() + "\",\"ts\":\"t\"}")
                .collect(java.util.stream.Collectors.joining(",",
                        "{\"user\":\"ana\",\"totalPoints\":0,\"entries\":[", "]}"));
    }

    private static void answer(HttpExchange ex, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int freePort() {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
