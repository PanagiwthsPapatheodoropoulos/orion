package com.orion.ingestion.audit.repository;

import com.orion.ingestion.audit.entity.AuditLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;

@Repository
public interface AuditLogRepository extends JpaRepository<AuditLogEntity, Long> {
    @Modifying
    @Query("delete from AuditLogEntity a where a.timestamp < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
