package com.orion.ingestion.anomaly.dto;

import java.time.Instant;

public record ErrorRateExceeded(
        String serviceName,
        Instant timestamp,
        double observedValue,
        double thresholdValue,
        long totalRequests,
        long errorCount
) implements AnomalyEvent {}
