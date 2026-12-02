package br.ufrn.imd.imdtravel.client;

import java.time.Duration;

/** P1: timeout da chamada HTTP em andamento nesta thread, definido pelo PurchaseService. */
public final class CallTimeout {

    private static final ThreadLocal<Duration> CURRENT = new ThreadLocal<>();

    private CallTimeout() {}

    public static void set(Duration timeout) { CURRENT.set(timeout); }

    public static void clear() { CURRENT.remove(); }

    public static Duration currentOr(Duration fallback) {
        Duration d = CURRENT.get();
        return d != null ? d : fallback;
    }
}