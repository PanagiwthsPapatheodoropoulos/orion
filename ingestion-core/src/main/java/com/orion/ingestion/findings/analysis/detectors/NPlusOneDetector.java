package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@RequiredArgsConstructor
public class NPlusOneDetector implements Detector {
    private final com.orion.ingestion.findings.LiveFindingProperties props;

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
            SpanView first = g.get(0);
            String sig = SignatureAccess.of(first);
            boolean db = first.dbStatement() != null;
            long total = g.stream().mapToLong(SpanView::durationMs).sum();
            SpanView parent = t.parent(first);
            String route = t.route();
            out.add(new Detection(FindingType.N_PLUS_ONE, first.service(), route + " :: " + sig,
                    g.size() >= 50 ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "N+1 " + (db ? "query" : "call") + " pattern on " + route + " (" + g.size() + " repeats)",
                    g.size() + " identical " + (db ? "database queries" : "HTTP calls") + " in one request (" + total
                            + " ms in total): " + Normalizers.shorten(sig, 140),
                    Normalizers.ev("kind", db ? "db" : "http", "signature", sig, "repeats", g.size(), "totalMs", total,
                            "route", route, "callerSpan", parent == null ? null : parent.name(),
                            "dbSystem", first.dbSystem(), "codeLocation", first.codeLocation(), "language", first.language()),
                    t.traceId(), total));
        }
        return out;
    }
}
