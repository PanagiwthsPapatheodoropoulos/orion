package com.orion.ingestion.metrics;

import com.orion.ingestion.config.AnomalyProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Counts "the error started in THIS service" (ERROR_ORIGIN detections) per minute, for the RCA worker. Batched: one Redis write per 2 s. */
@Slf4j
@Component
public class OriginCounter {
    private static final int MAX_NAMES = 2000;   // a misbehaving app cannot flood Redis with names

    private final StringRedisTemplate redis;
    private final AnomalyProperties props;
    private final ConcurrentHashMap<String, LongAdder> pending = new ConcurrentHashMap<>();

    public OriginCounter(StringRedisTemplate redis, AnomalyProperties props) {
        this.redis = redis;
        this.props = props;
    }

    public void record(String service) {
        if (service == null || service.isBlank()) return;
        if (pending.size() >= MAX_NAMES && !pending.containsKey(service)) return;
        pending.computeIfAbsent(service, k -> new LongAdder()).increment();
    }

    @Scheduled(fixedDelay = 2_000)
    public void flush() {
        if (pending.isEmpty()) return;
        Map<String, Long> batch = new HashMap<>();
        for (String k : new ArrayList<>(pending.keySet())) {
            LongAdder a = pending.remove(k);
            if (a != null && a.sum() > 0) batch.put(k, a.sum());
        }
        if (batch.isEmpty()) return;
        try {
            String key = MetricsKeys.originBucket(System.currentTimeMillis() / 60_000);
            long ttl = props.maxWindowBuckets() * 60L + 120;
            redis.executePipelined((RedisCallback<Object>) c -> {
                RedisSerializer<String> ser = redis.getStringSerializer();
                byte[] k = ser.serialize(key);
                batch.forEach((f, v) -> c.hashCommands().hIncrBy(k, ser.serialize(f), v));
                c.keyCommands().expire(k, ttl);
                return null;
            });
        } catch (Exception e) {
            log.debug("Origin counters not stored, keeping them for the next flush: {}", e.getMessage());
            batch.forEach((k, v) -> pending.computeIfAbsent(k, x -> new LongAdder()).add(v));
        }
    }
}
