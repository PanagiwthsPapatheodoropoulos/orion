package com.orion.ingestion.remediation.repository;

import com.orion.ingestion.remediation.entity.RemediationActionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface RemediationActionRepository extends JpaRepository<RemediationActionEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from RemediationActionEntity a where a.id = :id")
    Optional<RemediationActionEntity> findByIdForUpdate(@Param("id") String id);

    List<RemediationActionEntity> findByIncidentIdOrderByCreatedAtAsc(String incidentId);

    List<RemediationActionEntity> findByIncidentIdOrderByCreatedAtDesc(String incidentId);

    @Modifying
    @Query("update RemediationActionEntity a set a.state = 'SUPERSEDED', a.updatedAt = :now " +
           "where a.incidentId = :incidentId and a.state in ('PROPOSED', 'AUTO_APPROVED') and a.id <> :excludeId")
    int supersedePendingActions(@Param("incidentId") String incidentId,
                                @Param("excludeId") String excludeId,
                                @Param("now") Instant now);

    List<RemediationActionEntity> findByStateAndExpiresAtBefore(com.orion.ingestion.remediation.enums.RemediationState state, Instant cutoff);

    List<RemediationActionEntity> findByStateAndUpdatedAtBefore(com.orion.ingestion.remediation.enums.RemediationState state, Instant cutoff);
}
