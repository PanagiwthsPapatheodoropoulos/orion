package com.orion.ingestion.threshold.dto;

public record ThresholdDto(
        String serviceName,
        double errorRateThreshold,
        double p99LatencyThresholdMs,
        int windowSeconds
) {}
