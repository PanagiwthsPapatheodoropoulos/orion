package com.orion.ingestion.fixes;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "orion.fixes")
public record FixProperties(
        @DefaultValue("") String aiApiKey,
        @DefaultValue("https://api.anthropic.com/v1/messages") String aiUrl,
        @DefaultValue("claude-sonnet-5-5") String aiModel,
        @DefaultValue("4096") int aiMaxTokens,
        @DefaultValue("30") int contextLines,
        @DefaultValue("300000") long maxFileBytes,
        @DefaultValue("true") boolean applyEnabled) {}
