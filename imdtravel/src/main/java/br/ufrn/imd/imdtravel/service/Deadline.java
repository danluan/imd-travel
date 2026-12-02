package br.ufrn.imd.imdtravel.service;

import java.time.Duration;
import java.util.function.LongSupplier;

import br.ufrn.imd.imdtravel.service.exception.DeadlineExceededException;

/**
 * P1: orçamento de tempo de uma compra, contado da chegada da requisição.
 * O timeout de cada chamada é o menor entre o configurado para ela e o que
 * sobra do orçamento (menos a reserva para gravar e responder).
 */
public final class Deadline {

    private final long startNanos;
    private final Duration total;
    private final Duration reserve;
    private final LongSupplier nanoClock;

    public Deadline(Duration total, Duration reserve, LongSupplier nanoClock) {
        this.total = total;
        this.reserve = reserve;
        this.nanoClock = nanoClock;
        this.startNanos = nanoClock.getAsLong();
    }

    public static Deadline start(Duration total, Duration reserve) {
        return new Deadline(total, reserve, System::nanoTime);
    }

    public Duration remaining() {
        Duration elapsed = Duration.ofNanos(nanoClock.getAsLong() - startNanos);
        Duration left = total.minus(elapsed);
        return left.isNegative() ? Duration.ZERO : left;
    }

    /** Timeout a usar numa chamada, ou DeadlineExceededException se não há mais orçamento. */
    public Duration timeoutFor(Duration perCall) {
        Duration usable = remaining().minus(reserve);
        if (usable.isNegative() || usable.isZero()) {
            throw new DeadlineExceededException("restam " + remaining().toMillis() + " ms");
        }
        return perCall.compareTo(usable) < 0 ? perCall : usable;
    }
}