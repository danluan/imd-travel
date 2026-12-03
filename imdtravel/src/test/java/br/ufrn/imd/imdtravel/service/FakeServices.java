package br.ufrn.imd.imdtravel.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** As três dependências falsas num servidor HTTP só, cada chamada com a sua falha (testes da P6 e da P7). */
class FakeServices implements AutoCloseable {

    enum Fault {
        NONE,
        HANG,        // aceita a conexão e não responde (Tempo, Omissão, serviço pausado)
        CUT,         // corta a conexão sem resposta
        ERROR_500,
        NOT_FOUND,
        SOLD_OUT,
        LOST_ANSWER, // atende, mas corta a conexão sem resposta
        LATE,        // Tempo: responde certo, só que depois de lateMs
        BAD_REQUEST
    }

    static final String FLIGHT_OK = "{\"flight\":\"IMD100\",\"day\":\"2026-12-01\",\"priceUSD\":350.50,"
            + "\"seatsAvailable\":20}";

    static volatile long lateMs = 2000;

    volatile Fault flight;
    volatile Fault convert;
    volatile Fault sell;
    volatile Fault fidelity;
    volatile String flightBody;
    volatile String convertBody;

    final AtomicInteger flights = new AtomicInteger();
    final AtomicInteger converts = new AtomicInteger();
    final AtomicInteger sells = new AtomicInteger();
    final AtomicInteger fidelityCalls = new AtomicInteger();   // POST /bonus e GET /points
    final List<String> credits = new CopyOnWriteArrayList<>();   // cid de cada bônus creditado

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    FakeServices() {
        reset();
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(pool);
        server.createContext("/flight", ex -> {
            flights.incrementAndGet();
            answer(ex, flight, 200, flightBody);
        });
        server.createContext("/convert", ex -> {
            converts.incrementAndGet();
            answer(ex, convert, 200, convertBody);
        });
        server.createContext("/sell", ex -> {
            sells.incrementAndGet();
            answer(ex, sell, 201, "{\"transactionId\":\"tx\",\"seatsAvailable\":19}");
        });
        server.createContext("/bonus", ex -> {
            fidelityCalls.incrementAndGet();
            Fault fault = fidelity;
            if (fault == Fault.NONE || fault == Fault.LOST_ANSWER) {
                credits.add(ex.getRequestHeaders().getFirst("X-Correlation-Id"));
            }
            answer(ex, fault, 201, "{\"user\":\"ana\",\"totalPoints\":350}");
        });
        server.createContext("/points", ex -> {
            fidelityCalls.incrementAndGet();
            answer(ex, fidelity, 200, pointsJson());
        });
        server.start();
    }

    /** Tudo funcionando, contadores zerados. */
    final void reset() {
        flight = convert = sell = fidelity = Fault.NONE;
        flightBody = FLIGHT_OK;
        rate("5.4784", "t-atual");
        flights.set(0);
        converts.set(0);
        sells.set(0);
        fidelityCalls.set(0);
        credits.clear();
    }

    /** "json" é o valor do campo rate como sai no JSON: 5.4784, "abc", null... */
    final void rate(String json, String asOf) {
        convertBody = "{\"rate\":" + json + ",\"asOf\":\"" + asOf + "\"}";
    }

    private String pointsJson() {
        return credits.stream()
                .map(cid -> "{\"bonus\":350,\"cid\":\"" + cid + "\",\"ts\":\"t\"}")
                .collect(Collectors.joining(",", "{\"user\":\"ana\",\"totalPoints\":0,\"entries\":[", "]}"));
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }

    private static void answer(HttpExchange ex, Fault fault, int okStatus, String okBody) throws IOException {
        ex.getRequestBody().readAllBytes();
        switch (fault) {
            case NONE -> send(ex, okStatus, okBody);
            case HANG -> {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ex.close();
            }
            case LATE -> {
                try {
                    Thread.sleep(lateMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                send(ex, okStatus, okBody);
            }
            case CUT, LOST_ANSWER -> ex.close();
            case ERROR_500 -> send(ex, 500, "{}");
            case NOT_FOUND -> send(ex, 404, "{\"error\":\"not-found\"}");
            case BAD_REQUEST -> send(ex, 400, "{\"error\":\"invalid-request\"}");
            case SOLD_OUT -> send(ex, 409, "{\"error\":\"sold-out\"}");
        }
    }

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
