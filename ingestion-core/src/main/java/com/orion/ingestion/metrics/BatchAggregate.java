package com.orion.ingestion.metrics;

import java.util.*;

public final class BatchAggregate {
    private final long nowMs;
    private final long[] bounds;
    private final Map<String, Long> svc = new HashMap<>();
    private final Map<String, Long> edge = new HashMap<>();
    private final Set<String> services = new HashSet<>();
    private final Set<String> edges = new HashSet<>();
    private final Set<String> routes = new HashSet<>();

    public BatchAggregate(long nowMs, List<Long> latencyBucketsMs) {
        this.nowMs = nowMs;
        this.bounds = latencyBucketsMs.stream().mapToLong(Long::longValue).toArray();
    }

    public void addInbound(String service, long latencyMs, boolean error) {
        services.add(service);
        svc.merge(service + "|c", 1L, Long::sum);
        if (error) svc.merge(service + "|e", 1L, Long::sum);
        svc.merge(service + "|h" + bucket(latencyMs), 1L, Long::sum);
    }

    public void addOutbound(String src, String dst, long latencyMs, boolean error) {
        services.add(src);
        services.add(dst);
        String id = src + MetricsKeys.EDGE_SEP + dst;
        edges.add(id);
        edge.merge(id + "|c", 1L, Long::sum);
        if (error) edge.merge(id + "|e", 1L, Long::sum);
        edge.merge(id + "|l", latencyMs, Long::sum);
        edge.merge(id + "|h" + bucket(latencyMs), 1L, Long::sum);
    }

    private int bucket(long ms) {
        for (int i = 0; i < bounds.length; i++) if (ms <= bounds[i]) return i;
        return bounds.length;   // overflow bucket
    }

    public boolean isEmpty() { return svc.isEmpty() && edge.isEmpty(); }
    public long nowMs() { return nowMs; }
    public Map<String, Long> svc() { return svc; }
    public Map<String, Long> edge() { return edge; }
    public Set<String> services() { return services; }
    public Set<String> edges() { return edges; }
    public Set<String> routes() { return routes; }

    /** Bounded per batch: a misbehaving app cannot flood Redis with route names. */
    public void addRoute(String service, String route) {
        if (routes.size() < 200) routes.add(service + MetricsKeys.ROUTE_SEP + route);
    }
}
