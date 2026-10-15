package com.orion.ingestion.findings.dto;

import com.orion.ingestion.findings.enums.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Map;

public record InfraFindingRequest(
        @NotNull FindingType type, @NotNull FindingSeverity severity,
        @NotBlank String service, @NotBlank String resource,
        @NotBlank String title, @NotBlank String summary, Map<String, Object> evidence) {}
