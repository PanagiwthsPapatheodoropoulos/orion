package com.orion.ingestion.telemetry.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum TelemetryScenario {
    HEALTHY,
    DEGRADED,
    ANOMALY;

    @JsonCreator
    public static TelemetryScenario fromString(String value) {
        if (value == null || value.isBlank()) {
            return HEALTHY;
        }
        for (TelemetryScenario scenario : values()) {
            if (scenario.name().equalsIgnoreCase(value.trim())) {
                return scenario;
            }
        }
        return HEALTHY;
    }
}
