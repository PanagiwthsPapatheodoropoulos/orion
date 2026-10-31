package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.LiveFindingProperties;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.analysis.SpanView;
import com.orion.ingestion.findings.analysis.TraceView;
import com.orion.ingestion.findings.enums.FindingType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NPlusOneDetectorTest {

    private static final long MS = 1_000_000L;

    private static NPlusOneDetector detector() {
        FindingProperties base = new FindingProperties(
                true, 12, 3000, 20000, 30, 15, 5, 500, 1000, 0.6,
                3, 300, 3, 30, 300000, 150, 20, 50, 500, 1000);
        return new NPlusOneDetector(new LiveFindingProperties(base, new RuntimeSettings(null, null)));
    }

    private static SpanView serverSpan(long endMs) {
        return new SpanView("trace-1", "root", null, "wealthos-api", "python",
                "GET /api/assets/daily-briefing", 2, 0, endMs * MS, false, null,
                Map.of("http.request.method", "GET", "http.route", "/api/assets/daily-briefing"), List.of());
    }

    private static SpanView httpChild(int i, long startMs, long endMs) {
        return new SpanView("trace-1", "http-" + i, "root", "wealthos-api", "python",
                "HTTP GET", 3, startMs * MS, endMs * MS, false, "finnhub.io",
                Map.of("http.request.method", "GET", "url.full", "https://finnhub.io/api/v1/stock/recommendation?symbol=S" + i),
                List.of());
    }

    private static SpanView dbChild(int i, long startMs, long endMs) {
        return new SpanView("trace-1", "db-" + i, "root", "wealthos-api", "python",
                "SELECT", 3, startMs * MS, endMs * MS, false, "postgres",
                Map.of("db.system", "postgresql", "db.statement", "SELECT * FROM assets WHERE symbol = 'SYM" + i + "'"),
                List.of());
    }

    @Test
    void ignoresSmallParallelHttpFanOut() {
        List<SpanView> spans = new ArrayList<>();
        spans.add(serverSpan(180));
        for (int i = 0; i < 6; i++) {
            spans.add(httpChild(i, 5 + i, 140 + i * 3L));
        }

        List<Detection> detections = detector().detect(new TraceView("trace-1", spans));
        assertThat(detections).isEmpty();
    }

    @Test
    void flagsSequentialHttpCalls() {
        List<SpanView> spans = new ArrayList<>();
        spans.add(serverSpan(600));
        for (int i = 0; i < 6; i++) {
            spans.add(httpChild(i, i * 80L, (i + 1) * 80L));
        }

        List<Detection> detections = detector().detect(new TraceView("trace-1", spans));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).type()).isEqualTo(FindingType.N_PLUS_ONE);
        assertThat(detections.get(0).evidence().get("executionMode")).isEqualTo("sequential");
        assertThat(detections.get(0).impactMs()).isEqualTo(480L);
    }

    @Test
    void flagsLargeParallelHttpFanOutWithWallClockImpact() {
        List<SpanView> spans = new ArrayList<>();
        spans.add(serverSpan(200));
        for (int i = 0; i < 20; i++) {
            spans.add(httpChild(i, 5, 165));
        }

        List<Detection> detections = detector().detect(new TraceView("trace-1", spans));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).evidence().get("executionMode")).isEqualTo("parallel");
        assertThat(detections.get(0).impactMs()).isEqualTo(160L);
    }

    @Test
    void alwaysFlagsDatabaseNPlusOneQueries() {
        List<SpanView> spans = new ArrayList<>();
        spans.add(serverSpan(100));
        for (int i = 0; i < 5; i++) {
            spans.add(dbChild(i, 5, 45));
        }

        List<Detection> detections = detector().detect(new TraceView("trace-1", spans));
        assertThat(detections).hasSize(1);
        assertThat(detections.get(0).evidence().get("kind")).isEqualTo("db");
    }
}
