package br.ufrn.imd.imdtravel.controller.dto;

import java.math.BigDecimal;
import java.util.List;

import br.ufrn.imd.imdtravel.domain.Degradation;

public record BuyTicketResponse(
        String transactionId,
        String flight,
        String day,
        String user,
        BigDecimal valueUSD,
        BigDecimal valueBRL,
        BigDecimal rate,
        String rateAsOf,
        int bonus,
        boolean degraded,
        List<Degradation> degradations
) {
    public BuyTicketResponse {
        degradations = degradations == null ? List.of() : List.copyOf(degradations);
        if (degraded != !degradations.isEmpty()) {
            throw new IllegalArgumentException("degraded deve ser true se e somente se há degradações");
        }
    }

    /** Compra normal, sem degradação (formato da Parte 1). */
    public BuyTicketResponse(String transactionId, String flight, String day, String user,
                             BigDecimal valueUSD, BigDecimal valueBRL, BigDecimal rate,
                             String rateAsOf, int bonus) {
        this(transactionId, flight, day, user, valueUSD, valueBRL, rate, rateAsOf, bonus,
                false, List.of());
    }
}