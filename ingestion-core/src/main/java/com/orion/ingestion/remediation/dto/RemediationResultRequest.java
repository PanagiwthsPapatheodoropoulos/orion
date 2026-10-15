package com.orion.ingestion.remediation.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.Map;

public record RemediationResultRequest(
        String action_id,
        @NotBlank String status,
        Map<String, Object> result
) {}
