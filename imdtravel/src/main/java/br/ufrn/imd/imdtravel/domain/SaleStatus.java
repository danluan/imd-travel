package br.ufrn.imd.imdtravel.domain;

public enum SaleStatus {
    CONFIRMED,   // o AirlinesHub confirmou a venda
    UNCERTAIN    // /sell sem resposta: não se sabe se o assento foi vendido
}