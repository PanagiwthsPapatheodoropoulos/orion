package com.orion.ingestion.audit.dto;

import java.time.Instant;

public record AuditLogDto(
        String principal,
        String action,
        String targetResource,
        String result,
        String clientIp,
        Instant timestamp
) {}
