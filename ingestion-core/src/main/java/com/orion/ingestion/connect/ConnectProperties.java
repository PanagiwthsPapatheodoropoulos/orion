package com.orion.ingestion.connect;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;
import java.util.ArrayList;

@ConfigurationProperties(prefix = "orion.connect")
public record ConnectProperties(
        @DefaultValue("/workspace") String workspaceRoot,
        @DefaultValue("") String hostRoot,
        @DefaultValue("") String hostRoot2,
        @DefaultValue("") String hostRoot3,
        @DefaultValue("") String hostRoot4,
        @DefaultValue("52318") String collectorPort,
        @DefaultValue("52317") String collectorGrpcPort,
        @DefaultValue("52305") String uiPort,
        @DefaultValue("52360") String webInjectPort,
        @DefaultValue("orion_default") String orionNetwork,
        @DefaultValue("https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.10.0/opentelemetry-javaagent.jar") String javaAgentUrl,
        @DefaultValue("d05f6e36fac8db629263a6aaec2841cc934d064d7b19bfe38425b604b8b54926") String javaAgentSha256,
        // false = the agent is installed only when ORION_CONNECT_JAVA_AGENT_SHA256 matches. true = throw-away dev machines only.
        @DefaultValue("false") boolean allowUnverifiedAgent,
        // Pin these to a tested tag in production; they are copied into a volume by a one-shot helper container.
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-nodejs:0.53.0") String nodeAgentImage,
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-python:0.48b0") String pythonAgentImage,
        @DefaultValue("ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-dotnet:1.2.0") String dotnetAgentImage,
        // 1.0 = keep every trace. For high-traffic apps use e.g. 0.1 (parent-based, so traces stay complete).
        @DefaultValue("1.0") String traceSampleRatio,
        // Service names that exist as DNS aliases on the ORION network (used to detect name collisions).
        @DefaultValue("floci,floci-init,kafka,redis,postgres,otel-collector,docker-proxy,diagnostic-agent,ingestion-core,rca-worker,ui,nginx,prometheus,grafana") List<String> orionServices,
        // Java agent captures the call-site stack only for spans at least this long. N+1 queries are short: lower it (for example 2ms) on dev machines.
        @DefaultValue("20ms") String javaStacktraceMinDuration,
        // .NET agent folder: "" = detect (CPU of this Docker host, musl when the image is Alpine). Force with e.g. linux-musl-arm64.
        @DefaultValue("") String dotnetPlatform) {

    /** One mounted folder: its path inside the container and the path on the user's machine. */
    public record Root(int index, String container, String host) {}

    /** Primary folder first, then the optional extra ones (mounted at /workspace2..4). */
    public List<Root> roots() {
        List<Root> out = new ArrayList<>();
        out.add(new Root(1, workspaceRoot, hostRoot));
        String[] extra = {hostRoot2, hostRoot3, hostRoot4};
        for (int i = 0; i < extra.length; i++) {
            if (extra[i] != null && !extra[i].isBlank()) out.add(new Root(i + 2, "/workspace" + (i + 2), extra[i]));
        }
        return out;
    }
}
