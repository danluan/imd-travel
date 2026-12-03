package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.ResourceAccessException;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.dto.ExchangeRate;
import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.domain.LastValidValue;
import br.ufrn.imd.imdtravel.obs.JsonLogger;
import br.ufrn.imd.imdtravel.repository.LastValidValueRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/** P6: idade máxima, com relógio controlado pelo teste e SQLite real. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CacheServiceTest {

    private static final long MINUTE = 60_000;
    private static final long HOUR = 3_600_000;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        Path dir = Files.createTempDirectory("imdtravel-cache");
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + dir.resolve("sales.db"));
    }

    @Autowired LastValidValueRepository repository;
    @Autowired TestEntityManager em;

    private final ExchangeClient exchange = mock(ExchangeClient.class);
    private long now = 1_000_000;
    private CacheService cache;

    @BeforeEach
    void setUp() {
        cache = cacheWith(repository);
    }

    @Test
    void taxaValeAteAIdadeMaximaENaoDepois() {
        cache.saveRate(rate("5.478412", "t1"));
        flush();

        now += MINUTE;
        assertThat(cache.findRate()).hasValueSatisfying(r -> {
            assertThat(r.rate()).isEqualByComparingTo("5.478412");
            assertThat(r.asOf()).isEqualTo("t1");
        });
        now += 1;
        assertThat(cache.findRate()).isEmpty();
    }

    @Test
    void precoValeAteAIdadeMaximaENaoDepois() {
        cache.savePrice("IMD100", "2026-12-01", new BigDecimal("350.50"));
        flush();

        now += HOUR;
        assertThat(cache.findPrice("IMD100", "2026-12-01"))
                .hasValueSatisfying(p -> assertThat(p).isEqualByComparingTo("350.50"));
        now += 1;
        assertThat(cache.findPrice("IMD100", "2026-12-01")).isEmpty();
    }

    @Test
    void gravarDeNovoSubstituiOValorERecomecaAIdade() {
        cache.saveRate(rate("5.1", "t1"));
        flush();
        now += MINUTE;
        cache.saveRate(rate("5.2", "t2"));
        flush();
        now += MINUTE;

        assertThat(repository.count()).isEqualTo(1);
        assertThat(cache.findRate())
                .hasValueSatisfying(r -> assertThat(r.rate()).isEqualByComparingTo("5.2"));
    }

    @Test
    void cadaVooEDiaTemOSeuPreco() {
        cache.savePrice("IMD100", "2026-12-01", new BigDecimal("350.50"));
        cache.savePrice("IMD100", "2026-12-02", new BigDecimal("362.75"));
        cache.savePrice("IMD200", "2026-12-01", new BigDecimal("420.50"));
        flush();

        assertThat(cache.findPrice("IMD100", "2026-12-01"))
                .hasValueSatisfying(p -> assertThat(p).isEqualByComparingTo("350.50"));
        assertThat(cache.findPrice("IMD100", "2026-12-02"))
                .hasValueSatisfying(p -> assertThat(p).isEqualByComparingTo("362.75"));
        assertThat(cache.findPrice("IMD300", "2026-12-01")).isEmpty();
    }

    @Test
    void idadeDaTaxaContaDoAsOfENaoDaChegada() {
        now = Instant.parse("2026-12-02T12:00:10Z").toEpochMilli();
        cache.saveRate(rate("5.1", "2026-12-02T12:00:00Z"));   // já chegou com 10 s
        flush();

        now += MINUTE - 10_000;
        assertThat(cache.findRate()).isPresent();
        now += 1;
        assertThat(cache.findRate()).isEmpty();
    }

    @Test
    void asOfNoFuturoNaoProlongaAVidaDaTaxa() {
        now = Instant.parse("2026-12-02T12:00:00Z").toEpochMilli();
        cache.saveRate(rate("5.1", "2026-12-02T13:00:00Z"));
        flush();

        assertThat(cache.findRate()).isPresent();
        now += MINUTE + 1;
        assertThat(cache.findRate()).isEmpty();
    }

    @Test
    void valorObtidoNoFuturoNaoEUsado() {
        cache.saveRate(rate("5.1", "t1"));
        now -= 1;   // o relógio da máquina voltou

        assertThat(cache.findRate()).isEmpty();
    }

    @Test
    void renovacaoGuardaSoTaxaValidaENuncaLancaExcecao() {
        when(exchange.getRate()).thenReturn(rate("5.1", "t1"), rate("0", "t2"), null)
                .thenThrow(new ResourceAccessException("exchange fora do ar"));

        for (int i = 0; i < 4; i++) {
            cache.refreshRate();
        }

        assertThat(cache.findRate()).hasValueSatisfying(r -> assertThat(r.asOf()).isEqualTo("t1"));
    }

    @Test
    void erroDoBancoNaoSaiDoCache() {
        LastValidValueRepository broken = mock(LastValidValueRepository.class);
        when(broken.save(any(LastValidValue.class))).thenThrow(new DataAccessResourceFailureException("disco"));
        when(broken.findById(any())).thenThrow(new DataAccessResourceFailureException("disco"));
        CacheService cacheSemBanco = cacheWith(broken);

        cacheSemBanco.saveRate(rate("5.1", "t1"));
        cacheSemBanco.savePrice("IMD100", "2026-12-01", BigDecimal.TEN);

        assertThat(cacheSemBanco.findRate()).isEmpty();
        assertThat(cacheSemBanco.findPrice("IMD100", "2026-12-01")).isEmpty();
    }

    private CacheService cacheWith(LastValidValueRepository repo) {
        ImdTravelProperties props = new ImdTravelProperties(null, null, null, null, null,
                new ImdTravelProperties.Timeouts(null, null, null, null, null, null, Duration.ofSeconds(30)),
                new ImdTravelProperties.Cache(Duration.ofMillis(MINUTE), Duration.ofMillis(HOUR), null),
                null, null, null);
        return new CacheService(repo, mock(AirlinesHubClient.class), exchange,
                new RateValidator(new BigDecimal("5.0"), new BigDecimal("6.0")),
                CircuitBreakerRegistry.ofDefaults(), new JsonLogger(), props, () -> now);
    }

    private static ExchangeRate rate(String value, String asOf) {
        return new ExchangeRate(new BigDecimal(value), asOf);
    }

    /** Força a ida ao banco, em vez do cache de 1º nível da transação do teste. */
    private void flush() {
        em.flush();
        em.clear();
    }
}
