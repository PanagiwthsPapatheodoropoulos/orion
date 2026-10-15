package com.orion.ingestion.metrics;

import com.orion.ingestion.config.AnomalyProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.stream.Collectors;

@Slf4j
@Component
public class MetricsStore {

    private final StringRedisTemplate redis;
    private final AnomalyProperties props;

    public MetricsStore(StringRedisTemplate redis, AnomalyProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /** Το RCA worker διαβάζει τα ίδια bucket bounds ώστε να υπολογίζει σωστά p99. */
    @PostConstruct
    void publishLatencyBounds() {
        try {
            redis.opsForValue().set(MetricsKeys.LATENCY_BOUNDS_KEY,
                    props.latencyBucketsMs().stream().map(String::valueOf).collect(Collectors.joining(",")));
        } catch (Exception e) {
            log.warn("Could not publish latency bounds to Redis yet: {}", e.getMessage());
        }
    }

    /** Ένα pipeline ανά batch (αντί για 5-6 round-trips ανά span). */
    public void flush(BatchAggregate agg) {
        if (agg.isEmpty()) return;
        long minute = agg.nowMs() / 60_000;
        long ttl = props.maxWindowBuckets() * 60L + 120;
        RedisSerializer<String> ser = redis.getStringSerializer();
        byte[] svcKey = ser.serialize(MetricsKeys.svcBucket(minute));
        byte[] edgeKey = ser.serialize(MetricsKeys.edgeBucket(minute));
        byte[] servicesKey = ser.serialize(MetricsKeys.SERVICES_ZSET);
        byte[] edgesKey = ser.serialize(MetricsKeys.EDGES_ZSET);
        byte[] lastKey = ser.serialize(MetricsKeys.LAST_SPAN_KEY);
        byte[] routesKey = ser.serialize(MetricsKeys.ROUTES_ZSET);

        redis.executePipelined((RedisCallback<Object>) c -> {
            agg.svc().forEach((f, v) -> c.hashCommands().hIncrBy(svcKey, ser.serialize(f), v));
            if (!agg.svc().isEmpty()) c.keyCommands().expire(svcKey, ttl);
            agg.edge().forEach((f, v) -> c.hashCommands().hIncrBy(edgeKey, ser.serialize(f), v));
            if (!agg.edge().isEmpty()) c.keyCommands().expire(edgeKey, ttl);
            agg.services().forEach(n -> c.zSetCommands().zAdd(servicesKey, agg.nowMs(), ser.serialize(n)));
            agg.edges().forEach(e -> c.zSetCommands().zAdd(edgesKey, agg.nowMs(), ser.serialize(e)));
            agg.routes().forEach(r -> c.zSetCommands().zAdd(routesKey, agg.nowMs(), ser.serialize(r)));
            c.stringCommands().set(lastKey, ser.serialize(String.valueOf(agg.nowMs())));
            return null;
        });
    }

    @Scheduled(fixedDelay = 60_000)
    public void prune() {
        try {
            double cutoff = System.currentTimeMillis() - props.edgeTtlSeconds() * 1000d;
            redis.opsForZSet().removeRangeByScore(MetricsKeys.SERVICES_ZSET, 0, cutoff);
            redis.opsForZSet().removeRangeByScore(MetricsKeys.EDGES_ZSET, 0, cutoff);
            redis.opsForZSet().removeRangeByScore(MetricsKeys.ROUTES_ZSET, 0, System.currentTimeMillis() - 24 * 3_600_000d);
            redis.opsForZSet().removeRange(MetricsKeys.ROUTES_ZSET, 0, -2001);   // hard cap: the 2000 newest routes
            // Bug 10 fix: επανεγγραφή latency bounds σε περίπτωση Redis restart
            publishLatencyBounds();
        } catch (Exception e) {
            log.warn("Topology prune failed: {}", e.getMessage());
        }
    }
}
