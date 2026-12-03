package br.ufrn.imd.imdtravel.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

/**
 * P1: aplica a cada requisição o timeout definido em CallTimeout (ou o padrão de
 * segurança). Ele cobre a chamada inteira, do envio ao fim do corpo da resposta; o estouro
 * na espera pela resposta vira ResourceAccessException.
 */
public class TimeoutRequestFactory implements ClientHttpRequestFactory {

    private final HttpClient httpClient;
    private final Duration defaultTimeout;

    public TimeoutRequestFactory(HttpClient httpClient, Duration defaultTimeout) {
        this.httpClient = httpClient;
        this.defaultTimeout = defaultTimeout;
    }

    @Override
    public ClientHttpRequest createRequest(URI uri, HttpMethod method) throws IOException {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(CallTimeout.currentOr(defaultTimeout));
        return factory.createRequest(uri, method);
    }
}