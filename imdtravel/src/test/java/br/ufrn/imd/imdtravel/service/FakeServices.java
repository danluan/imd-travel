package br.ufrn.imd.imdtravel.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** As três dependências falsas num servidor HTTP só, cada chamada com a sua falha (testes da P6). */
class FakeServices implements AutoCloseable {

    enum Fault {
        NONE,
        HANG,        // aceita a conexão e não responde (Tempo, Omissão, serviço pausado)
        CUT,         // corta a conexão sem resposta
        ERROR_500,
        NOT_FOUND
    }

    static final String FLIGHT_OK = "{\"flight\":\"IMD100\",\"day\":\"2026-12-01\",\"priceUSD\":350.50,"
            + "\"seatsAvailable\":20}";

    volatile Fault flight;
    volatile Fault convert;
    volatile Fault sell;
    volatile Fault fidelity;
    volatile String flightBody;
    volatile String convertBody;

    final AtomicInteger converts = new AtomicInteger();
    final AtomicInteger sells = new AtomicInteger();
    final AtomicInteger fidelityCalls = new AtomicInteger();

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
        server.createContext("/flight", ex -> answer(ex, flight, 200, flightBody));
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
            answer(ex, fidelity, 201, "{\"user\":\"ana\",\"totalPoints\":350}");
        });
        server.createContext("/points", ex -> {
            fidelityCalls.incrementAndGet();
            answer(ex, fidelity, 200, "{\"user\":\"ana\",\"totalPoints\":0,\"entries\":[]}");
        });
        server.start();
    }

    /** Tudo funcionando, contadores zerados. */
    final void reset() {
        flight = convert = sell = fidelity = Fault.NONE;
        flightBody = FLIGHT_OK;
        rate("5.4784", "t-atual");
        converts.set(0);
        sells.set(0);
        fidelityCalls.set(0);
    }

    /** "json" é o valor do campo rate como sai no JSON: 5.4784, "abc", null... */
    final void rate(String json, String asOf) {
        convertBody = "{\"rate\":" + json + ",\"asOf\":\"" + asOf + "\"}";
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
            case CUT -> ex.close();
            case ERROR_500 -> send(ex, 500, "{}");
            case NOT_FOUND -> send(ex, 404, "{\"error\":\"not-found\"}");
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
