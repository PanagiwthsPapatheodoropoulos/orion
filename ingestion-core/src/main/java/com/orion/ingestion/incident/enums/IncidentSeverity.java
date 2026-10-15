package com.orion.ingestion.incident.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum IncidentSeverity {
    CRITICAL,
    HIGH,
    MEDIUM,
    LOW;

    @JsonCreator
    public static IncidentSeverity fromString(String value) {
        if (value == null || value.isBlank()) {
            return MEDIUM;
        }
        for (IncidentSeverity s : values()) {
            if (s.name().equalsIgnoreCase(value.trim())) {
                return s;
            }
        }
        return MEDIUM;
    }
}
