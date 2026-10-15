package com.orion.ingestion.telemetry.dto;

import com.orion.ingestion.telemetry.enums.TelemetryScenario;

public record InjectRequest(
        String sourceService,
        String targetService,
        String downstreamService,
        String route,
        TelemetryScenario scenario,
        Integer count,
        Double errorRate,
        Long latencyMs
) {}
