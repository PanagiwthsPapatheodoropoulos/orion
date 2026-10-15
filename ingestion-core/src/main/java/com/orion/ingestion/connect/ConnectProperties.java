package com.orion.ingestion.connect;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "orion.connect")
public record ConnectProperties(
        @DefaultValue("/workspace") String workspaceRoot,
        @DefaultValue("") String hostRoot,
        @DefaultValue("52318") String collectorPort,
        @DefaultValue("orion_default") String orionNetwork,
        @DefaultValue("https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/latest/download/opentelemetry-javaagent.jar") String javaAgentUrl,
        @DefaultValue("") String javaAgentSha256,
        // Pin these to a tested tag in production; they are copied into a volume by a one-shot helper container.
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-nodejs:latest") String nodeAgentImage,
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-python:latest") String pythonAgentImage,
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-dotnet:latest") String dotnetAgentImage,
        // 1.0 = keep every trace. For high-traffic apps use e.g. 0.1 (parent-based, so traces stay complete).
        @DefaultValue("1.0") String traceSampleRatio,
        // Service names that exist as DNS aliases on the ORION network (used to detect name collisions).
        @DefaultValue("floci,floci-init,kafka,redis,postgres,otel-collector,docker-proxy,diagnostic-agent,ingestion-core,rca-worker,ui,nginx,prometheus,grafana") List<String> orionServices) {}
