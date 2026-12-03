package br.ufrn.imd.imdtravel.domain;

import java.math.BigDecimal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * P6: último valor válido de um dado externo, uma linha por dado (a taxa de câmbio ou o
 * preço de um voo num dia). Gravar de novo substitui o valor anterior.
 */
@Entity
@Table(name = "last_valid_value")
public class LastValidValue {

    /** Qual é o dado: "taxa" ou "preco|voo|dia" (ver CacheService). */
    @Id
    private String name;

    @Column(name = "amount")
    private BigDecimal amount;

    // só da taxa: o asOf do Exchange, devolvido na compra como rateAsOf
    @Column(name = "as_of")
    private String asOf;

    /** Epoch ms de onde se conta a idade: o asOf da taxa, ou quando o preço foi obtido. */
    @Column(name = "obtained_at")
    private long obtainedAt;

    protected LastValidValue() {
    }

    public LastValidValue(String name, BigDecimal amount, String asOf, long obtainedAt) {
        this.name = name;
        this.amount = amount;
        this.asOf = asOf;
        this.obtainedAt = obtainedAt;
    }

    public String getName() { return name; }
    public BigDecimal getAmount() { return amount; }
    public String getAsOf() { return asOf; }
    public long getObtainedAt() { return obtainedAt; }
}
