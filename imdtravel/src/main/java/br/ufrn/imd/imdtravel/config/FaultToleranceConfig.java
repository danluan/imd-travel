package br.ufrn.imd.imdtravel.config;

import java.util.List;
import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.service.RateValidator;
import br.ufrn.imd.imdtravel.service.exception.InvalidRateException;
import br.ufrn.imd.imdtravel.service.exception.SaleUncertainException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

@Configuration
@EnableScheduling   // P5: reenvio do bônus (BonusService); P6: renovação da taxa (CacheService)
public class FaultToleranceConfig {

    @Bean
    RateValidator rateValidator(ImdTravelProperties props) {
        return new RateValidator(props.rate().min(), props.rate().max());
    }

    /**
     * P7 (Quarantine, 28): um circuito por chamada, para a falha de uma não isolar as outras.
     * O estado fica só em memória: depois de um reinício, todos começam fechados.
     */
    @Bean
    CircuitBreakerRegistry circuitBreakerRegistry(ImdTravelProperties props, JsonLogger logger) {
        ImdTravelProperties.Breaker b = props.breaker();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(b.failureRateThreshold())
                .slidingWindowSize(b.slidingWindowSize())
                .minimumNumberOfCalls(b.minimumCalls())
                .waitDurationInOpenState(b.openDuration())
                .permittedNumberOfCallsInHalfOpenState(b.halfOpenCalls())
                // Qualquer outra exceção conta como sucesso: 404 do /flight e 409 do /sell são
                // respostas válidas de um serviço que está funcionando.
                .recordExceptions(RestClientException.class, InvalidRateException.class,
                        SaleUncertainException.class)
                // Os demais 4xx são culpa do pedido: não podem isolar a dependência para os outros.
                .ignoreExceptions(HttpClientErrorException.class)
                .build());
        for (String name : List.of("flight", "convert", "sell", "bonus")) {
            registry.circuitBreaker(name).getEventPublisher().onStateTransition(e ->
                    logger.log("circuito.mudou", 0, Map.of("nome", name,
                            "de", e.getStateTransition().getFromState().name(),
                            "para", e.getStateTransition().getToState().name())));
        }
        return registry;
    }
}