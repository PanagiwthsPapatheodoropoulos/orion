package com.orion.ingestion.remediation.dto;

import com.orion.ingestion.remediation.enums.RemediationActionType;

import java.util.Map;

public record ProposeRequest(
        String incidentId,
        String serviceName,
        RemediationActionType actionType,
        Map<String, Object> parameters
) {}
