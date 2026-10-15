package com.orion.ingestion.otlp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SpanEvent(String name, long timeUnixNano, List<KeyValue> attributes) {}
