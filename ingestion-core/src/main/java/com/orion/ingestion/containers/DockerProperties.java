package com.orion.ingestion.containers;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "orion.docker")
public record DockerProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("http://docker-proxy:2375") String proxyUrl,
        @DefaultValue("orion") List<String> hiddenProjects,
        @DefaultValue("") String adminProxyUrl) {}
