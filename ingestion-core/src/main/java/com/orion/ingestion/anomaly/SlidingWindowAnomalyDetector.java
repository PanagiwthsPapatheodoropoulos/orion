package com.orion.ingestion.anomaly;

import com.orion.ingestion.alerting.service.SnsAlertPublisher;
import com.orion.ingestion.anomaly.dto.ErrorRateExceeded;
import com.orion.ingestion.anomaly.dto.LatencyP99Exceeded;
import com.orion.ingestion.anomaly.enums.AnomalyType;
import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.threshold.service.ThresholdConfigService;
import com.orion.ingestion.metrics.MetricsKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;
import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.mute.MuteService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.serializer.RedisSerializer;

@Slf4j
@Service
public class SlidingWindowAnomalyDetector {

    private static final String EVAL_LOCK = "orion:lock:anomaly-eval";
    public static final String COOLDOWN_PREFIX = "cooldown:anomaly:";
    public static final String ACTIVE_PREFIX = "active:anomaly:";

    private final StringRedisTemplate redis;
    private final SnsAlertPublisher alertPublisher;
    private final ThresholdConfigService thresholdConfig;
    private final AnomalyProperties props;
    private final long[] bounds;

    @Autowired(required = false)
    private RuntimeSettings settings;

    public SlidingWindowAnomalyDetector(StringRedisTemplate redis, SnsAlertPublisher alertPublisher,
                                        ThresholdConfigService thresholdConfig, AnomalyProperties props) {
        this.redis = redis;
        this.alertPublisher = alertPublisher;
        this.thresholdConfig = thresholdConfig;
        this.props = props;
        this.bounds = props.latencyBucketsMs().stream().mapToLong(Long::longValue).toArray();
    }

    @Scheduled(fixedDelayString = "${orion.anomaly.evaluation-interval-ms:10000}")
    public void evaluateMetrics() {
        try {
            // Deliberately NOT released: the lock expires just before the next tick, so exactly one replica evaluates per interval.
            long lockMs = Math.max(1000, (long) (props.evaluationIntervalMs() * 0.8));
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(EVAL_LOCK, "1", Duration.ofMillis(lockMs)))) {
                return;
            }
            long currentMinute = System.currentTimeMillis() / 60_000;

            List<Map<String, MetricsBucketAggregator>> svcBuckets = loadPipelined(MetricsKeys::svcBucket, currentMinute, UnaryOperator.identity());
            Set<String> svcNames = names(svcBuckets);
            evaluateGroup(svcBuckets, svcNames, Set.of());

