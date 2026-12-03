package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * P6 (Data Reset, 41): guarda a última taxa válida e o último preço de cada voo e dia, para
 * a compra usar no lugar do dado que não veio ou veio errado.
 *
 * - Fica no SQLite, para valer também depois de um reinício do IMDTravel.
 * - A idade máxima é conferida na hora do uso; valor vencido é como valor ausente.
 * - Erro do banco aqui só é registrado em log: nunca derruba a compra.
 */
@Service
public class CacheService {

    private static final String RATE = "taxa";

    private final LastValidValueRepository repository;
    private final ExchangeClient exchange;
    private final RateValidator rateValidator;
    private final CircuitBreaker convertBreaker;
    private final JsonLogger logger;
    private final ImdTravelProperties.Cache config;
    private final LongSupplier clockMs;

    @Autowired
    public CacheService(LastValidValueRepository repository, ExchangeClient exchange,
                        RateValidator rateValidator, CircuitBreakerRegistry breakers,
                        JsonLogger logger, ImdTravelProperties props) {
        this(repository, exchange, rateValidator, breakers, logger, props, System::currentTimeMillis);
    }

    CacheService(LastValidValueRepository repository, ExchangeClient exchange,
                 RateValidator rateValidator, CircuitBreakerRegistry breakers, JsonLogger logger,
                 ImdTravelProperties props, LongSupplier clockMs) {
        this.repository = repository;
        this.exchange = exchange;
        this.rateValidator = rateValidator;
        this.convertBreaker = breakers.circuitBreaker("convert");
        this.logger = logger;
        this.config = props.cache();
        this.clockMs = clockMs;
    }

    /** Pré-condição: a taxa já passou pelo RateValidator (P2). */
    public void saveRate(ExchangeRate rate) {
        save(RATE, rate.rate(), rate.asOf());
    }

    public Optional<ExchangeRate> findRate() {
        return find(RATE, config.rateMaxAge()).map(v -> new ExchangeRate(v.getAmount(), v.getAsOf()));
    }

    public void savePrice(String flight, String day, BigDecimal priceUSD) {
        save(priceName(flight, day), priceUSD, null);
    }

    public Optional<BigDecimal> findPrice(String flight, String day) {
        return find(priceName(flight, day), config.flightMaxAge()).map(LastValidValue::getAmount);
    }

    /**
     * Renova a taxa em segundo plano; sem isso, um minuto sem vendas deixaria a taxa vencida.
     * Não define CallTimeout: vale o padrão do cliente do Exchange, que é o timeout do /convert.
     * P7: usa o mesmo circuito da compra. Aberto, não insiste no Exchange; passada a espera, esta
     * chamada serve de teste e fecha o circuito mesmo sem nenhuma venda.
     */
    @Scheduled(fixedDelayString = "${imdtravel.cache.rate-refresh-interval}")
    public void refreshRate() {
        try {
            ExchangeRate rate = convertBreaker.executeSupplier(() -> {
                ExchangeRate received = exchange.getRate();
                rateValidator.validate(received);
                return received;
            });
            saveRate(rate);
        } catch (RuntimeException e) {
            // A taxa guardada continua valendo até vencer; a próxima renovação tenta de novo.
            logger.log("cache.renovacao.falhou", 0, Map.of("erro", JsonLogger.descrever(e)));
        }
    }

    private void save(String name, BigDecimal amount, String asOf) {
        try {
            repository.save(new LastValidValue(name, amount, asOf, clockMs.getAsLong()));
        } catch (RuntimeException e) {
            logger.log("cache.gravacao.falhou", 0, Map.of("dado", name, "erro", JsonLogger.descrever(e)));
        }
    }

    private Optional<LastValidValue> find(String name, Duration maxAge) {
        try {
            Optional<LastValidValue> found = repository.findById(name);
            if (found.isEmpty()) {
                return found;
            }
            long age = clockMs.getAsLong() - found.get().getObtainedAt();
            // Idade negativa: o relógio da máquina voltou e a idade real é desconhecida.
            boolean usable = age >= 0 && age <= maxAge.toMillis();
            logger.log(usable ? "cache.usado" : "cache.vencido", 0, Map.of("dado", name, "idadeMs", age));
            return usable ? found : Optional.empty();
        } catch (RuntimeException e) {
            logger.log("cache.leitura.falhou", 0, Map.of("dado", name, "erro", JsonLogger.descrever(e)));
            return Optional.empty();
        }
    }

    private static String priceName(String flight, String day) {
        return "preco|" + flight + "|" + day;
    }
}
