package br.ufrn.imd.imdtravel.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * P5: bônus devido por uma venda confirmada. É gravado na mesma transação da venda e
 * só sai de PENDING quando o crédito no Fidelity é confirmado.
 *
 * Instantes em milissegundos (epoch) para a comparação no SQLite ser numérica.
 */
@Entity
@Table(name = "pending_bonus")
public class PendingBonus {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // o mesmo cid da compra: é ele que identifica o crédito no /points do Fidelity
    @Column(name = "correlation_id")
    private String correlationId;

    @Column(name = "transaction_id")
    private String transactionId;

    @Column(name = "user_name")
    private String user;

    @Column(name = "amount")
    private int amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private BonusStatus status;

    /**
     * true: um POST /bonus pode ter chegado ao Fidelity. Fica true ANTES de cada envio,
     * para valer também se o IMDTravel cair no meio dele.
     */
    @Column(name = "uncertain")
    private boolean uncertain;

    /** A última conferência no /points não achou o crédito; falta a segunda. */
    @Column(name = "absent_once")
    private boolean absentOnce;

    @Column(name = "attempts")
    private int attempts;

    @Column(name = "next_attempt_at")
    private long nextAttemptAt;

    protected PendingBonus() {
    }

    /** Nasce já "em envio": a própria compra faz a primeira tentativa. */
    public PendingBonus(String correlationId, String transactionId, String user, int amount,
                        long nextAttemptAt) {
        this.correlationId = correlationId;
        this.transactionId = transactionId;
        this.user = user;
        this.amount = amount;
        this.status = BonusStatus.PENDING;
        this.uncertain = true;
        this.nextAttemptAt = nextAttemptAt;
    }

    public void sending() {
        uncertain = true;
        absentOnce = false;
    }

    public void credited() {
        status = BonusStatus.CREDITED;
        uncertain = false;
    }

    /** O envio falhou; mayHaveArrived = false só quando a conexão nem foi aberta. */
    public void sendFailed(boolean mayHaveArrived, long nextAttemptAt) {
        this.uncertain = mayHaveArrived;
        this.attempts++;
        this.nextAttemptAt = nextAttemptAt;
    }

    /** P7: o circuito recusou o envio. Nada saiu, então não conta tentativa nem aumenta a espera. */
    public void notSent() {
        uncertain = false;
    }

    /** O /points não respondeu: a conferência recomeça do zero. */
    public void checkFailed(long nextAttemptAt) {
        this.absentOnce = false;
        this.attempts++;
        this.nextAttemptAt = nextAttemptAt;
    }

    public void absentOnce(long nextAttemptAt) {
        this.absentOnce = true;
        this.nextAttemptAt = nextAttemptAt;
    }

    public Long getId() { return id; }
    public String getCorrelationId() { return correlationId; }
    public String getTransactionId() { return transactionId; }
    public String getUser() { return user; }
    public int getAmount() { return amount; }
    public BonusStatus getStatus() { return status; }
    public boolean isUncertain() { return uncertain; }
    public boolean isAbsentOnce() { return absentOnce; }
    public int getAttempts() { return attempts; }
    public long getNextAttemptAt() { return nextAttemptAt; }
}
