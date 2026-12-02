package br.ufrn.imd.imdtravel.domain;

/** Valores possíveis de "degradations" na resposta da compra (documentar no README). */
public enum Degradation {
    RATE_CACHED,      // taxa de câmbio guardada, e não a atual
    FLIGHT_CACHED,    // dados do voo guardados, e não a consulta atual
    BONUS_PENDING,    // bônus na fila, ainda não creditado
    SALE_UNCERTAIN    // /sell sem resposta: não se sabe se a venda aconteceu
}