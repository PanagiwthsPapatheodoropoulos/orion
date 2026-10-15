package com.orion.ingestion.otlp.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record Span(
        String traceId, String spanId, String parentSpanId, String name, int kind,
        long startTimeUnixNano, long endTimeUnixNano,
        List<KeyValue> attributes, Status status, List<SpanEvent> events
) {
    @JsonCreator
    public Span {}

    /** Keeps existing call sites and tests compiling. */
    public Span(String traceId, String spanId, String parentSpanId, String name, int kind,
                long startTimeUnixNano, long endTimeUnixNano, List<KeyValue> attributes, Status status) {
        this(traceId, spanId, parentSpanId, name, kind, startTimeUnixNano, endTimeUnixNano, attributes, status, List.of());
    }
}
