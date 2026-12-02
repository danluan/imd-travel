package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;

import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;

/**
 * P2: rejeita taxa ausente ou fora da faixa [min, max] antes de qualquer
 * cálculo. Taxa não numérica nem chega aqui: a desserialização do JSON falha
 * antes, com RestClientException.
 */
public class RateValidator {

    private final BigDecimal min;
    private final BigDecimal max;

    public RateValidator(BigDecimal min, BigDecimal max) {
        this.min = min;
        this.max = max;
    }

    /** Devolve a taxa validada ou lança InvalidRateException. */
    public BigDecimal validate(ExchangeRate response) {
        if (response == null || response.rate() == null) {
            throw new InvalidRateException("ausente");
        }
        BigDecimal rate = response.rate();
        if (rate.compareTo(min) < 0 || rate.compareTo(max) > 0) {
            throw new InvalidRateException(rate + " fora da faixa [" + min + ", " + max + "]");
        }
        return rate;
    }
}