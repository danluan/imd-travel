package br.ufrn.imd.imdtravel.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import br.ufrn.imd.imdtravel.service.RateValidator;

@Configuration
public class FaultToleranceConfig {

    @Bean
    RateValidator rateValidator(ImdTravelProperties props) {
        return new RateValidator(props.rate().min(), props.rate().max());
    }
}