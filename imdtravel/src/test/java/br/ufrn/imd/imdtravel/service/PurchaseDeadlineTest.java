package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.FidelityClient;
import br.ufrn.imd.imdtravel.client.TimeoutRequestFactory;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;

/** P1: nenhuma compra passa do prazo, mesmo com uma dependência que nunca responde. */
class PurchaseDeadlineTest {

    private static final String FLIGHT_JSON =
            "{\"flight\":\"IMD100\",\"day\":\"2026-12-01\",\"priceUSD\":350.50,\"seatsAvailable\":20}";

    private HttpServer server;
    private ExecutorService pool;
    private AirlinesHubClient airlines;
    private final ExchangeClient exchange = mock(ExchangeClient.class);
    private final FidelityClient fidelity = mock(FidelityClient.class);
    private final SaleService saleService = mock(SaleService.class);
    private volatile boolean flightPendurado;

    @BeforeEach
    void setUp() throws IOException {
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext("/flight", ex -> {
            if (flightPendurado) {
                pendura();
            } else {
                responde(ex, FLIGHT_JSON);
            }
        });
        server.createContext("/sell", ex -> pendura());   // Omissão: nunca responde
        server.start();

        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        RestClient rest = RestClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .requestFactory(new TimeoutRequestFactory(http, Duration.ofSeconds(10)))
                .build();
        airlines = new AirlinesHubClient(rest);
        when(exchange.getRate()).thenReturn(new ExchangeRate(new BigDecimal("5.4784"), "t"));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        pool.shutdownNow();
    }

    private static void pendura() {
        try {
            Thread.sleep(60_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void responde(HttpExchange ex, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private PurchaseService service(Duration total, Duration flight, Duration sell) {
        ImdTravelProperties props = new ImdTravelProperties(null, null, null, null,
                new ImdTravelProperties.Deadline(total, Duration.ofMillis(300)),
                new ImdTravelProperties.Timeouts(flight, Duration.ofSeconds(1), sell,
                        Duration.ofSeconds(2), Duration.ofMillis(500)),
                null, null, null, null);
        RateValidator validator = new RateValidator(new BigDecimal("5.0"), new BigDecimal("6.0"));
        return new PurchaseService(airlines, exchange, fidelity, saleService, validator, props);
    }

    private long medeMs(Runnable compra) {
        long inicio = System.nanoTime();
        assertThatThrownBy(compra::run).isInstanceOf(RestClientException.class);
        return (System.nanoTime() - inicio) / 1_000_000;
    }

    @Test
    void sellQueNuncaRespondeRespeitaOTimeoutEOPrazo() {
        PurchaseService service = service(Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofMillis(2500));

        long ms = medeMs(() -> service.buy("IMD100", "2026-12-01", "ana", "cid"));

        assertThat(ms).isBetween(2000L, 4800L);          // esperou o timeout do /sell, e não mais
        verifyNoInteractions(fidelity, saleService);
    }

    @Test
    void flightQueNuncaRespondeFalhaNoTimeoutDaChamada() {
        flightPendurado = true;
        PurchaseService service = service(Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofMillis(2500));

        long ms = medeMs(() -> service.buy("IMD100", "2026-12-01", "ana", "cid"));

        assertThat(ms).isBetween(900L, 2500L);
        verifyNoInteractions(fidelity, saleService);
    }

    @Test
    void timeoutDaChamadaMaiorQueOPrazoValePeloPrazo() {
        flightPendurado = true;
        // timeout configurado de 10 s, mas o prazo total é de 2 s (reserva 300 ms)
        PurchaseService service = service(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(10));

        long ms = medeMs(() -> service.buy("IMD100", "2026-12-01", "ana", "cid"));

        assertThat(ms).isBetween(1500L, 2000L);
    }
}