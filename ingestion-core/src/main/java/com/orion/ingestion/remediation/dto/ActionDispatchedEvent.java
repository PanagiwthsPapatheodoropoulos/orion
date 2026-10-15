package com.orion.ingestion.remediation.dto;

import com.orion.ingestion.remediation.enums.RemediationActionType;

import java.util.Map;

public record ActionDispatchedEvent(
        String actionId,
        String incidentId,
        String serviceName,
        RemediationActionType actionType,
        Map<String, Object> parameters,
        String diff,
        long issuedAtEpochSec,
        long expiresAtEpochSec
) {}
