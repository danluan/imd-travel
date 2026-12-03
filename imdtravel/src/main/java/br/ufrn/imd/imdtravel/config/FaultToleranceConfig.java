package br.ufrn.imd.imdtravel.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import br.ufrn.imd.imdtravel.service.RateValidator;

@Configuration
@EnableScheduling   // P5: reenvio do bônus (BonusService); P6: renovação da taxa (CacheService)
public class FaultToleranceConfig {

    @Bean
    RateValidator rateValidator(ImdTravelProperties props) {
        return new RateValidator(props.rate().min(), props.rate().max());
    }
}