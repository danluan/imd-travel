package br.ufrn.imd.imdtravel.client;

import java.net.http.HttpConnectTimeoutException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.ResourceAccessException;

import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.client.dto.SellRequest;
import br.ufrn.imd.imdtravel.client.dto.SellResult;
import br.ufrn.imd.imdtravel.service.exception.FlightNotFoundException;
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;
import br.ufrn.imd.imdtravel.service.exception.SoldOutException;
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;

@Component
public class AirlinesHubClient {

    private final RestClient restClient;

    public AirlinesHubClient(@Qualifier("airlinesHubRestClient") RestClient restClient) {
        this.restClient = restClient;
    }

    /** GET /flight?flight=&day= ; 404 vira FlightNotFoundException. */
    public FlightInfo getFlight(String flight, String day) {
        return restClient.get()
                .uri(uri -> uri.path("/flight")
                        .queryParam("flight", flight)
                        .queryParam("day", day)
                        .build())
                .retrieve()
                .onStatus(status -> status.value() == 404, (req, res) -> {
                    throw new FlightNotFoundException(flight, day);
                })
                .body(FlightInfo.class);
    }

/**
 * POST /sell ; 409 vira SoldOutException. P3/P4: se a requisição pode ter chegado e
 * nenhuma resposta voltou (timeout de leitura, conexão fechada), vira
 * SaleUncertainException. Nunca é repetido.
 */
    public SellResult sell(String flight, String day) {
        try {
            return restClient.post()
                    .uri("/sell")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new SellRequest(flight, day))
                    .retrieve()
                    .onStatus(status -> status.value() == 409, (req, res) -> {
                        throw new SoldOutException(flight, day);
                    })
                    .body(SellResult.class);
        } catch (ResourceAccessException e) {
            if (requestNeverSent(e)) {
                throw e;   // conexão recusada ou timeout de conexão: certeza de que não vendeu
            }
            throw new SaleUncertainException(flight, day, e);
        }
    }

    private static boolean requestNeverSent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }
}