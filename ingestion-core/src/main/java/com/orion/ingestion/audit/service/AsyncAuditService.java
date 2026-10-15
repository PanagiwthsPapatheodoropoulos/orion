package com.orion.ingestion.audit.service;

import com.orion.ingestion.audit.entity.AuditLogEntity;
import com.orion.ingestion.audit.repository.AuditLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncAuditService {

    private final AuditLogRepository repository;

    @Async("auditExecutor")
    public void recordAuditAsync(String principal, String action, String targetResource, String result, String clientIp) {
        try {
            repository.save(AuditLogEntity.of(principal, action, targetResource, result, clientIp));
        } catch (Exception e) {
            log.error("Async audit log persistence failed [principal={}, action={}, target={}]: {}",
                    principal, action, targetResource, e.getMessage());
        }
    }
}
