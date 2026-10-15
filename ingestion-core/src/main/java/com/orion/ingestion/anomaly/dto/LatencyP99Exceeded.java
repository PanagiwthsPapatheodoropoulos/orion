package com.orion.ingestion.anomaly.dto;

import java.time.Instant;

public record LatencyP99Exceeded(
        String serviceName,
        Instant timestamp,
        double observedValue,
        double thresholdValue,
        int windowSeconds
) implements AnomalyEvent {}
