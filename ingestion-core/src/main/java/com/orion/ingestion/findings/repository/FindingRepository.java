package com.orion.ingestion.findings.repository;

import com.orion.ingestion.findings.entity.FindingEntity;
import com.orion.ingestion.findings.enums.FindingStatus;
import com.orion.ingestion.findings.enums.FindingType;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface FindingRepository extends JpaRepository<FindingEntity, Long> {
    Optional<FindingEntity> findByFingerprint(String fingerprint);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FindingEntity f where f.id = :id")
    Optional<FindingEntity> findByIdForUpdate(@Param("id") Long id);

    /** Serialises concurrent upserts from several replicas, so occurrence counts are not lost. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FindingEntity f where f.fingerprint = :fp")
    Optional<FindingEntity> findByFingerprintForUpdate(@Param("fp") String fp);

    String SEVERITY_RANK = "case f.severity when com.orion.ingestion.findings.enums.FindingSeverity.CRITICAL then 0 "
            + "when com.orion.ingestion.findings.enums.FindingSeverity.HIGH then 1 "
            + "when com.orion.ingestion.findings.enums.FindingSeverity.MEDIUM then 2 else 3 end";

    /** Severity first, THEN limit: urgent findings can no longer be cut off by newer low-severity ones. */
    @Query("select f from FindingEntity f where f.status in :statuses order by " + SEVERITY_RANK + ", f.lastSeen desc")
    List<FindingEntity> listByStatus(@Param("statuses") Collection<FindingStatus> statuses, Pageable page);

    @Query("select f from FindingEntity f where f.status in :statuses and f.service = :service order by " + SEVERITY_RANK + ", f.lastSeen desc")
    List<FindingEntity> listByStatusAndService(@Param("statuses") Collection<FindingStatus> statuses,
                                               @Param("service") String service, Pageable page);

    /** Scope filter IN the database (exact names + "<project>-/_/./:" prefixes), so one noisy project cannot push another out of the page. */
    @Query("select f from FindingEntity f where f.status in :statuses and (lower(f.service) in :names"
            + " or lower(f.service) like :p1 escape '!' or lower(f.service) like :p2 escape '!'"
            + " or lower(f.service) like :p3 escape '!' or lower(f.service) like :p4 escape '!')"
            + " order by " + SEVERITY_RANK + ", f.lastSeen desc")
    List<FindingEntity> listScoped(@Param("statuses") Collection<FindingStatus> statuses, @Param("names") Collection<String> names,
                                   @Param("p1") String p1, @Param("p2") String p2, @Param("p3") String p3, @Param("p4") String p4,
                                   Pageable page);

    List<FindingEntity> findByStatusInOrderByLastSeenDesc(Collection<FindingStatus> statuses, Pageable page);

    @Modifying
    @Query("update FindingEntity f set f.status = :to where f.status in :from and f.source = :source and f.lastSeen < :cutoff")
    int autoResolve(@Param("to") FindingStatus to, @Param("from") Collection<FindingStatus> from,
                    @Param("source") String source, @Param("cutoff") Instant cutoff);

    List<FindingEntity> findByStatusInAndServiceOrderByLastSeenDesc(Collection<FindingStatus> statuses, String service, Pageable page);

    @Modifying
    @Query("delete from FindingEntity f where f.status in :statuses and f.lastSeen < :cutoff")
    int purge(@Param("statuses") Collection<FindingStatus> statuses, @Param("cutoff") Instant cutoff);

    /** "Start fresh": closes the given container-level findings in one statement. */
    @Modifying
    @Query("update FindingEntity f set f.status = :to, f.updatedBy = :by where f.source = 'INFRA' and f.status in :from and f.type in :types and f.id in :ids")
    int resolveRuntimeByIds(@Param("to") FindingStatus to, @Param("by") String by, @Param("from") Collection<FindingStatus> from,
                            @Param("types") Collection<FindingType> types, @Param("ids") Collection<Long> ids);

    /** Used when a project is forgotten: removes every finding reported by its services (names are lower-cased). */
    @Modifying
    @Query("delete from FindingEntity f where lower(f.service) in :services")
    int purgeServices(@Param("services") Collection<String> services);
}
