package com.orion.ingestion.audit.service;

import com.orion.ingestion.audit.repository.AuditLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

@Service
@RequiredArgsConstructor
public class AuditRetention {
    private final AuditLogRepository repo;

    @Value("${orion.audit.retention-days:90}")
    private int retentionDays;

    @Scheduled(cron = "${orion.audit.cleanup-cron:0 30 3 * * *}")
    @Transactional
    public void purge() {
        repo.deleteOlderThan(Instant.now().minus(Duration.ofDays(retentionDays)));
    }
}
