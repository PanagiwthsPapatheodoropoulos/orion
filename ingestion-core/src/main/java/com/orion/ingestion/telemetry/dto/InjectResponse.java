package com.orion.ingestion.telemetry.dto;

import com.orion.ingestion.telemetry.enums.TelemetryScenario;

public record InjectResponse(
        String status,
        int tracesDispatched,
        int errorsInjected,
        TelemetryScenario scenario,
        String sourceService,
        String targetService,
        String downstreamService,
        int otelCollectorStatus
) {}
