package com.orion.ingestion.threshold.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "anomaly_thresholds")
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ThresholdEntity {
    @Id
    @Column(name = "service_name")
    private String serviceName;

    @Column(name = "error_rate_threshold")
    private double errorRateThreshold;

    @Column(name = "p99_latency_threshold_ms")
    private double p99LatencyThresholdMs;

    @Column(name = "window_seconds")
    private int windowSeconds;

    @Column(name = "updated_at")
    @Builder.Default
    private Instant updatedAt = Instant.now();
}
