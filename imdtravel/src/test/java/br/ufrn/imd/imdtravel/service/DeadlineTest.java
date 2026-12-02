package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import br.ufrn.imd.imdtravel.service.exception.DeadlineExceededException;

class DeadlineTest {

    private final AtomicLong now = new AtomicLong(0);
    private final Deadline deadline =
            new Deadline(Duration.ofSeconds(5), Duration.ofMillis(300), now::get);

    private void passa(Duration d) { now.addAndGet(d.toNanos()); }

    @Test
    void noInicioUsaOTimeoutDaChamada() {
        assertThat(deadline.timeoutFor(Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void limitaPeloOrcamentoRestanteMenosAReserva() {
        passa(Duration.ofMillis(4500));                       // restam 500 ms, 300 de reserva
        assertThat(deadline.timeoutFor(Duration.ofSeconds(2))).isEqualTo(Duration.ofMillis(200));
    }

    @Test
    void semOrcamentoFalhaSemChamarADependencia() {
        passa(Duration.ofMillis(4700));                       // restam 300 = só a reserva
        assertThatThrownBy(() -> deadline.timeoutFor(Duration.ofSeconds(1)))
                .isInstanceOf(DeadlineExceededException.class);
        passa(Duration.ofSeconds(10));                        // passou do prazo
        assertThatThrownBy(() -> deadline.timeoutFor(Duration.ofSeconds(1)))
                .isInstanceOf(DeadlineExceededException.class);
    }
}