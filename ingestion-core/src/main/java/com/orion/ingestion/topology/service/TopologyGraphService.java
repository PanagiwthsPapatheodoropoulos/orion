package com.orion.ingestion.topology.service;

import com.orion.ingestion.anomaly.MetricsBucketAggregator;
import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.metrics.MetricsKeys;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;

import java.util.*;

@Slf4j
@Service
public class TopologyGraphService {

    private final StringRedisTemplate redis;
    private final AnomalyProperties props;

    public TopologyGraphService(StringRedisTemplate redis, AnomalyProperties props) {
        this.redis = redis;
        this.props = props;
    }

    private volatile Map<String, Object> cached = Map.of();
    private volatile long cachedAt;

    @CircuitBreaker(name = "redisTopology", fallbackMethod = "topologyFallback")
    public Map<String, Object> getLiveTopology() {
        long now = System.currentTimeMillis();
        if (now - cachedAt < 2_000 && !cached.isEmpty()) return cached;   // many tabs must not mean many Redis round trips
        double cutoff = now - props.edgeTtlSeconds() * 1000d;
        Set<String> nodes = redis.opsForZSet().rangeByScore(MetricsKeys.SERVICES_ZSET, cutoff, Double.POSITIVE_INFINITY);
        Set<String> edgeIds = redis.opsForZSet().rangeByScore(MetricsKeys.EDGES_ZSET, cutoff, Double.POSITIVE_INFINITY);

        long currentMinute = now / 60_000;
        int buckets = props.maxWindowBuckets();
        long[] bounds = props.latencyBucketsMs().stream().mapToLong(Long::longValue).toArray();

        RedisSerializer<String> ser = redis.getStringSerializer();
        // one round trip: edge buckets first, then service buckets
        List<Object> raw = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < buckets; i++) {
                connection.hashCommands().hGetAll(ser.serialize(MetricsKeys.edgeBucket(currentMinute - i)));
            }
            for (int i = 0; i < buckets; i++) {
                connection.hashCommands().hGetAll(ser.serialize(MetricsKeys.svcBucket(currentMinute - i)));
            }
            return null;
        });

        Map<String, long[]> edgeStats = new HashMap<>();
        Map<String, MetricsBucketAggregator> svcStats = new HashMap<>();
        for (int idx = 0; idx < raw.size(); idx++) {
            boolean isEdge = idx < buckets;
            if (!(raw.get(idx) instanceof Map<?, ?> map)) continue;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String field = e.getKey() instanceof byte[] b ? ser.deserialize(b) : String.valueOf(e.getKey());
                String val = e.getValue() instanceof byte[] b ? ser.deserialize(b) : String.valueOf(e.getValue());
                if (field == null || val == null) continue;
                int p = field.lastIndexOf('|');
                if (p <= 0 || p == field.length() - 1) continue;
                String name = field.substring(0, p);
                String suffix = field.substring(p + 1);
                try {
                    long count = Long.parseLong(val);
                    if (isEdge) {
                        long[] s = edgeStats.computeIfAbsent(name, k -> new long[3]);
                        char c = suffix.charAt(0);
                        if (c == 'c') s[0] += count;
                        else if (c == 'e') s[1] += count;
                        else if (c == 'l') s[2] += count;
                    } else {
                        svcStats.computeIfAbsent(name, k -> new MetricsBucketAggregator(bounds.length + 1)).add(suffix, count);
                    }
                } catch (NumberFormatException ignored) {
                    // malformed field: skip it
                }
            }
        }

        List<Map<String, Object>> edges = new ArrayList<>();
        if (edgeIds != null) {
            for (String edgeId : edgeIds) {
                int arrow = edgeId.indexOf(MetricsKeys.EDGE_SEP);
                if (arrow < 0) continue;
                String src = edgeId.substring(0, arrow);
                String dst = edgeId.substring(arrow + MetricsKeys.EDGE_SEP.length());

                long[] s = edgeStats.getOrDefault(edgeId, new long[3]);
                long calls = s[0], errors = s[1], latencySum = s[2];
                edges.add(Map.of(
                        "source", src,
                        "target", dst,
                        "callCount", calls,
                        "errorCount", errors,
                        "errorRate", calls > 0 ? (double) errors / calls : 0.0,
                        "avgLatencyMs", calls > 0 ? (double) latencySum / calls : 0.0
                ));
            }
        }

        Map<String, Object> serviceStats = new HashMap<>();
        svcStats.forEach((name, a) -> {
            if (a.calls <= 0) return;
            Map<String, Object> m = new HashMap<>();
            m.put("calls", a.calls);
            m.put("errors", a.errors);
            m.put("errorRate", (double) a.errors / a.calls);
            m.put("p99Ms", a.percentile(0.99, bounds));
            serviceStats.put(name, m);
        });

        Map<String, Object> result = Map.of(
                "nodes", nodes != null ? new ArrayList<>(nodes) : List.of(),
                "edges", edges,
                "serviceStats", serviceStats
        );
        cached = result;
        cachedAt = now;
        return result;
    }

    /** HTTP routes seen on real server spans in the last 24 h, grouped by service. */
    public Map<String, List<String>> getKnownRoutes() {
        Map<String, List<String>> out = new TreeMap<>();
        try {
            double cutoff = System.currentTimeMillis() - 24 * 3_600_000d;
            Set<String> raw = redis.opsForZSet()
                    .reverseRangeByScore(MetricsKeys.ROUTES_ZSET, cutoff, Double.POSITIVE_INFINITY, 0, 1000);
            if (raw != null) {
                for (String entry : raw) {
                    int i = entry.indexOf(MetricsKeys.ROUTE_SEP);
                    if (i <= 0) continue;
                    out.computeIfAbsent(entry.substring(0, i), k -> new ArrayList<>()).add(entry.substring(i + 1));
                }
            }
            out.values().forEach(l -> l.sort(String::compareTo));
        } catch (Exception e) {
            log.warn("Route discovery unavailable: {}", e.getMessage());
        }
        return out;
    }

    public Map<String, Object> topologyFallback(Throwable t) {
        log.warn("Topology Redis circuit breaker triggered: {}", t.getMessage());
        return Map.of("nodes", List.of(), "edges", List.of(), "serviceStats", Map.of(), "status", "DEGRADED");
    }
}
