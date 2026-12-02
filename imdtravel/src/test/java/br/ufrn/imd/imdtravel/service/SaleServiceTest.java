package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import br.ufrn.imd.imdtravel.domain.Sale;
import br.ufrn.imd.imdtravel.domain.SaleStatus;
import br.ufrn.imd.imdtravel.repository.SaleRepository;

@ExtendWith(MockitoExtension.class)
class SaleServiceTest {

    @Mock SaleRepository repository;
    @InjectMocks SaleService service;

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