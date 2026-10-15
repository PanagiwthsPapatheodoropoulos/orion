package com.orion.ingestion.config;

public record ServiceThresholds(double errorRateThreshold, double p99LatencyThresholdMs, int windowSeconds) {}
