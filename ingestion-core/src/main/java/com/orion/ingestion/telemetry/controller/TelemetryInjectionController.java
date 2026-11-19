package com.orion.ingestion.telemetry.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.telemetry.dto.InjectRequest;
import com.orion.ingestion.telemetry.dto.InjectResponse;
import com.orion.ingestion.telemetry.enums.TelemetryScenario;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Slf4j
@Tag(name = "Telemetry Studio", description = "Dynamic OpenTelemetry traffic injection and incident simulation")
@RestController
@RequestMapping("/api/telemetry")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
@ConditionalOnProperty(
        name = "orion.telemetry-studio.enabled", havingValue = "true", matchIfMissing = true)
public class TelemetryInjectionController {

    private final ObjectMapper objectMapper;

    @Value("${orion.otel.collector-url:http://otel-collector:4318/v1/traces}")
    private String otelCollectorUrl;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Operation(summary = "Inject real dynamic OpenTelemetry traces to test topology, SLIs, and anomaly detection")
    @ApiResponse(responseCode = "200", description = "Traces successfully dispatched to OpenTelemetry Collector")
    @PostMapping("/inject")
    public ResponseEntity<?> injectTelemetry(@RequestBody InjectRequest req) {
        String source = req.sourceService() == null ? "" : req.sourceService().trim();
        String target = req.targetService() == null ? "" : req.targetService().trim();
        if (source.isEmpty() || target.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "sourceService and targetService are required: pick them from the discovered topology"));
        }
        String downstream = (req.downstreamService() != null && !req.downstreamService().isBlank())
                ? req.downstreamService().trim()
                : null;
        String route = (req.route() != null && !req.route().isBlank()) ? req.route().trim() : "/";

        for (String n : Arrays.asList(source, target, downstream)) {
            if (n != null && !n.matches("[A-Za-z0-9_.:-]{1,100}")) {
                return ResponseEntity.badRequest().body(Map.of("error", "service names may only contain letters, digits and _ . : - (max 100 chars)"));
            }
        }
        if (route.length() > 200) {
            return ResponseEntity.badRequest().body(Map.of("error", "route is too long"));
        }
        TelemetryScenario scenario = (req.scenario() != null) ? req.scenario() : TelemetryScenario.HEALTHY;
        int count = (req.count() != null && req.count() > 0) ? Math.min(req.count(), 100) : 10;

        // explicit request values win for every scenario; the scenario only supplies defaults
        double defaultErrorRate = switch (scenario) {
            case ANOMALY -> 0.45;
            case DEGRADED -> 0.05;
            default -> 0.0;
        };
        double targetErrorRate = req.errorRate() != null
                ? Math.max(0.0, Math.min(1.0, req.errorRate())) : defaultErrorRate;

        long defaultLatency = switch (scenario) {
            case DEGRADED -> 750L;
            case ANOMALY -> 350L;
            default -> 35L;
        };
        long baseLatency = (req.latencyMs() != null && req.latencyMs() > 0)
                ? Math.min(req.latencyMs(), 60_000L) : defaultLatency;

        List<Map<String, Object>> resourceSpansList = new ArrayList<>();
        int errorsInjected = 0;

        long nowNano = System.currentTimeMillis() * 1_000_000L;

        for (int i = 0; i < count; i++) {
            boolean isError = ThreadLocalRandom.current().nextDouble() < targetErrorRate;
            if (isError) errorsInjected++;

            long jitter = ThreadLocalRandom.current().nextLong(5, 25);
            long latency = Math.max(5, baseLatency + (isError ? 200 : jitter));
            long latencyNano = latency * 1_000_000L;
            long startNano = nowNano + (i * 2_000_000L);
            long endNano = startNano + latencyNano;

            String traceId = generateHex(32);
            String rootSpanId = generateHex(16);
            String clientSpanId = generateHex(16);
            String targetServerSpanId = generateHex(16);
            String downstreamClientSpanId = generateHex(16);
            String downstreamServerSpanId = generateHex(16);

            int statusCode = isError ? 2 : 1; // 1 = OK, 2 = ERROR
            int httpStatus = isError ? 500 : 200;

            // 1. Source Service Spans (Root Inbound + Client Call to Target)
            List<Map<String, Object>> sourceSpans = new ArrayList<>();
            sourceSpans.add(createSpan(
                    traceId, rootSpanId, "",
                    "GET " + route, 2, // SPAN_KIND_SERVER
                    startNano, endNano,
                    List.of(
                            createAttr("http.route", route),
                            createAttr("http.status_code", httpStatus)
                    ),
                    statusCode
            ));
            sourceSpans.add(createSpan(
                    traceId, clientSpanId, rootSpanId,
                    "CALL " + target, 3, // SPAN_KIND_CLIENT
                    startNano + 1_000_000L, endNano - 1_000_000L,
                    List.of(
                            createAttr("peer.service", target),
                            createAttr("http.status_code", httpStatus)
                    ),
                    statusCode
            ));
            resourceSpansList.add(createResourceSpan(source, sourceSpans));

            // 2. Target Service Spans (Server receiver + optional Client call to Downstream)
            List<Map<String, Object>> targetSpans = new ArrayList<>();
            targetSpans.add(createSpan(
                    traceId, targetServerSpanId, clientSpanId,
                    "GET " + route, 2, // SPAN_KIND_SERVER
                    startNano + 1_500_000L, endNano - 1_500_000L,
                    List.of(
                            createAttr("http.route", route),
                            createAttr("http.status_code", httpStatus)
                    ),
                    statusCode
            ));

            if (downstream != null) {
                targetSpans.add(createSpan(
                        traceId, downstreamClientSpanId, targetServerSpanId,
                        "CALL " + downstream, 3, // SPAN_KIND_CLIENT
                        startNano + 2_000_000L, endNano - 2_000_000L,
                        List.of(
                                createAttr("peer.service", downstream),
                                createAttr("http.status_code", httpStatus)
                        ),
                        statusCode
                ));
            }
            resourceSpansList.add(createResourceSpan(target, targetSpans));

            // 3. Optional Downstream Service Span (e.g. database or third-party)
            if (downstream != null) {
                List<Map<String, Object>> downstreamSpans = new ArrayList<>();
                downstreamSpans.add(createSpan(
                        traceId, downstreamServerSpanId, downstreamClientSpanId,
                        "EXECUTE " + downstream, 2, // SPAN_KIND_SERVER
                        startNano + 2_500_000L, endNano - 2_500_000L,
                        List.of(
                                createAttr("db.system", downstream),
                                createAttr("http.status_code", httpStatus)
                        ),
                        statusCode
                ));
                resourceSpansList.add(createResourceSpan(downstream, downstreamSpans));
            }
        }

        Map<String, Object> otlpPayload = Map.of("resourceSpans", resourceSpansList);

        try {
            String jsonPayload = objectMapper.writeValueAsString(otlpPayload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(otelCollectorUrl))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .timeout(Duration.ofSeconds(4))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() / 100 != 2) {
                log.warn("OTel Collector refused the injected traces: HTTP {}", response.statusCode());
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                        .body(Map.of("error", "The OTel Collector rejected the traces (HTTP " + response.statusCode() + ")"));
            }
            log.info("Injected {} traces (scenario={}, errors={}, otelStatus={})",
                    count, scenario, errorsInjected, response.statusCode());

            return ResponseEntity.ok(new InjectResponse(
                    "INGESTED",
                    count,
                    errorsInjected,
                    scenario,
                    source,
                    target,
                    downstream,
                    response.statusCode()
            ));
        } catch (Exception e) {
            log.error("Failed to forward telemetry to OpenTelemetry collector at {}", otelCollectorUrl, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to forward to OTel Collector: " + e.getMessage()));
        }
    }

    private Map<String, Object> createResourceSpan(String serviceName, List<Map<String, Object>> spans) {
        return Map.of(
                "resource", Map.of(
                        "attributes", List.of(
                                Map.of(
                                        "key", "service.name",
                                        "value", Map.of("stringValue", serviceName)
                                ),
                                // flag read by TraceAnalyzer (no findings) and TraceConsumer (no route discovery)
                                Map.of(
                                        "key", "orion.synthetic",
                                        "value", Map.of("stringValue", "true")
                                )
                        )
                ),
                "scopeSpans", List.of(
                        Map.of("spans", spans)
                )
        );
    }

    private Map<String, Object> createSpan(
            String traceId, String spanId, String parentSpanId,
            String name, int kind, long startNano, long endNano,
            List<Map<String, Object>> attributes, int statusCode
    ) {
        Map<String, Object> span = new HashMap<>();
        span.put("traceId", traceId);
        span.put("spanId", spanId);
        span.put("parentSpanId", parentSpanId);
        span.put("name", name);
        span.put("kind", kind);
        span.put("startTimeUnixNano", String.valueOf(startNano));
        span.put("endTimeUnixNano", String.valueOf(endNano));
        span.put("attributes", attributes);
        span.put("status", Map.of("code", statusCode));
        return span;
    }

    private Map<String, Object> createAttr(String key, Object val) {
        if (val instanceof Integer i) {
            return Map.of("key", key, "value", Map.of("intValue", i));
        }
        if (val instanceof Long l) {
            return Map.of("key", key, "value", Map.of("intValue", l));
        }
        return Map.of("key", key, "value", Map.of("stringValue", String.valueOf(val)));
    }

    private String generateHex(int length) {
        StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            sb.append(UUID.randomUUID().toString().replace("-", ""));
        }
        return sb.substring(0, length);
    }
}
