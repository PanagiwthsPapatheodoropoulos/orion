package com.orion.ingestion.findings;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "orion.findings")
public record FindingProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("12") int quietPeriodSeconds,
        @DefaultValue("3000") int maxSpansPerTrace,
        @DefaultValue("20000") int maxBufferedTraces,
        @DefaultValue("30") int autoResolveMinutes,
        @DefaultValue("15") int infraAutoResolveMinutes,
        @DefaultValue("5") int nPlusOneMinRepeats,
        @DefaultValue("500") long slowQueryMs,
        @DefaultValue("1000") long slowEndpointMs,
        @DefaultValue("0.6") double dominantChildRatio,
        @DefaultValue("3") int sequentialMinCalls,
        @DefaultValue("300") long sequentialMinTotalMs,
        @DefaultValue("3") int retryMinAttempts,
        @DefaultValue("30") int retentionDays,
        @DefaultValue("300000") int maxBufferedSpans,
        @DefaultValue("150") long unboundedQueryMs,
        @DefaultValue("20") long sequentialMinCallMs,
        @DefaultValue("50") int escalateHighAt,
        @DefaultValue("500") int escalateCriticalAt,
        @DefaultValue("1000") long slowInteractionMs) {}
