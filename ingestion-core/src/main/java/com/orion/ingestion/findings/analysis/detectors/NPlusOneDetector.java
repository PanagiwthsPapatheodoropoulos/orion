package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;
import com.orion.ingestion.findings.LiveFindingProperties;

@Component
@RequiredArgsConstructor
public class NPlusOneDetector implements Detector {
    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        Map<String, List<SpanView>> groups = new HashMap<>();
        for (SpanView s : t.spans()) {
            if (!s.isClient() || s.parentId() == null) continue;
            String sig = SignatureAccess.of(s);
            if (sig != null) groups.computeIfAbsent(s.parentId() + "\u0000" + sig, k -> new ArrayList<>()).add(s);
        }
        List<Detection> out = new ArrayList<>();
        for (List<SpanView> g : groups.values()) {
            if (g.size() < props.nPlusOneMinRepeats()) continue;
            List<SpanView> ordered = new ArrayList<>(g);
            ordered.sort(Comparator.comparingLong(SpanView::startNs).thenComparingLong(SpanView::endNs));
            SpanView first = ordered.get(0);
            String sig = SignatureAccess.of(first);
            boolean db = first.dbStatement() != null;
            boolean hasTiming = ordered.stream().anyMatch(s -> s.endNs() > 0 || s.startNs() > 0);
            int seqSteps = hasTiming ? sequentialSteps(ordered) : ordered.size();
            boolean parallel = hasTiming && seqSteps < props.nPlusOneMinRepeats();
            int minParallelHttp = Math.max(20, props.nPlusOneMinRepeats() * 4);
            // Concurrent HTTP fan-out (e.g. asyncio.gather / Promise.all over a small watchlist) is intentional parallelism,
            // not a sequential N+1 loop, unless fan-out grows large enough to stress upstream quotas or pools.
            if (!db && parallel && ordered.size() < minParallelHttp) continue;

            long sumMs = ordered.stream().mapToLong(SpanView::durationMs).sum();
            long wallMs = hasTiming ? wallClockMs(ordered) : sumMs;
            SpanView parent = t.parent(first);
            String route = t.route();
            String kindLabel = db ? "query" : parallel ? "fan-out" : "call";
            String summaryTime = parallel
                    ? wallMs + " ms wall-clock across " + sumMs + " ms cumulative call time"
                    : sumMs + " ms in total";
            out.add(new Detection(FindingType.N_PLUS_ONE, first.service(), route + " :: " + sig,
                    ordered.size() >= 50 ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "N+1 " + kindLabel + " pattern on " + route + " (" + ordered.size() + " repeats)",
                    ordered.size() + " identical " + (db ? "database queries" : "HTTP calls") + " in one request (" + summaryTime
                            + "): " + Normalizers.shorten(sig, 140),
                    Normalizers.ev("kind", db ? "db" : "http", "signature", sig, "repeats", ordered.size(),
                            "totalMs", sumMs, "wallMs", wallMs, "executionMode", parallel ? "parallel" : "sequential",
                            "sequentialSteps", seqSteps, "route", route,
                            "callerSpan", parent == null ? null : parent.name(),
                            "dbSystem", first.dbSystem(), "codeLocation", first.codeLocation(), "language", first.language(),
                            // taken from the RAW statement: the stored signature is cut at 400 chars and loses "FROM table"
                            "tables", db ? Normalizers.tables(first.dbStatement()) : List.of(),
                            "whereColumns", db ? Normalizers.whereColumns(first.dbStatement()) : List.of()),
                    t.traceId(), wallMs));
        }
        return out;
    }

    private static int sequentialSteps(List<SpanView> g) {
        List<SpanView> byEnd = new ArrayList<>(g);
        byEnd.sort(Comparator.comparingLong(SpanView::endNs).thenComparingLong(SpanView::startNs));
        int steps = 1;
        long end = byEnd.get(0).endNs();
        for (int i = 1; i < byEnd.size(); i++) {
            if (byEnd.get(i).startNs() >= end - 1_000_000L) {
                steps++;
                end = byEnd.get(i).endNs();
            }
        }
        return steps;
    }

    private static long wallClockMs(List<SpanView> ordered) {
        long curStart = ordered.get(0).startNs();
        long curEnd = Math.max(curStart, ordered.get(0).endNs());
        long totalNs = 0L;
        for (int i = 1; i < ordered.size(); i++) {
            SpanView s = ordered.get(i);
            long st = s.startNs();
            long en = Math.max(st, s.endNs());
            if (st <= curEnd) {
                if (en > curEnd) curEnd = en;
            } else {
                totalNs += Math.max(0L, curEnd - curStart);
                curStart = st;
                curEnd = en;
            }
        }
        totalNs += Math.max(0L, curEnd - curStart);
        return Math.max(0L, totalNs / 1_000_000L);
    }
}
