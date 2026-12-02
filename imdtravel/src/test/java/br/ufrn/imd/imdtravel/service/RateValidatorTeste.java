package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;

class RateValidatorTest {

    private final RateValidator validator =
            new RateValidator(new BigDecimal("5.0"), new BigDecimal("6.0"));

    @ParameterizedTest
    @ValueSource(strings = {"5.0", "5.4784", "6.0"})
    void aceitaTaxaDentroDaFaixaInclusiveNosLimites(String valor) {
        BigDecimal rate = validator.validate(new ExchangeRate(new BigDecimal(valor), "t"));
        assertThat(rate).isEqualByComparingTo(valor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5.5", "4.99", "6.01", "5500000000", "5.5E9"})
    void rejeitaTaxaForaDaFaixa(String valor) {
        assertThatThrownBy(() -> validator.validate(new ExchangeRate(new BigDecimal(valor), "t")))
                .isInstanceOf(InvalidRateException.class);
    }

    @Test
    void rejeitaTaxaAusente() {
        assertThatThrownBy(() -> validator.validate(new ExchangeRate(null, "t")))
                .isInstanceOf(InvalidRateException.class);
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(InvalidRateException.class);
    }
}