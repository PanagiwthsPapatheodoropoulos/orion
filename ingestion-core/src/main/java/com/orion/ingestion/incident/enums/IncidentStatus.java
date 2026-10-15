package com.orion.ingestion.incident.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum IncidentStatus {
    OPEN,
    RESOLVED,
    INVESTIGATING;

    @JsonCreator
    public static IncidentStatus fromString(String value) {
        if (value == null || value.isBlank()) {
            return OPEN;
        }
        for (IncidentStatus s : values()) {
            if (s.name().equalsIgnoreCase(value.trim())) {
                return s;
            }
        }
        return OPEN;
    }
}
