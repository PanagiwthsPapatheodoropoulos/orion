package com.orion.ingestion.remediation.dto;

import com.orion.ingestion.remediation.enums.RemediationActionType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.Map;

public record ProposeActionRequest(
        @NotBlank String incident_id,
        @NotBlank String service_name,
        @NotNull RemediationActionType action_type,
        Map<String, Object> parameters
) {}
