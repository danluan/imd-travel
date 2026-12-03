package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.CallTimeout;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.client.dto.FlightInfo;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.obs.CorrelationContext;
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
 * - Voo sem preço guardado e /flight lento: o preço é buscado em segundo plano, para as
 *   próximas compras.
 * - Erro do banco aqui só é registrado em log: nunca derruba a compra.
 */
@Service
public class CacheService {

    private static final String RATE = "taxa";

    private final LastValidValueRepository repository;
    private final AirlinesHubClient airlines;
    private final ExchangeClient exchange;
    private final RateValidator rateValidator;
    private final CircuitBreaker convertBreaker;
    private final JsonLogger logger;
    private final ImdTravelProperties.Cache config;
    private final Duration backgroundTimeout;
    private final LongSupplier clockMs;

    // Busca de preço em segundo plano: no máximo uma por voo e dia e 4 no total.
    private final Set<String> fetching = ConcurrentHashMap.newKeySet();
    private final ExecutorService fetcher = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "busca-preco");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public CacheService(LastValidValueRepository repository, AirlinesHubClient airlines,
                        ExchangeClient exchange,
                        RateValidator rateValidator, CircuitBreakerRegistry breakers,
                        JsonLogger logger, ImdTravelProperties props) {
        this(repository, airlines, exchange, rateValidator, breakers, logger, props, System::currentTimeMillis);
    }

    CacheService(LastValidValueRepository repository, AirlinesHubClient airlines,
                 ExchangeClient exchange, RateValidator rateValidator, CircuitBreakerRegistry breakers, JsonLogger logger,
                 ImdTravelProperties props, LongSupplier clockMs) {
        this.repository = repository;
        this.airlines = airlines;
        this.exchange = exchange;
        this.rateValidator = rateValidator;
        this.convertBreaker = breakers.circuitBreaker("convert");
        this.logger = logger;
        this.config = props.cache();
        this.backgroundTimeout = props.timeouts().flightBackground();
        this.clockMs = clockMs;
    }

    /**
     * Pré-condição: a taxa já passou pelo RateValidator (P2). A idade conta do asOf, que é o que
     * o cliente vê em rateAsOf, e não de quando ela chegou aqui.
     */
    public void saveRate(ExchangeRate rate) {
        save(RATE, rate.rate(), rate.asOf(), Math.min(asOfMs(rate.asOf()), clockMs.getAsLong()));
    }

    public Optional<ExchangeRate> findRate() {
        return find(RATE, config.rateMaxAge()).map(v -> new ExchangeRate(v.getAmount(), v.getAsOf()));
    }

    public void savePrice(String flight, String day, BigDecimal priceUSD) {
        save(priceName(flight, day), priceUSD, null, clockMs.getAsLong());
    }

    public Optional<BigDecimal> findPrice(String flight, String day) {
        return find(priceName(flight, day), config.flightMaxAge()).map(LastValidValue::getAmount);
    }

    /** Se há preço utilizável guardado (sem registrar uso em log). */
    public boolean hasPrice(String flight, String day) {
        try {
            return repository.findById(priceName(flight, day))
                    .filter(v -> usable(v, config.flightMaxAge())).isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * O /flight estourou o timeout da compra e não há preço guardado. A falha de Tempo responde
     * certo, só que tarde: busca o preço fora da compra, para as próximas poderem usá-lo.
     */
    public void fetchPriceInBackground(String flight, String day) {
        String name = priceName(flight, day);
        if (!fetching.add(name)) {
            return;   // já há uma busca em andamento para este voo e dia
        }
        String cid = CorrelationContext.get();
        fetcher.execute(() -> {
            CorrelationContext.set(cid);
            CallTimeout.set(backgroundTimeout);
            try {
                FlightInfo info = airlines.getFlight(flight, day);
                if (info != null && info.priceUSD() != null) {
                    savePrice(flight, day, info.priceUSD());
                }
            } catch (RuntimeException e) {
                logger.log("cache.busca.falhou", 0, Map.of("dado", name, "erro", JsonLogger.descrever(e)));
            } finally {
                CallTimeout.clear();
                CorrelationContext.clear();
                fetching.remove(name);
            }
        });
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

    private void save(String name, BigDecimal amount, String asOf, long obtainedAt) {
        try {
            repository.save(new LastValidValue(name, amount, asOf, obtainedAt));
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
            boolean usable = usable(found.get(), maxAge);
            long age = age(found.get());
            logger.log(usable ? "cache.usado" : "cache.vencido", 0, Map.of("dado", name, "idadeMs", age));
            return usable ? found : Optional.empty();
        } catch (RuntimeException e) {
            logger.log("cache.leitura.falhou", 0, Map.of("dado", name, "erro", JsonLogger.descrever(e)));
            return Optional.empty();
        }
    }

    private boolean usable(LastValidValue value, Duration maxAge) {
        // Idade negativa: o relógio da máquina voltou e a idade real é desconhecida.
        long age = age(value);
        return age >= 0 && age <= maxAge.toMillis();
    }

    private long age(LastValidValue value) {
        return clockMs.getAsLong() - value.getObtainedAt();
    }

    /** asOf em epoch ms; se não der para ler, vale o instante atual. */
    private long asOfMs(String asOf) {
        try {
            return Instant.parse(asOf).toEpochMilli();
        } catch (RuntimeException e) {
            return clockMs.getAsLong();
        }
    }

    private static String priceName(String flight, String day) {
        return "preco|" + flight + "|" + day;
    }
}
