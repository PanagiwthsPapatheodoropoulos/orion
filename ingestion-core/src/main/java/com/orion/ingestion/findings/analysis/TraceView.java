package com.orion.ingestion.findings.analysis;

import java.util.*;

public final class TraceView {
    private final String traceId;
    private final List<SpanView> spans;
    private final Map<String, SpanView> byId = new HashMap<>();
    private final Map<String, List<SpanView>> children = new HashMap<>();

    public TraceView(String traceId, List<SpanView> raw) {
        this.traceId = traceId;
        this.spans = new ArrayList<>(raw);
        spans.sort(Comparator.comparingLong(SpanView::startNs));
        for (SpanView s : spans) byId.put(s.spanId(), s);
        for (SpanView s : spans) {
            if (s.parentId() != null && byId.containsKey(s.parentId())) {
                children.computeIfAbsent(s.parentId(), k -> new ArrayList<>()).add(s);
            }
        }
    }

    public String traceId() { return traceId; }
    public List<SpanView> spans() { return spans; }
    public List<SpanView> children(SpanView s) { return children.getOrDefault(s.spanId(), List.of()); }
    public SpanView parent(SpanView s) { return s.parentId() == null ? null : byId.get(s.parentId()); }

    public SpanView rootServer() {
        return spans.stream()
                .filter(s -> s.parentId() == null || !byId.containsKey(s.parentId()))
                .max(Comparator.comparing((SpanView s) -> s.isServer() ? 1 : 0).thenComparingLong(SpanView::durationMs))
                .orElse(null);
    }

    public String route() {
        SpanView r = rootServer();
        return r == null ? "unknown" : r.routeName();
    }
}
