package com.orion.ingestion.remediation.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum RemediationActionType {
    RESTART_CONTAINER,
    FLUSH_CONNECTION_POOL,
    SCALE_REPLICAS,
    INCREASE_MEMORY_LIMIT,
    DELETE_VOLUME,
    NO_ACTION_REQUIRED;

    @JsonCreator
    public static RemediationActionType fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("action_type is required");
        }
        String v = value.trim();
        if ("NO_ACTION".equalsIgnoreCase(v)) return NO_ACTION_REQUIRED;
        for (RemediationActionType type : values()) {
            if (type.name().equalsIgnoreCase(v)) return type;
        }
        throw new IllegalArgumentException("Unknown action type: " + value);
    }
}
