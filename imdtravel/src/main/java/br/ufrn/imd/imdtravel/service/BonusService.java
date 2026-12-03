package br.ufrn.imd.imdtravel.service;

import java.time.Duration;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import br.ufrn.imd.imdtravel.client.CallTimeout;
import br.ufrn.imd.imdtravel.client.ConnectionFailures;
import br.ufrn.imd.imdtravel.client.FidelityClient;
import br.ufrn.imd.imdtravel.client.dto.PointsResult;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.obs.CorrelationContext;
import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P5: credita cada bônus devido exatamente uma vez, sem que o Fidelity derrube a compra.
 *
 * - A compra faz UMA tentativa (tryCredit), que nunca lança exceção.
 * - O que ficou pendente é reenviado em segundo plano (processPending), com espera crescente.
 * - O Fidelity não tem chave de idempotência. Se um envio pode ter chegado (timeout ou
 *   conexão cortada), o /points é conferido ANTES de reenviar.
 * - P7: a compra e o reenvio dividem o circuito do POST /bonus. Aberto, o bônus fica pendente
 *   sem que nada seja enviado.
 *
 * Nenhuma transação fica aberta durante as chamadas HTTP (D-07).
 */
@Service
public class BonusService {

    private final FidelityClient fidelity;
    private final PendingBonusRepository repository;
    private final CircuitBreaker breaker;
    private final JsonLogger logger;
    private final ImdTravelProperties.Bonus config;
    private final Duration callTimeout;
    private final LongSupplier clockMs;

    // Espera global enquanto o Fidelity não responde. Só o processPending usa, e o agendador
    // garante que uma execução dele enxerga o que a anterior gravou, mesmo em outra thread.
    private int unreachableCount;
    private long pausedUntil;

    @Autowired
    public BonusService(FidelityClient fidelity, PendingBonusRepository repository,
                        CircuitBreakerRegistry breakers, JsonLogger logger, ImdTravelProperties props) {
        this(fidelity, repository, breakers, logger, props, System::currentTimeMillis);
    }

    BonusService(FidelityClient fidelity, PendingBonusRepository repository,
                 CircuitBreakerRegistry breakers, JsonLogger logger,
                 ImdTravelProperties props, LongSupplier clockMs) {
        this.fidelity = fidelity;
        this.repository = repository;
        this.breaker = breakers.circuitBreaker("bonus");
        this.logger = logger;
        this.config = props.bonus();
        this.callTimeout = props.timeouts().bonus();
        this.clockMs = clockMs;
    }

    /**
     * Tentativa feita pela própria compra, dentro do que resta do prazo. Devolve true se o
     * bônus foi creditado; qualquer falha devolve false e deixa o bônus para o reenvio.
     */
    public boolean tryCredit(PendingBonus bonus, Deadline deadline) {
        try {
            Duration timeout;
            try {
                timeout = deadline.timeoutFor(callTimeout);
            } catch (RuntimeException semPrazo) {
                bonus.sendFailed(false, clockMs.getAsLong());   // nada foi enviado
                repository.save(bonus);
                return false;
            }
            send(bonus, timeout);
            return true;
        } catch (RuntimeException e) {
            // A venda já está gravada: nem o Fidelity nem o banco podem derrubá-la aqui.
            logger.log("bonus.pendente", 0, Map.of("erro", JsonLogger.descrever(e)));
            return false;
        }
    }

