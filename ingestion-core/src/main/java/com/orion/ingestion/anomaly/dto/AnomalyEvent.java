package com.orion.ingestion.anomaly.dto;

import java.time.Instant;

public sealed interface AnomalyEvent permits ErrorRateExceeded, LatencyP99Exceeded {
    String serviceName();
    Instant timestamp();
    double observedValue();
    double thresholdValue();
}
