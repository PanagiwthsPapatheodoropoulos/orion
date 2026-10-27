package com.orion.ingestion.kafka;

import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.metrics.BatchAggregate;
import com.orion.ingestion.metrics.MetricsStore;
import com.orion.ingestion.otlp.OtlpJsonParser;
import com.orion.ingestion.otlp.model.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TraceConsumerAggregationTest {

    private final AnomalyProperties props = new AnomalyProperties(300, 20, 10000, 5, 900, List.of(5L, 50L, 500L));
    private final TraceConsumer consumer =
            new TraceConsumer(new OtlpJsonParser(new com.fasterxml.jackson.databind.ObjectMapper()), mock(MetricsStore.class), props, new SimpleMeterRegistry());

    private Span span(int kind, int statusCode, List<KeyValue> attrs) {
        return new Span("t", "s", null, "op", kind, 0, 40_000_000L, attrs, new Status(statusCode, ""));
    }

    private ExportTraceServiceRequest request(Span... spans) {
        var resource = new Resource(List.of(
                new KeyValue("service.name", new AnyValue("checkout", null, null, null))));
        return new ExportTraceServiceRequest(List.of(
                new ResourceSpans(resource, List.of(new ScopeSpans(null, List.of(spans))))));
    }

    @Test
    void serverSpansCountAsCallsAndClientSpansBecomeEdges() {
        var peer = List.of(new KeyValue("peer.service", new AnyValue("payment", null, null, null)));
        BatchAggregate agg = new BatchAggregate(System.currentTimeMillis(), props.latencyBucketsMs());

        long n = consumer.aggregate(request(span(2, 2, List.of()), span(3, 1, peer), span(1, 1, List.of())), agg);

        assertThat(n).isEqualTo(3);                                        // all 3 spans counted as ingested
        assertThat(agg.svc()).containsEntry("checkout|c", 1L)              // only SERVER spans count as service calls
                .containsEntry("checkout|e", 1L);
        assertThat(agg.edge()).containsEntry("checkout->payment|c", 1L);   // CLIENT span emitted edge
        assertThat(agg.edges()).containsExactly("checkout->payment");      // INTERNAL span ignored
    }
}
