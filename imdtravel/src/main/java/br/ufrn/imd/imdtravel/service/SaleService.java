package br.ufrn.imd.imdtravel.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.ufrn.imd.imdtravel.config.ImdTravelProperties;
import br.ufrn.imd.imdtravel.controller.dto.SaleResponse;
import br.ufrn.imd.imdtravel.domain.PendingBonus;
import br.ufrn.imd.imdtravel.domain.Sale;
import br.ufrn.imd.imdtravel.domain.SaleStatus;
import br.ufrn.imd.imdtravel.repository.PendingBonusRepository;
import br.ufrn.imd.imdtravel.repository.SaleRepository;

@Service
public class SaleService {

    private final SaleRepository repository;
    private final PendingBonusRepository bonusRepository;
    private final Duration firstRetryDelay;

    public SaleService(SaleRepository repository, PendingBonusRepository bonusRepository,
                       ImdTravelProperties props) {
        this.repository = repository;
        this.bonusRepository = bonusRepository;
        // O reenvio só pode pegar o bônus depois que a tentativa da própria compra terminou.
        this.firstRetryDelay = props.timeouts().bonus().plus(props.bonus().retryInitialDelay());
    }

    /** P5: a venda confirmada e o bônus devido por ela são gravados juntos, ou nenhum dos dois. */
    @Transactional
    public PendingBonus recordWithBonus(String correlationId, String transactionId, String flight,
                                        String day, String user, BigDecimal valueUSD,
                                        BigDecimal valueBRL, Instant ts, int bonus) {
        record(correlationId, transactionId, flight, day, user, valueUSD, valueBRL, ts);
        return bonusRepository.save(new PendingBonus(correlationId, transactionId, user, bonus,
                System.currentTimeMillis() + firstRetryDelay.toMillis()));
    }

    @Transactional
    public Sale record(String correlationId, String transactionId, String flight, String day,
                       String user, BigDecimal valueUSD, BigDecimal valueBRL, Instant ts) {
        return repository.save(new Sale(correlationId, transactionId, flight, day,
                user, valueUSD, valueBRL, ts));
    }

    @Transactional(readOnly = true)
    public List<SaleResponse> listAll() {
        return repository.findAllByOrderByIdAsc().stream().map(SaleResponse::from).toList();
    }
    @Transactional
    public Sale recordUncertain(String correlationId, String flight, String day, String user,
                                BigDecimal valueUSD, BigDecimal valueBRL, Instant ts) {
        return repository.save(new Sale(correlationId, null, flight, day, user,
                valueUSD, valueBRL, ts, SaleStatus.UNCERTAIN));
    }
}
