package br.ufrn.imd.imdtravel.client;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import br.ufrn.imd.imdtravel.service.RateValidator;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;

/** P2: nenhuma variante de taxa errada do Exchange chega a virar valor de venda. */
class ExchangeRateRejectionTest {

    private MockRestServiceServer server;
    private ExchangeClient client;
    private final RateValidator validator =
            new RateValidator(new BigDecimal("5.0"), new BigDecimal("6.0"));

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://exchange");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new ExchangeClient(builder.build());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"rate\":0,\"asOf\":\"t\"}",                  // zero
            "{\"rate\":-5.4784,\"asOf\":\"t\"}",            // negativo
            "{\"rate\":5478400000,\"asOf\":\"t\"}",         // absurdo
            "{\"rate\":\"5,50\",\"asOf\":\"t\"}",           // não numérico
            "{\"rate\":\"NaN\",\"asOf\":\"t\"}",
            "{\"rate\":\"abc\",\"asOf\":\"t\"}",
            "{\"rate\":\"\",\"asOf\":\"t\"}",
            "{\"rate\":null,\"asOf\":\"t\"}",               // ausente
            "{\"asOf\":\"t\"}"
    })
    void taxaInvalidaNuncaPassaPeloValidador(String corpo) {
        server.expect(requestTo("http://exchange/convert"))
                .andRespond(withSuccess(corpo, MediaType.APPLICATION_JSON));

        // Ou a desserialização falha (RestClientException), ou o validador rejeita.
        assertThatThrownBy(() -> validator.validate(client.getRate()))
                .isInstanceOfAny(RestClientException.class, InvalidRateException.class);
    }
}