package br.ufrn.imd.imdtravel.client.dto;

import java.util.List;

/** GET /points: cada crédito aceito traz o X-Correlation-Id do POST /bonus que o gerou. */
public record PointsResult(String user, int totalPoints, List<Entry> entries) {

    public record Entry(int bonus, String cid, String ts) {}
}
