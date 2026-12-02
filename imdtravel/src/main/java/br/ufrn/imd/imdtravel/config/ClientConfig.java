package br.ufrn.imd.imdtravel.config;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import br.ufrn.imd.imdtravel.client.TimeoutRequestFactory;
import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.obs.OutboundCallInterceptor;

/**
 * Beans RestClient das três dependências.
 *
 * P1 (Parte 2): timeout de conexão no HttpClient e timeout de leitura por chamada,
 * definido pelo PurchaseService a partir do orçamento de tempo (ver CallTimeout).
 * O valor padrão de cada cliente é só uma rede de segurança: nenhuma chamada espera
 * indefinidamente, como acontecia na BASELINE.
 */
@Configuration
public class ClientConfig {

    private RestClient build(String baseUrl, JsonLogger logger, String dest,
                             Duration connectTimeout, Duration defaultReadTimeout) {
        // HTTP/1.1 explícito evita o upgrade h2c do JDK, que alguns servidores não toleram em POST.
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();

        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new TimeoutRequestFactory(httpClient, defaultReadTimeout))
                // Propaga o X-Correlation-Id (R-12) e registra a chamada.
                .requestInterceptor(new OutboundCallInterceptor(logger, dest))
                .build();
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    @Bean
    RestClient airlinesHubRestClient(@Value("${imdtravel.airlineshub-url}") String url,
                                     JsonLogger logger, ImdTravelProperties props) {
        var t = props.timeouts();
        return build(url, logger, "airlineshub", t.connect(), max(t.flight(), t.sell()));
    }

    @Bean
    RestClient exchangeRestClient(@Value("${imdtravel.exchange-url}") String url,
                                  JsonLogger logger, ImdTravelProperties props) {
        var t = props.timeouts();
        return build(url, logger, "exchange", t.connect(), t.convert());
    }

    @Bean
    RestClient fidelityRestClient(@Value("${imdtravel.fidelity-url}") String url,
                                  JsonLogger logger, ImdTravelProperties props) {
        var t = props.timeouts();
        return build(url, logger, "fidelity", t.connect(), t.bonus());
    }
}