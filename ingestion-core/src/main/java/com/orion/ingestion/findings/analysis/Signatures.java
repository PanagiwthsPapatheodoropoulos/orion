package com.orion.ingestion.findings.analysis;

import java.util.Objects;

final class Signatures {
    private Signatures() {}

    /** Stable signature for a client call (db statement or http method+url template), or null if not recognised. */
    static String of(SpanView s) {
        String sql = s.dbStatement();
        if (sql != null) return "DB " + Objects.toString(s.dbSystem(), "sql") + ": " + Normalizers.sql(sql);
        String method = s.httpMethod();
        String url = s.httpUrl();
        if (method != null && url != null) {
            return "HTTP " + method + " " + Normalizers.url(url) + (s.peer() != null ? " @" + s.peer() : "");
        }
        return null;
    }
}
