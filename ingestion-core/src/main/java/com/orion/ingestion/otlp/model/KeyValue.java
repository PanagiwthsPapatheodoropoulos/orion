package com.orion.ingestion.otlp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record KeyValue(String key, AnyValue value) {}