            List<Map<String, MetricsBucketAggregator>> edgeBuckets = loadPipelined(MetricsKeys::edgeBucket, currentMinute,
                    id -> id.substring(id.indexOf(MetricsKeys.EDGE_SEP) + MetricsKeys.EDGE_SEP.length()));
            evaluateGroup(edgeBuckets, names(edgeBuckets), svcNames);
        } catch (Exception e) {
            log.error("Anomaly evaluation failed: {}", e.getMessage());
        }
    }

    private void evaluateGroup(List<Map<String, MetricsBucketAggregator>> buckets, Set<String> candidates, Set<String> skip) {
        for (String name : candidates) {
            if (skip.contains(name)) continue;
            ServiceThresholds t = thresholdConfig.getThresholds(name);
            // bucket 0 is the minute still in progress; include the previous one so a "60 s" window never starts empty
            int n = Math.max(1, Math.min((int) Math.ceil(t.windowSeconds() / 60.0) + 1, props.maxWindowBuckets()));
            MetricsBucketAggregator total = new MetricsBucketAggregator(bounds.length + 1);
            for (int i = 0; i < Math.min(n, buckets.size()); i++) {
                MetricsBucketAggregator a = buckets.get(i).get(name);
                if (a != null) total.merge(a);
            }
            if (total.calls < minSamples()) continue;

            double errorRate = (double) total.errors / total.calls;
            long p99 = total.percentile(0.99, bounds);
            boolean errorBreach = errorRate > t.errorRateThreshold();
            boolean latencyBreach = p99 > t.p99LatencyThresholdMs();
            if (errorBreach || latencyBreach) {
                // "still breaching" marker, independent of the alert cooldown: the incident auto-resolver reads it
                redis.opsForValue().set(ACTIVE_PREFIX + name, "1",
                        Duration.ofMillis(Math.max(90_000L, props.evaluationIntervalMs() * 3)));
            }
            if (MuteService.isMuted(redis, name)) continue;   // maintenance window
            if (errorBreach && tryAcquireCooldown(name, AnomalyType.ERROR_RATE)) {
                log.warn("Anomaly (error-rate): {} rate={} threshold={}", name, errorRate, t.errorRateThreshold());
                alertPublisher.publishAnomaly(new ErrorRateExceeded(
                        name, Instant.now(), errorRate, t.errorRateThreshold(), total.calls, total.errors));
            }
            if (latencyBreach && tryAcquireCooldown(name, AnomalyType.LATENCY_P99)) {
                log.warn("Anomaly (P99): {} p99<={}ms threshold={}ms", name, p99, t.p99LatencyThresholdMs());
                alertPublisher.publishAnomaly(new LatencyP99Exceeded(
                        name, Instant.now(), p99, t.p99LatencyThresholdMs(), t.windowSeconds()));
            }
        }
    }

    private List<Map<String, MetricsBucketAggregator>> loadPipelined(LongFunction<String> keyFn, long currentMinute, UnaryOperator<String> nameMapper) {
        int window = props.maxWindowBuckets();
        RedisSerializer<String> ser = redis.getStringSerializer();

        List<Object> rawResults = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < window; i++) {
                byte[] key = ser.serialize(keyFn.apply(currentMinute - i));
                connection.hashCommands().hGetAll(key);
            }
            return null;
        });

        List<Map<String, MetricsBucketAggregator>> out = new ArrayList<>(window);
        for (Object res : rawResults) {
            Map<String, MetricsBucketAggregator> m = new HashMap<>();
            if (res instanceof Map<?, ?> rawMap) {
                rawMap.forEach((kObj, vObj) -> {
                    String field = (kObj instanceof byte[] b) ? ser.deserialize(b) : String.valueOf(kObj);
                    String value = (vObj instanceof byte[] b) ? ser.deserialize(b) : String.valueOf(vObj);
                    if (field == null || value == null) return;
                    int p = field.lastIndexOf('|');
                    if (p < 0) return;
                    long parsed;
                    try {
                        parsed = Long.parseLong(value);
                    } catch (NumberFormatException corrupt) {
                        log.debug("Skipping a corrupt metrics field {}", field);   // one bad value must not abort the whole sweep
                        return;
                    }
                    m.computeIfAbsent(nameMapper.apply(field.substring(0, p)), k -> new MetricsBucketAggregator(bounds.length + 1))
                            .add(field.substring(p + 1), parsed);
                });
            }
            out.add(m);
        }
        return out;
    }

    private Set<String> names(List<Map<String, MetricsBucketAggregator>> buckets) {
        Set<String> s = new HashSet<>();
        buckets.forEach(b -> s.addAll(b.keySet()));
        return s;
    }

    private boolean tryAcquireCooldown(String name, AnomalyType type) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                COOLDOWN_PREFIX + name + ":" + type.name(), "1", Duration.ofSeconds(cooldownSeconds())));
    }

    private long minSamples() {
        return settings != null ? settings.integer("anomaly.minSamples", (int) props.minSamples()) : props.minSamples();
    }

    private long cooldownSeconds() {
        return settings != null ? settings.integer("anomaly.cooldownSeconds", (int) props.cooldownSeconds()) : props.cooldownSeconds();
    }
}
