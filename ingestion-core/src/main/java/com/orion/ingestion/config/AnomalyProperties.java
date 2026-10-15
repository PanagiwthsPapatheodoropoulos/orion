package com.orion.ingestion.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "orion.anomaly")
public record AnomalyProperties(
        @DefaultValue("300") long cooldownSeconds,
        @DefaultValue("20") long minSamples,
        @DefaultValue("10000") long evaluationIntervalMs,
        @DefaultValue("5") int maxWindowBuckets,
        @DefaultValue("900") long edgeTtlSeconds,
        @DefaultValue("5,10,25,50,100,250,500,1000,1500,2500,5000,10000") List<Long> latencyBucketsMs) {}
