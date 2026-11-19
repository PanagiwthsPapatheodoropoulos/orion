package com.orion.ingestion.threshold.service;

import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.metrics.MetricsKeys;
import com.orion.ingestion.threshold.entity.ThresholdEntity;
import com.orion.ingestion.threshold.mapper.ThresholdMapper;
import com.orion.ingestion.threshold.repository.ThresholdRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.orion.ingestion.config.AnomalyProperties;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.serializer.RedisSerializer;
import java.util.Set;
import java.util.TreeMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class ThresholdConfigService {

    private final ThresholdRepository repository;
    private final ThresholdMapper thresholdMapper;
    private final StringRedisTemplate redis;
    private final AnomalyProperties anomalyProps;
    private volatile Map<String, ServiceThresholds> snapshot = Map.of();
    private volatile long lastMirrorMs;
    private static final ServiceThresholds FALLBACK = new ServiceThresholds(0.05, 1500.0, 60);

    @Scheduled(fixedDelayString = "${orion.thresholds.refresh-ms:5000}")
    public void refreshSnapshot() {
        try {
            Map<String, ServiceThresholds> map = new ConcurrentHashMap<>();
            for (ThresholdEntity entity : repository.findAll()) {
                map.put(entity.getServiceName(), thresholdMapper.toDto(entity));
            }
            boolean changed = !map.equals(this.snapshot);
            this.snapshot = map;
            long now = System.currentTimeMillis();
            if (changed || now - lastMirrorMs > 60_000) {   // still self-heals after a Redis restart
                mirrorToRedis(map);
                lastMirrorMs = now;
            }
        } catch (Exception e) {
            log.error("Threshold refresh failed, keeping previous snapshot: {}", e.getMessage());
        }
    }

    private void mirrorToRedis(Map<String, ServiceThresholds> map) {
        if (map.isEmpty()) return;
        try {
            RedisSerializer<String> ser = redis.getStringSerializer();
            byte[] key = ser.serialize(MetricsKeys.THRESHOLDS_HASH);
            redis.executePipelined((RedisCallback<Object>) c -> {
                map.forEach((k, v) -> {
                    byte[] f = ser.serialize(k);
                    byte[] val = ser.serialize(v.errorRateThreshold() + "," + v.p99LatencyThresholdMs() + "," + v.windowSeconds());
                    c.hashCommands().hSet(key, f, val);
                });
                return null;
            });
            // an override deleted on another replica must disappear here too, or the RCA worker keeps using it for ever
            Set<Object> existing = redis.opsForHash().keys(MetricsKeys.THRESHOLDS_HASH);
            Object[] stale = existing.stream().filter(k -> !map.containsKey(String.valueOf(k))).toArray();
            if (stale.length > 0) redis.opsForHash().delete(MetricsKeys.THRESHOLDS_HASH, stale);
        } catch (Exception e) {
            log.warn("Threshold mirror to Redis failed: {}", e.getMessage());
        }
    }

    public Map<String, ServiceThresholds> all() {
        return new TreeMap<>(snapshot);
    }

    public void removeThresholds(String serviceName) {
        if ("__default__".equals(serviceName)) throw new IllegalArgumentException("The default threshold cannot be deleted");
        repository.deleteById(serviceName);
        Map<String, ServiceThresholds> updated = new ConcurrentHashMap<>(this.snapshot);
        updated.remove(serviceName);
        this.snapshot = updated;
        try {
            redis.opsForHash().delete(MetricsKeys.THRESHOLDS_HASH, serviceName);
        } catch (Exception e) {
            log.warn("Threshold removal from Redis failed: {}", e.getMessage());
        }
    }

    public ServiceThresholds getThresholds(String serviceName) {
        return snapshot.getOrDefault(serviceName, snapshot.getOrDefault("__default__", FALLBACK));
    }

    public void updateThresholds(String serviceName, ServiceThresholds t) {
        if (t.errorRateThreshold() <= 0 || t.errorRateThreshold() > 1 || t.p99LatencyThresholdMs() <= 0 || t.windowSeconds() <= 0) {
            throw new IllegalArgumentException("Invalid thresholds: errorRate must be in (0, 1], p99 and window must be > 0");
        }
        long top = anomalyProps.latencyBucketsMs().stream().mapToLong(Long::longValue).max().orElse(Long.MAX_VALUE);
        if (t.p99LatencyThresholdMs() > top) {
            throw new IllegalArgumentException("p99 threshold " + t.p99LatencyThresholdMs() + " ms is above the largest latency bucket ("
                    + top + " ms), so it could never fire. Lower it or add a bigger bucket via ORION_LATENCY_BUCKETS_MS.");
        }
        int maxWindow = (anomalyProps.maxWindowBuckets() - 1) * 60;
        if (t.windowSeconds() > maxWindow) {
            throw new IllegalArgumentException("windowSeconds " + t.windowSeconds() + " is larger than the " + maxWindow
                    + " s kept in Redis (ORION_ANOMALY_MAX_WINDOW_BUCKETS - 1 minutes); it would be silently clamped.");
        }
        ThresholdEntity entity = thresholdMapper.toEntity(t, serviceName);
        entity.setUpdatedAt(Instant.now());
        repository.save(entity);

        Map<String, ServiceThresholds> updated = new ConcurrentHashMap<>(this.snapshot);
        updated.put(serviceName, t);
        this.snapshot = updated;

        try {
            String val = t.errorRateThreshold() + "," + t.p99LatencyThresholdMs() + "," + t.windowSeconds();
            redis.opsForHash().put(MetricsKeys.THRESHOLDS_HASH, serviceName, val);
        } catch (Exception e) {
            log.warn("Immediate threshold mirror to Redis failed: {}", e.getMessage());
        }
    }
}
