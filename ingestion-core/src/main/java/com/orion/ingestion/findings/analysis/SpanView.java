package com.orion.ingestion.findings.analysis;

import com.orion.ingestion.otlp.SpanPeerResolver;
import com.orion.ingestion.otlp.model.KeyValue;
import com.orion.ingestion.otlp.model.Span;
import com.orion.ingestion.otlp.model.SpanEvent;

import java.util.*;

public record SpanView(String traceId, String spanId, String parentId, String service, String language,
                       String name, int kind, long startNs, long endNs, boolean error, String peer,
                       Map<String, Object> attrs, List<EventView> events, String statusMessage) {

    /** Keeps existing call sites and tests compiling. */
    public SpanView(String traceId, String spanId, String parentId, String service, String language,
                    String name, int kind, long startNs, long endNs, boolean error, String peer,
                    Map<String, Object> attrs, List<EventView> events) {
        this(traceId, spanId, parentId, service, language, name, kind, startNs, endNs, error, peer, attrs, events, null);
    }

    /** Type and message of EVERY exception event plus the span status message: what a detector should pattern-match. */
    public String errorText() {
        StringBuilder sb = new StringBuilder();
        for (EventView e : events) {
            if (!"exception".equals(e.name())) continue;
            sb.append(Objects.toString(e.attrs().get("exception.type"), "")).append(' ')
              .append(Objects.toString(e.attrs().get("exception.message"), "")).append('\n');
        }
        if (statusMessage != null) sb.append(statusMessage);
        return sb.length() > 4000 ? sb.substring(0, 4000) : sb.toString();
    }

    public record EventView(String name, Map<String, Object> attrs) {}

    public static SpanView from(Span s, String service, String language) {
        List<EventView> events = new ArrayList<>();
        if (s.events() != null) {
            for (SpanEvent e : s.events()) events.add(new EventView(e.name(), toMap(e.attributes())));
        }
        String parent = (s.parentSpanId() == null || s.parentSpanId().isBlank()) ? null : s.parentSpanId();
        return new SpanView(s.traceId(), s.spanId(), parent, service, language,
                s.name() == null ? "" : s.name(), s.kind(), s.startTimeUnixNano(), s.endTimeUnixNano(),
                s.status() != null && s.status().code() == 2, SpanPeerResolver.resolve(s.attributes()),
                toMap(s.attributes()), events, s.status() == null ? null : s.status().message());
    }

    private static Map<String, Object> toMap(List<KeyValue> kvs) {
        Map<String, Object> m = new HashMap<>();
        if (kvs != null) {
            for (KeyValue kv : kvs) {
                if (kv.key() != null && kv.value() != null && kv.value().getActualValue() != null) {
                    m.put(kv.key(), kv.value().getActualValue());
                }
            }
        }
        return m;
    }

    public long durationMs() { return Math.max(0, (endNs - startNs) / 1_000_000L); }
    /** Spans sent by a browser (orion-web.js or the OpenTelemetry Web SDK). */
    public boolean browser() { return "webjs".equals(language); }
    public String uiType() { return str("orion.span.type"); }
    public boolean isServer() { return kind == 2 || kind == 5; }
    public boolean isClient() { return kind == 3 || kind == 4; }

    public String str(String... keys) {
        for (String k : keys) {
            Object v = attrs.get(k);
            if (v != null) return String.valueOf(v);
        }
        return null;
    }

    public Integer httpStatus() {
        String v = str("http.status_code", "http.response.status_code");
        if (v == null) return null;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
    }

    /** Failed = marked ERROR by the SDK, or an HTTP 5xx. */
    public boolean failed() {
        Integer h = httpStatus();
        return error || (h != null && h >= 500);
    }

    public String dbStatement() { return str("db.statement", "db.query.text"); }
    public String codeLocation() {
        String frame = Normalizers.appFrame(str("code.stacktrace"));
        if (frame != null) return frame;
        String file = str("code.filepath", "code.file.path");
        String line = str("code.lineno", "code.line.number");
        if (file == null || line == null) return null;
        String fn = str("code.function", "code.function.name");
        return file + ":" + line + (fn != null ? " (" + fn + ")" : "");
    }
    public String dbSystem() { return str("db.system", "db.system.name"); }
    /** Redis and friends: a "db.statement" such as GET key is a cache command, not SQL. */
    public boolean cacheCall() {
        String s = dbSystem();
        return s != null && Set.of("redis", "memcached", "valkey", "keydb", "dragonfly").contains(s.toLowerCase(Locale.ROOT));
    }
    public String httpMethod() { return str("http.method", "http.request.method"); }
    public String httpUrl() { return str("url.full", "http.url", "http.target", "url.path"); }

    public String routeName() {
        String route = str("http.route", "url.template");
        if (route == null) return name;
        String m = httpMethod();
        return (m != null ? m + " " : "") + route;
    }
}
