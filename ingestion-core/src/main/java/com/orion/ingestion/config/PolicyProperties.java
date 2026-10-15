package com.orion.ingestion.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "orion.remediation.policy")
public record PolicyProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("RESTART_CONTAINER,INCREASE_MEMORY_LIMIT") List<String> autoApprovedActions,
        @DefaultValue("SCALE_REPLICAS,FLUSH_CONNECTION_POOL") List<String> requireApprovalActions,
        @DefaultValue("DELETE_VOLUME") List<String> blockedActions,
        @DefaultValue("payment-service,billing-service,auth-service") List<String> protectedServices,
        @DefaultValue("2048") int maxMemoryLimitMb,
        @DefaultValue("20") int maxMemoryIncreasePercent) {}
