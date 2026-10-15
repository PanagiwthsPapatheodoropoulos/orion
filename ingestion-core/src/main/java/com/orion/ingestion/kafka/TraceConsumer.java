package com.orion.ingestion.kafka;

import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.metrics.BatchAggregate;
import com.orion.ingestion.metrics.MetricsStore;
import com.orion.ingestion.otlp.OtlpJsonParser;
import com.orion.ingestion.otlp.SpanPeerResolver;
import com.orion.ingestion.otlp.model.ExportTraceServiceRequest;
import com.orion.ingestion.otlp.model.Resource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class TraceConsumer {

    // OTLP SpanKind
    private static final int KIND_UNSPECIFIED = 0, KIND_SERVER = 2, KIND_CLIENT = 3, KIND_PRODUCER = 4, KIND_CONSUMER = 5;

    private final OtlpJsonParser parser;
    private final MetricsStore store;
    private final AnomalyProperties anomalyProps;
    private final Counter spansCounter;
    private final Counter parseErrors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orion.ingestion.findings.analysis.TraceAnalyzer traceAnalyzer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.kafka.core.KafkaTemplate<Object, Object> dltTemplate;

    @org.springframework.beans.factory.annotation.Value("${orion.kafka.traces-topic:otel.traces}")
    private String tracesTopic;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orion.ingestion.metrics.PeerAliases peerAliases;

    public TraceConsumer(OtlpJsonParser parser, MetricsStore store,
                         AnomalyProperties anomalyProps, MeterRegistry registry) {
        this.parser = parser;
        this.store = store;
        this.anomalyProps = anomalyProps;
        this.spansCounter = registry.counter("orion.ingestion.spans.consumed");
        this.parseErrors = registry.counter("orion.ingestion.parse.errors");
    }

    @KafkaListener(
            topics = "${orion.kafka.traces-topic:otel.traces}",
            groupId = "${spring.kafka.consumer.group-id:orion-ingestion-core}",
            containerFactory = "kafkaListenerContainerFactory"
    )
    public void consumeBatch(List<String> records) {
        BatchAggregate agg = new BatchAggregate(System.currentTimeMillis(), anomalyProps.latencyBucketsMs());
        long spans = 0;
        for (String record : records) {
            try {
                ExportTraceServiceRequest req = parser.parse(record);
                spans += aggregate(req, agg);
                if (traceAnalyzer != null) {
                    try {
                        traceAnalyzer.accept(req);
                    } catch (Exception ex) {
                        log.debug("Trace analysis skipped: {}", ex.getMessage());
                    }
                }
            } catch (Exception e) {
                parseErrors.increment();
                log.warn("Corrupt trace message parked in DLT: {}", e.getMessage());
                parkInDlt(record);
            }
        }
        store.flush(agg);              // αν πετάξει, το DefaultErrorHandler κάνει retry το batch
        spansCounter.increment(spans);
    }

    private void parkInDlt(String record) {
        if (dltTemplate == null) return;
        try {
            dltTemplate.send(tracesTopic + ".DLT", record);
        } catch (Exception ex) {
            log.warn("Could not park corrupt message in DLT: {}", ex.getMessage());
        }
    }

    long aggregate(ExportTraceServiceRequest req, BatchAggregate agg) {
        if (req.resourceSpans() == null) return 0;
        long count = 0;
        for (var rs : req.resourceSpans()) {
            String service = serviceName(rs.resource());
            boolean synthetic = isSynthetic(rs.resource());
            if (rs.scopeSpans() == null) continue;
            for (var ss : rs.scopeSpans()) {
                if (ss.spans() == null) continue;
                for (var span : ss.spans()) {
                    count++;
                    long latencyMs = Math.max(0, TimeUnit.NANOSECONDS.toMillis(span.endTimeUnixNano() - span.startTimeUnixNano()));
                    boolean error = span.status() != null && span.status().code() == 2;
                    switch (span.kind()) {
                        case KIND_SERVER, KIND_CONSUMER -> {
                            agg.addInbound(service, latencyMs, error);
                            String r = (synthetic || span.kind() != KIND_SERVER) ? null : routeOf(span);
                            if (r != null) agg.addRoute(service, r);
                        }
                        case KIND_UNSPECIFIED -> {
                            // In OTLP spec, unspecified spans without a parent span ID are treated as root inbound calls
                            if (span.parentSpanId() == null || span.parentSpanId().isBlank()) {
                                agg.addInbound(service, latencyMs, error);
                            }
                        }
                        case KIND_CLIENT, KIND_PRODUCER -> {
                            String peer = SpanPeerResolver.resolve(span.attributes());
                            if (peer != null && peerAliases != null) peer = peerAliases.resolve(peer);
                            if (peer != null && !peer.equals(service)) agg.addOutbound(service, peer, latencyMs, error);
                        }
                        default -> { /* INTERNAL: αγνοείται */ }
                    }
                }
            }
        }
        return count;
    }

    private static boolean isSynthetic(Resource r) {
        if (r != null && r.attributes() != null) {
            for (var kv : r.attributes()) {
                if ("orion.synthetic".equals(kv.key()) && kv.value() != null && "true".equals(kv.value().stringValue())) return true;
            }
        }
        return false;
    }

    /** Only the templated route ("/orders/{id}"): raw URLs would be unbounded cardinality. */
    private static String routeOf(com.orion.ingestion.otlp.model.Span span) {
        if (span.attributes() == null) return null;
        for (var kv : span.attributes()) {
            if (kv.value() == null || kv.value().stringValue() == null) continue;
            if ("http.route".equals(kv.key()) || "url.template".equals(kv.key())) {
                String r = kv.value().stringValue();
                return r.startsWith("/") && r.length() <= 200 ? r : null;
            }
        }
        return null;
    }

    private String serviceName(Resource resource) {
        if (resource != null && resource.attributes() != null) {
            for (var kv : resource.attributes()) {
                if ("service.name".equals(kv.key()) && kv.value() != null && kv.value().stringValue() != null) {
                    return kv.value().stringValue();
                }
            }
        }
        return "unknown-service";
    }
}
