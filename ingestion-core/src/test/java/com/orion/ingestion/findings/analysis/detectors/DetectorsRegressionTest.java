package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.LiveFindingProperties;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.analysis.SpanView;
import com.orion.ingestion.findings.analysis.SpanView.EventView;
import com.orion.ingestion.findings.analysis.TraceView;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DetectorsRegressionTest {

    private static final long MS = 1_000_000L;

    private static LiveFindingProperties props() {
        FindingProperties base = new FindingProperties(
                true, 12, 3000, 20000, 30, 15, 5, 500, 1000, 0.6,
                3, 300, 3, 30, 300000, 150, 20, 50, 500, 1000);
        return new LiveFindingProperties(base, new RuntimeSettings(null, null));
    }

    private static SpanView server(String id, long endMs, boolean err) {
        return new SpanView("trace-1", id, null, "orders-api", "java", "GET /checkout", 2,
                0, endMs * MS, err, null, Map.of("http.request.method", "GET", "http.route", "/checkout"), List.of());
    }

    @Test
    void slowEndpointFlagsBalancedDistributedBottlenecks() {
        var root = server("r", 2000, false);
        var db = new SpanView("trace-1", "db", "r", "orders-api", "java", "SELECT", 3,
                10 * MS, 910 * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM orders WHERE id = 1"), List.of());
        var api = new SpanView("trace-1", "api", "r", "orders-api", "java", "POST /charge", 3,
                920 * MS, 1820 * MS, false, "stripe",
                Map.of("http.request.method", "POST", "url.full", "https://api.stripe.com/charge"), List.of());

        List<Detection> detections = new SlowEndpointDetector(props()).detect(new TraceView("trace-1", List.of(root, db, api)));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).evidence().get("bottleneckKind")).isEqualTo("distributed");
        assertThat(detections.get(0).impactMs()).isEqualTo(2000L);
    }

    @Test
    void slowQuerySkipsCacheHeuristicsAndNonLeafProxySpans() {
        var root = server("r", 2000, false);
        var cacheLeaf = new SpanView("trace-1", "c1", "r", "orders-api", "java", "GET session", 3,
                0, 700 * MS, false, "redis",
                Map.of("db.system", "redis", "db.statement", "GET user:123"), List.of());
        var parentWrapper = new SpanView("trace-1", "p", "r", "orders-api", "java", "proxy query", 2,
                0, 900 * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM orders WHERE id = 1"), List.of());
        var childLeaf = new SpanView("trace-1", "leaf", "p", "db-proxy", "java", "SELECT", 3,
                10 * MS, 890 * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM orders WHERE id = 1"), List.of());

        List<Detection> detections = new SlowQueryDetector(props()).detect(new TraceView("trace-1", List.of(root, cacheLeaf, parentWrapper, childLeaf)));
        assertThat(detections).hasSize(2);
        Detection cacheHit = detections.stream().filter(d -> Boolean.TRUE.equals(d.evidence().get("cache"))).findFirst().orElseThrow();
        assertThat(cacheHit.evidence().get("tables")).isEqualTo(List.of());
        assertThat(cacheHit.evidence().get("indexDdl")).isNull();
        assertThat(detections.stream().map(Detection::service)).containsExactlyInAnyOrder("orders-api", "db-proxy");
    }

    @Test
    void retryStormIgnoresConcurrentFanOutAndClassifiesFixedBackoff() {
        var root = server("r", 1500, true);
        var c1 = new SpanView("t", "1", "r", "api", "go", "GET", 3, 10 * MS, 200 * MS, true, "inventory",
                Map.of("http.request.method", "GET", "url.full", "http://inventory/items/1"), List.of());
        var c2 = new SpanView("t", "2", "r", "api", "go", "GET", 3, 15 * MS, 210 * MS, true, "inventory",
                Map.of("http.request.method", "GET", "url.full", "http://inventory/items/2"), List.of());
        var c3 = new SpanView("t", "3", "r", "api", "go", "GET", 3, 20 * MS, 220 * MS, true, "inventory",
                Map.of("http.request.method", "GET", "url.full", "http://inventory/items/3"), List.of());

        assertThat(new RetryStormDetector(props()).detect(new TraceView("t", List.of(root, c1, c2, c3)))).isEmpty();

        var r1 = new SpanView("t2", "1", "r", "api", "java", "POST", 3, 0, 50 * MS, true, "pay",
                Map.of("http.request.method", "POST", "url.full", "http://pay/charge"), List.of());
        var r2 = new SpanView("t2", "2", "r", "api", "java", "POST", 3, 1050 * MS, 1100 * MS, true, "pay",
                Map.of("http.request.method", "POST", "url.full", "http://pay/charge"), List.of());
        var r3 = new SpanView("t2", "3", "r", "api", "java", "POST", 3, 2100 * MS, 2150 * MS, true, "pay",
                Map.of("http.request.method", "POST", "url.full", "http://pay/charge"), List.of());

        List<Detection> seq = new RetryStormDetector(props()).detect(new TraceView("t2", List.of(root, r1, r2, r3)));
        assertThat(seq).hasSize(1);
        assertThat(seq.get(0).severity()).isEqualTo(FindingSeverity.MEDIUM);
        assertThat(seq.get(0).summary()).contains("fixed delay");
    }

    @Test
    void poolTimeoutEmitsSingleConnectionErrorAndTimeoutReadsStatusMessage() {
        var root = server("r", 3500, true);
        var poolFail = new SpanView("t", "pool", "r", "orders-api", "java", "SELECT", 3, 0, 3000 * MS, true, "postgres",
                Map.of(), List.of(new EventView("exception", Map.of(
                        "exception.type", "SQLTransientConnectionException",
                        "exception.message", "HikariPool-1 - Connection is not available, request timed out after 3000ms"))));
        var grpcTimeout = new SpanView("t", "grpc", "r", "orders-api", "go", "Charge", 3, 0, 6000 * MS, true, "pay",
                Map.of(), List.of(), "context deadline exceeded calling payments");

        TraceView trace = new TraceView("t", List.of(root, poolFail, grpcTimeout));
        List<Detection> conns = new ConnectionErrorDetector().detect(trace);
        List<Detection> timeouts = new TimeoutDetector().detect(trace);

        assertThat(conns).hasSize(1);
        assertThat(conns.get(0).evidence().get("cause")).isEqualTo("POOL");
        assertThat(timeouts).hasSize(1);
        assertThat(timeouts.get(0).resource()).startsWith("pay ::");
        assertThat(timeouts.get(0).severity()).isEqualTo(FindingSeverity.HIGH);
    }

    @Test
    void silentFailureAllowsCacheFallbackToDatabaseButFlagsSwallowedWrites() {
        var root = server("r", 200, false);
        var cacheMiss = new SpanView("t", "c", "r", "catalog", "java", "GET", 3, 10 * MS, 20 * MS, true, "redis",
                Map.of("db.system", "redis", "db.statement", "GET catalog:items"), List.of());
        var dbFallback = new SpanView("t", "d", "r", "catalog", "java", "SELECT", 3, 25 * MS, 60 * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM items WHERE id = 1"), List.of());

        assertThat(new SilentFailureDetector().detect(new TraceView("t", List.of(root, cacheMiss, dbFallback)))).isEmpty();

        var writeFail = new SpanView("t2", "w", "r", "catalog", "java", "INSERT", 3, 10 * MS, 40 * MS, true, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "INSERT INTO audit (x) VALUES ('a')"), List.of());
        List<Detection> hits = new SilentFailureDetector().detect(new TraceView("t2", List.of(root, writeFail)));
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).type()).isEqualTo(FindingType.SILENT_FAILURE);
        assertThat(hits.get(0).severity()).isEqualTo(FindingSeverity.HIGH);
    }

    @Test
    void unboundedQueryHandlesCtesNestedWheresAndExtractFunctions() {
        assertThat(Normalizers.tables("SELECT EXTRACT(YEAR FROM created_at), id FROM orders"))
                .containsExactly("orders");

        var root = server("r", 800, false);
        var unboundedCte = new SpanView("t", "q1", "r", "reports", "java", "SELECT", 3, 0, 300 * MS, false, "postgres",
                Map.of("db.system", "postgresql",
                        "db.statement", "WITH active AS (SELECT id FROM accounts WHERE status = 'OPEN') SELECT * FROM active"),
                List.of());
        var boundedOuter = new SpanView("t", "q2", "r", "reports", "java", "SELECT", 3, 300 * MS, 600 * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM orders WHERE tenant_id = 5 LIMIT 50"),
                List.of());

        List<Detection> detections = new UnboundedQueryDetector(props()).detect(new TraceView("t", List.of(root, unboundedCte, boundedOuter)));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).evidence().get("tables")).asList().containsExactly("accounts", "active");
    }

    @Test
    void frontendDetectorFlagsBrowserStorageSecrets() {
        var span = new SpanView("t", "s1", null, "shop-web", "webjs", "storage audit: localStorage jwt", 1,
                0, MS, false, null,
                Map.of("orion.span.type", "storage_audit",
                        "orion.storage.kind", "localStorage",
                        "orion.storage.key", "auth.token",
                        "orion.storage.category", "jwt",
                        "orion.storage.length", 240,
                        "orion.storage.jwt_lifetime_s", 7200,
                        "orion.page.route", "/account"),
                List.of());

        List<Detection> detections = new FrontendDetector(props()).detect(new TraceView("t", List.of(span)));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).type()).isEqualTo(FindingType.STORAGE_SECRET);
        assertThat(detections.get(0).severity()).isEqualTo(FindingSeverity.HIGH);
        assertThat(detections.get(0).summary()).contains("2 h");
    }
}
