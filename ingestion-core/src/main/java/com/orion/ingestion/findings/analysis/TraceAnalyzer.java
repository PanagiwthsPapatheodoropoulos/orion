package com.orion.ingestion.findings.analysis;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.service.FindingAggregator;
import com.orion.ingestion.otlp.model.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import com.orion.ingestion.findings.enums.FindingType;
import com.orion.ingestion.metrics.OriginCounter;
import com.orion.ingestion.metrics.PeerAliases;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.HashSet;
import java.util.Set;

/**
 * Buffers spans per trace id until the trace has been quiet for a few seconds, then runs all detectors on it.
 * The collector partitions traces by id, so all spans of a trace reach the same consumer.
 */
@Slf4j
@Component
public class TraceAnalyzer {

    private final FindingProperties props;
    private final List<Detector> detectors;
    private final FindingAggregator aggregator;
    private final StringRedisTemplate redis;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final Cache<String, TraceBuffer> buffers;
    private final AtomicLong bufferedSpans = new AtomicLong();
    /** Detectors run here, never on the Kafka consumer thread. */
    private final ExecutorService analysisPool = Executors.newFixedThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors() / 2), r -> {
                Thread t = new Thread(r, "orion-trace-analysis");
                t.setDaemon(true);
                return t;
            });

    @PreDestroy
    void shutdown() {
        analysisPool.shutdown();
    }

    private final io.micrometer.core.instrument.Counter dropped;
    private final io.micrometer.core.instrument.Counter evictedIncomplete;

    @Autowired(required = false)
    private PeerAliases peerAliases;

    @Autowired(required = false)
    private OriginCounter originCounter;

    @Value("${orion.findings.trace-keep-per-minute:120}")
    private int traceKeepPerMinute;
    @Value("${orion.findings.trace-keep-minutes:30}")
    private int traceKeepMinutes;
    @Value("${orion.findings.trace-max-rows:400}")
    private int traceMaxRows;

    public TraceAnalyzer(FindingProperties props, List<Detector> detectors, FindingAggregator aggregator,
                         io.micrometer.core.instrument.MeterRegistry registry,
                         StringRedisTemplate redis,
                         com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
        this.props = props;
        this.detectors = detectors;
        this.aggregator = aggregator;
        this.dropped = registry.counter("orion.findings.spans.dropped");
        this.evictedIncomplete = registry.counter("orion.findings.traces.evicted_incomplete");
        this.buffers = Caffeine.newBuilder()
                .maximumSize(props.maxBufferedTraces())
                .expireAfterAccess(Duration.ofSeconds(props.quietPeriodSeconds()))
                .executor(analysisPool)
                .removalListener((String id, TraceBuffer buf, RemovalCause cause) -> {
                    if (buf == null || cause == RemovalCause.REPLACED || cause == RemovalCause.EXPLICIT) return;
                    if (cause == RemovalCause.SIZE) {   // evicted while still receiving spans: detectors would see a partial trace
                        evictedIncomplete.increment();
                        bufferedSpans.addAndGet(-buf.snapshot().size());
                        return;
                    }
                    analyze(id, buf);
                })
                .build();
    }

    public void accept(ExportTraceServiceRequest req) {
        if (!props.enabled() || req.resourceSpans() == null) return;
        for (ResourceSpans rs : req.resourceSpans()) {
            if (rs.scopeSpans() == null) continue;
            // Telemetry Studio traffic feeds the graph and anomaly detection, but never creates findings
            if ("true".equals(attr(rs.resource(), "orion.synthetic", null))) continue;
            String service = attr(rs.resource(), "service.name", "unknown-service");
            String lang = attr(rs.resource(), "telemetry.sdk.language", null);
            for (ScopeSpans ss : rs.scopeSpans()) {
                if (ss.spans() == null) continue;
                for (Span sp : ss.spans()) {
                    if (sp.traceId() == null || sp.spanId() == null) continue;
                    if (bufferedSpans.get() >= props.maxBufferedSpans()) {   // backpressure: drop instead of OOM, but make it visible
                        dropped.increment();
                        continue;
                    }
                    if (buffers.get(sp.traceId(), k -> new TraceBuffer())
                            .add(SpanView.from(sp, service, lang), props.maxSpansPerTrace())) {
                        bufferedSpans.incrementAndGet();
                    }
                }
            }
        }
    }

    /** Expiry is lazy in Caffeine; this makes quiet traces get analysed promptly. */
    @Scheduled(fixedDelay = 2000)
    public void sweep() {
        buffers.cleanUp();
    }

    private void analyze(String traceId, TraceBuffer buf) {
        List<SpanView> spans = buf.snapshot();
        bufferedSpans.addAndGet(-spans.size());
        try {
            TraceView trace = new TraceView(traceId, spans);
            learnPeers(trace);
            boolean flagged = false;
            for (Detector d : detectors) {
                try {
                    List<Detection> found = d.detect(trace);
                    flagged |= !found.isEmpty();
                    aggregator.record(found);
                    countOrigins(found);
                } catch (Exception e) {
                    log.warn("Detector {} failed: {}", d.getClass().getSimpleName(), e.getMessage());
                }
            }
            if (flagged) keepTrace(trace);
        } catch (Exception e) {
            log.warn("Trace analysis failed for {}: {}", traceId, e.getMessage());
        }
    }

    /** Keeps the span tree of traces that produced a finding (30 min, max 120 traces/min) for the UI waterfall. */
    private void keepTrace(TraceView trace) {
        try {
            String budget = "orion:trace-budget:" + System.currentTimeMillis() / 60_000;
            Long n = redis.opsForValue().increment(budget);
            if (n != null && n == 1L) redis.expire(budget, Duration.ofMinutes(2));
            if (n == null || n > traceKeepPerMinute || trace.spans().isEmpty()) return;
            long t0 = trace.spans().get(0).startNs();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (SpanView s : trace.spans()) {
                if (rows.size() >= traceMaxRows) break;
                rows.add(Normalizers.ev("id", s.spanId(), "parent", s.parentId(), "service", s.service(),
                        "name", Normalizers.shorten(s.name(), 120), "startMs", (s.startNs() - t0) / 1_000_000.0,
                        "durMs", s.durationMs(), "error", s.failed(),
                        "detail", Normalizers.shorten(Objects.toString(SignatureAccess.of(s), Objects.toString(s.str("orion.ui.target"), "")), 200)));
            }
            redis.opsForValue().set("orion:trace:" + trace.traceId(), mapper.writeValueAsString(rows), Duration.ofMinutes(traceKeepMinutes));
        } catch (Exception e) {
            log.debug("Trace not kept: {}", e.getMessage());
        }
    }

    /** The service where an error starts. An uninstrumented peer (database, third-party API) owns the origin of a failing client call. */
    private void countOrigins(List<Detection> found) {
        if (originCounter == null) return;
        for (Detection x : found) {
            if (x.type() != FindingType.ERROR_ORIGIN) continue;
            Object peer = x.evidence() == null ? null : x.evidence().get("peer");
            String name = peer != null && !String.valueOf(peer).isBlank() ? String.valueOf(peer) : x.service();
            originCounter.record(peerAliases != null ? peerAliases.resolve(name) : name);   // same naming as the topology edges
        }
    }

    private void learnPeers(TraceView trace) {
        if (peerAliases == null) return;
        for (SpanView s : trace.spans()) {
            if (!s.isClient() || s.peer() == null) continue;
            for (SpanView child : trace.children(s)) {
                if (child.isServer() && !child.service().equals(s.service())) peerAliases.learn(s.peer(), child.service());
            }
        }
    }

    private static String attr(Resource r, String key, String fallback) {
        if (r != null && r.attributes() != null) {
            for (KeyValue kv : r.attributes()) {
                if (key.equals(kv.key()) && kv.value() != null && kv.value().stringValue() != null) return kv.value().stringValue();
            }
        }
        return fallback;
    }

    static final class TraceBuffer {
        private final List<SpanView> spans = new ArrayList<>();
        private final Set<String> seen = new HashSet<>();
        private boolean closed;

        synchronized boolean add(SpanView v, int max) {
            if (closed || spans.size() >= max || !seen.add(v.spanId())) return false;
            spans.add(v);
            return true;
        }

        synchronized List<SpanView> snapshot() {
            closed = true;
            return new ArrayList<>(spans);
        }
    }
}
