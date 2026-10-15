package com.orion.ingestion.remediation.dto;

import com.orion.ingestion.remediation.enums.RemediationState;

public record RemediationEvaluation(RemediationState state, String reason) {}
