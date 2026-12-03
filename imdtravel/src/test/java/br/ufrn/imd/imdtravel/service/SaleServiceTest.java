package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.domain.Sale;
import br.ufrn.imd.imdtravel.domain.SaleStatus;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;

@ExtendWith(MockitoExtension.class)
class SaleServiceTest {

    @Mock SaleRepository repository;
    @Mock PendingBonusRepository bonusRepository;
    private SaleService service;

    @BeforeEach
    void setUp() {
        ImdTravelProperties props = new ImdTravelProperties(null, null, null, null, null,
                new ImdTravelProperties.Timeouts(null, null, null, Duration.ofSeconds(2), null, null, null),
                null, null,
                new ImdTravelProperties.Bonus(Duration.ofSeconds(1), Duration.ofSeconds(30), 2.0,
                        Duration.ofSeconds(1), Duration.ofSeconds(2)),
                null);
        service = new SaleService(repository, bonusRepository, props);
    }

    @Test
    void recordWithBonusGravaVendaEBonusPendenteForaDoAlcanceDoReenvio() {
        when(bonusRepository.save(any(PendingBonus.class))).thenAnswer(i -> i.getArgument(0));
        long antes = System.currentTimeMillis();

        PendingBonus b = service.recordWithBonus("cid", "tx-1", "IMD100", "2026-12-01", "ana",
                new BigDecimal("350.50"), new BigDecimal("1920.18"), Instant.now(), 350);

        verify(repository).save(any(Sale.class));
        assertThat(b.getStatus()).isEqualTo(BonusStatus.PENDING);
        assertThat(b.getAmount()).isEqualTo(350);
        assertThat(b.isUncertain()).isTrue();   // se o IMDTravel cair agora, confere antes de reenviar
        // timeout da tentativa da compra (2 s) + primeira espera (1 s)
        assertThat(b.getNextAttemptAt()).isGreaterThanOrEqualTo(antes + 3000);
    }

    @Test
    void recordGravaComoConfirmed() {
        when(repository.save(any(Sale.class))).thenAnswer(i -> i.getArgument(0));

        Sale s = service.record("cid", "tx-1", "IMD100", "2026-12-01", "ana",
                new BigDecimal("350.50"), new BigDecimal("1920.18"), Instant.now());

        assertThat(s.getStatus()).isEqualTo(SaleStatus.CONFIRMED);
        assertThat(s.getTransactionId()).isEqualTo("tx-1");
    }

    @Test
    void recordUncertainGravaSemTransactionIdEComoUncertain() {
        when(repository.save(any(Sale.class))).thenAnswer(i -> i.getArgument(0));

        Sale s = service.recordUncertain("cid", "IMD100", "2026-12-01", "ana",
                new BigDecimal("350.50"), new BigDecimal("1920.18"), Instant.now());

        assertThat(s.getStatus()).isEqualTo(SaleStatus.UNCERTAIN);
        assertThat(s.getTransactionId()).isNull();
    }
}