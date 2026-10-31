package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;
import com.orion.ingestion.findings.LiveFindingProperties;

/** Critical-path analysis: finds where the time of a slow request is actually spent. */
@Component
@RequiredArgsConstructor
public class SlowEndpointDetector implements Detector {
    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            long dur = s.durationMs();
            if (!s.isServer() || dur < props.slowEndpointMs()) continue;
            List<SpanView> kids = t.children(s);
            long self = Math.max(0, dur - covered(kids, s.startNs(), s.endNs()));
            SpanView dom = kids.stream().max(Comparator.comparingLong(SpanView::durationMs)).orElse(null);
            String kind;
            String name;
            long ms;
            if (dom != null && dom.durationMs() >= props.dominantChildRatio() * dur) {
                // a downstream service span exists: that service owns the finding, not the caller
                if (dom.isClient() && t.children(dom).stream().anyMatch(SpanView::isServer)) continue;
                ms = dom.durationMs();
                if (dom.dbStatement() != null) { kind = dom.cacheCall() ? "cache" : "db"; name = Normalizers.sql(dom.dbStatement()); }
                else if (dom.isClient()) { kind = "peer"; name = dom.peer() != null ? dom.peer() : dom.name(); }
                else { kind = "internal"; name = dom.name(); }
            } else if (self >= props.dominantChildRatio() * dur) {
                kind = "self"; name = "in-process work"; ms = self;
            } else if (!kids.isEmpty()) {
                // time is spread over several balanced steps: no single culprit, but the endpoint is still slow
                kind = "distributed"; name = "several steps"; ms = Math.max(0, dur - self);
            } else {
                continue;
            }
            List<Map<String, Object>> breakdown = kids.stream()
                    .sorted(Comparator.comparingLong((SpanView k) -> k.durationMs()).reversed()).limit(5)
                    .map(k -> Normalizers.ev("name", Normalizers.shorten(Optional.ofNullable(SignatureAccess.of(k)).orElse(k.name()), 80),
                            "service", k.service(), "ms", k.durationMs()))
                    .toList();
            String route = s.routeName();
            FindingSeverity sev = dur >= 5 * props.slowEndpointMs() ? FindingSeverity.HIGH
                    : dur >= 2 * props.slowEndpointMs() ? FindingSeverity.MEDIUM : FindingSeverity.LOW;
            long pct = Math.round(ms * 100.0 / dur);
            out.add(new Detection(FindingType.SLOW_ENDPOINT, s.service(), route + " :: " + kind + ":" + name, sev,
                    "Slow endpoint " + route + ": " + pct + "% of " + dur + " ms is " + describe(kind, name),
                    route + " took " + dur + " ms; " + pct + "% (" + ms + " ms) is spent in " + describe(kind, name) + ".",
                    Normalizers.ev("route", route, "durationMs", dur, "selfMs", self, "bottleneckKind", kind,
                            "bottleneck", name, "bottleneckMs", ms, "breakdown", breakdown, "language", s.language(),
                            "dbSystem", dom == null ? null : dom.dbSystem(), "codeLocation", dom == null ? null : dom.codeLocation(),
                            "tables", dom != null && dom.dbStatement() != null ? Normalizers.tables(dom.dbStatement()) : List.of(),
                            "whereColumns", dom != null && dom.dbStatement() != null ? Normalizers.whereColumns(dom.dbStatement()) : List.of()),
                    t.traceId(), dur));
        }
        return out;
    }

    private static String describe(String kind, String name) {
        return switch (kind) {
            case "db" -> "the database query " + Normalizers.shorten(name, 80);
            case "cache" -> "the cache command " + Normalizers.shorten(name, 80);
            case "peer" -> "a call to " + name;
            case "internal" -> "internal step '" + name + "'";
            case "distributed" -> "several dependent steps with no single dominant one (see the breakdown)";
            default -> "in-process work (CPU, blocking or serialization)";
        };
    }

    private static long covered(List<SpanView> kids, long from, long to) {
        long total = 0;
        long curEnd = from;
        for (SpanView k : kids) {
            long s = Math.max(k.startNs(), curEnd);
            long e = Math.min(k.endNs(), to);
            if (e > s) { total += e - s; curEnd = e; }
        }
        return total / 1_000_000L;
    }
}
