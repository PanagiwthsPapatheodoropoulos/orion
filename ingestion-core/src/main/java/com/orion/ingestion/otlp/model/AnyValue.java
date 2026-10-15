package com.orion.ingestion.otlp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record AnyValue(String stringValue, Long intValue, Double doubleValue, Boolean boolValue) {
    public Object getActualValue() {
        if (stringValue != null) return stringValue;
        if (intValue != null) return intValue;
        if (doubleValue != null) return doubleValue;
        if (boolValue != null) return boolValue;
        return null;
    }
}
