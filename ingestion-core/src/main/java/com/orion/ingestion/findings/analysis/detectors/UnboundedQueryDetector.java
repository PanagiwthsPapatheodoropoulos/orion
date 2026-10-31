package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;
import com.orion.ingestion.findings.LiveFindingProperties;

/** SELECT without WHERE/LIMIT that is already noticeably slow: it reads the whole table on every call. */
@Component
@lombok.RequiredArgsConstructor
public class UnboundedQueryDetector implements Detector {

    private final LiveFindingProperties props;
    private static final Pattern SELECT = Pattern.compile("(?is)^\\s*(?:with\\b.*?\\)\\s*)?select\\b.+?\\bfrom\\b");

    /** The statement with everything inside parentheses blanked: a WHERE / LIMIT inside a subquery or CTE must not bound the OUTER query. */
    static String topLevel(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        int depth = 0;
        for (char c : sql.toCharArray()) {
            if (c == '(') { if (depth++ == 0) sb.append('('); }
            else if (c == ')') { if (depth > 0 && --depth == 0) sb.append(')'); }
            else if (depth == 0) sb.append(c);
        }
        return sb.toString();
    }
    private static final Pattern BOUNDED = Pattern.compile(
            "(?is)\\b(?:where|limit|group\\s+by|exists|fetch\\s+first)\\b|\\b(?:count|sum|avg|min|max)\\s*\\(|\\btop\\s+\\d+");
    private static final Pattern SYSTEM = Pattern.compile("(?i)information_schema|pg_catalog|sqlite_master|\\bdual\\b");

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            String raw = s.dbStatement();
            if (raw == null || s.durationMs() < props.unboundedQueryMs()) continue;
            String norm = Normalizers.sql(raw);
            if (!SELECT.matcher(norm).find() || BOUNDED.matcher(topLevel(norm)).find() || SYSTEM.matcher(norm).find()) continue;
            List<String> tables = Normalizers.tables(raw);
            if (tables.isEmpty()) continue;
            long ms = s.durationMs();
            out.add(new Detection(FindingType.UNBOUNDED_QUERY, s.service(), norm,
                    ms >= 1000 ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "Unbounded query on " + tables.get(0) + " (" + ms + " ms)",
                    "A SELECT on '" + tables.get(0) + "' has no WHERE or LIMIT, so every call reads the whole table and gets slower as data grows: "
                            + Normalizers.shorten(norm, 160),
                    Normalizers.ev("statement", norm, "tables", tables, "durationMs", ms,
                            "rowsReturned", s.str("db.response.returned_rows"), "dbSystem", s.dbSystem(),
                            "route", t.route(), "codeLocation", s.codeLocation(), "language", s.language()),
                    t.traceId(), ms));
        }
        return out;
    }
}