    /** Reenvio em segundo plano. Uma execução por vez (fixedDelay). */
    @Scheduled(fixedDelayString = "${imdtravel.bonus.poll-interval}")
    public void processPending() {
        long now = clockMs.getAsLong();
        if (now < pausedUntil) {
            return;
        }
        for (PendingBonus bonus : repository
                .findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(BonusStatus.PENDING, now)) {
            CorrelationContext.set(bonus.getCorrelationId());
            try {
                process(bonus);
                unreachableCount = 0;
            } catch (CallNotPermittedException e) {
                // P7: os outros também seriam recusados. Este continua na vez e tenta de novo no
                // próximo ciclo: passada a espera do circuito, é ele que testa se o Fidelity voltou.
                return;
            } catch (ResourceAccessException e) {
                // Fidelity fora do ar: os outros também falhariam. Para e espera mais a cada vez.
                unreachableCount++;
                pausedUntil = clockMs.getAsLong() + backoffMs(unreachableCount);
                return;
            } catch (RuntimeException e) {
                // Problema só deste bônus: os demais seguem.
                logger.log("bonus.reenvio.falhou", 0, Map.of("erro", JsonLogger.descrever(e)));
            } finally {
                CorrelationContext.clear();
            }
        }
    }

    private void process(PendingBonus bonus) {
        if (bonus.isUncertain() && !confirmedAbsent(bonus)) {
            return;
        }
        bonus.sending();
        repository.save(bonus);
        send(bonus, callTimeout);
    }

    /** Pré-condição: o bônus já está gravado como incerto (PendingBonus.sending). */
    private void send(PendingBonus bonus, Duration timeout) {
        try {
            withTimeout(timeout, () -> breaker.executeSupplier(
                    () -> fidelity.addBonus(bonus.getUser(), bonus.getAmount())));
        } catch (CallNotPermittedException e) {
            bonus.notSent();
            repository.save(bonus);
            throw e;
        } catch (RestClientException e) {
            bonus.sendFailed(!ConnectionFailures.requestNeverSent(e), nextAttempt(bonus));
            repository.save(bonus);
            throw e;
        }
        markCredited(bonus, "envio");
    }

    /**
     * Um envio anterior pode ter chegado. Só devolve true (pode reenviar) depois de DUAS
     * conferências seguidas sem o crédito, separadas por verifyDelay: um Fidelity que acabou
     * de voltar pode responder ao /points antes de processar o POST que estava na fila dele.
     */
    private boolean confirmedAbsent(PendingBonus bonus) {
        PointsResult points;
        try {
            points = withTimeout(callTimeout, () -> fidelity.getPoints(bonus.getUser()));
        } catch (RestClientException e) {
            bonus.checkFailed(nextAttempt(bonus));
            repository.save(bonus);
            throw e;
        }
        // Compara quantidades porque o cliente pode repetir o X-Correlation-Id em várias compras.
        long inFidelity = points.entries().stream()
                .filter(e -> bonus.getCorrelationId().equals(e.cid()) && bonus.getAmount() == e.bonus())
                .count();
        long known = repository.countByUserAndCorrelationIdAndAmountAndStatus(
                bonus.getUser(), bonus.getCorrelationId(), bonus.getAmount(), BonusStatus.CREDITED);
        if (inFidelity > known) {
            markCredited(bonus, "conferencia");
            return false;
        }
        if (!bonus.isAbsentOnce()) {
            bonus.absentOnce(clockMs.getAsLong() + config.verifyDelay().toMillis());
            repository.save(bonus);
            return false;
        }
        return true;
    }

    private void markCredited(PendingBonus bonus, String via) {
        bonus.credited();
        repository.save(bonus);
        logger.log("bonus.creditado", 0, Map.of("via", via, "bonus", bonus.getAmount(),
                "tentativasFalhas", bonus.getAttempts()));
    }

    private long nextAttempt(PendingBonus bonus) {
        return clockMs.getAsLong() + backoffMs(bonus.getAttempts() + 1);
    }

    /** Espera antes da n-ésima nova tentativa: inicial × multiplicador^(n-1), até o máximo. */
    private long backoffMs(int n) {
        double ms = config.retryInitialDelay().toMillis() * Math.pow(config.retryMultiplier(), n - 1);
        return (long) Math.min(ms, config.retryMaxDelay().toMillis());
    }

    private static <T> T withTimeout(Duration timeout, Supplier<T> action) {
        CallTimeout.set(timeout);
        try {
            return action.get();
        } finally {
            CallTimeout.clear();
        }
    }
}
