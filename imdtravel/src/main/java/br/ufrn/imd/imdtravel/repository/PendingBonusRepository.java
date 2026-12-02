package br.ufrn.imd.imdtravel.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import br.ufrn.imd.imdtravel.domain.BonusStatus;
import br.ufrn.imd.imdtravel.domain.PendingBonus;

public interface PendingBonusRepository extends JpaRepository<PendingBonus, Long> {

    /** Bônus cuja hora de tentar já chegou, do mais antigo para o mais novo. */
    List<PendingBonus> findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            BonusStatus status, long now);

    long countByUserAndCorrelationIdAndAmountAndStatus(
            String user, String correlationId, int amount, BonusStatus status);
}
