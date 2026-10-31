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
public class SlowQueryDetector implements Detector {
    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            String raw = s.dbStatement();
            if (raw == null || s.durationMs() < props.slowQueryMs()) continue;
            if (!(s.isClient() || t.children(s).isEmpty())) continue;   // only the call that really hit the database
            String norm = Normalizers.sql(raw);
            boolean cache = s.cacheCall();   // "GET key" is not SQL: no table / column / index heuristics
            List<String> tables = cache ? List.of() : Normalizers.tables(raw);
            List<String> cols = cache ? List.of() : Normalizers.whereColumns(raw);
            FindingSeverity sev = s.durationMs() >= 5 * props.slowQueryMs() ? FindingSeverity.HIGH : FindingSeverity.MEDIUM;
            out.add(new Detection(FindingType.SLOW_QUERY, s.service(), norm, sev,
                    (s.cacheCall() ? "Slow cache command (" : "Slow query (") + s.durationMs() + " ms): " + Normalizers.shorten(norm, 90),
                    (s.cacheCall() ? "Cache command took " : "Query took ") + s.durationMs() + " ms (threshold " + props.slowQueryMs() + " ms) on route " + t.route()
                            + ": " + Normalizers.shorten(norm, 200),
                    Normalizers.ev("statement", norm, "durationMs", s.durationMs(), "dbSystem", s.dbSystem(), "cache", s.cacheCall(),
                            "dbName", s.str("db.name", "db.namespace"), "tables", tables, "whereColumns", cols,
                            "indexDdl", Normalizers.indexDdl(s.dbSystem(), tables, cols), "route", t.route(),
                            "codeLocation", s.codeLocation(), "language", s.language()),
                    t.traceId(), s.durationMs()));
        }
        return out;
    }
}
