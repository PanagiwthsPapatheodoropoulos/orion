package com.orion.ingestion.remediation.dto;

import com.orion.ingestion.remediation.enums.RemediationActionType;
import com.orion.ingestion.remediation.enums.RemediationState;

public record ActionStatusEvent(
        String actionId,
        String incidentId,
        String serviceName,
        RemediationActionType actionType,
        RemediationState state,
        String actor,
        String details,
        String diff
) {}
