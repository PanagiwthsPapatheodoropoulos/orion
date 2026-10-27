package com.orion.ingestion.alerting.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.anomaly.dto.AnomalyEvent;
import com.orion.ingestion.anomaly.dto.ErrorRateExceeded;
import com.orion.ingestion.anomaly.dto.LatencyP99Exceeded;
import com.orion.ingestion.anomaly.enums.AnomalyType;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
@Service
public class SnsAlertPublisher {

    private final SnsClient snsClient;
    private final ObjectMapper mapper;
    private final StringRedisTemplate redis;
    private final Cache<String, String> topicArnCache;
    private final Counter alertsPublished;
    private final Counter alertFailures;

    @Value("${orion.aws.incidents-topic-name:orion-incidents}")
    private String topicName;

    @Value("${orion.aws.incidents-topic-arn:}")
    private String topicArnOverride;

    public SnsAlertPublisher(SnsClient snsClient,
                             ObjectMapper mapper,
                             StringRedisTemplate redis,
                             MeterRegistry meterRegistry,
                             @Value("${orion.cache.topic-arn-ttl-seconds:3600}") int ttlSeconds) {
        this.snsClient = snsClient;
        this.mapper = mapper;
        this.redis = redis;
        this.topicArnCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
                .maximumSize(10)
                .build();
        this.alertsPublished = Counter.builder("orion_sns_alerts_published_total")
                .description("Total number of anomaly alerts successfully published to SNS")
                .register(meterRegistry);
        this.alertFailures = Counter.builder("orion_sns_alert_failures_total")
                .description("Total number of SNS anomaly alert publishing failures")
                .register(meterRegistry);
    }

    // the fallback belongs on @Retry (outer aspect); on the breaker it swallowed the first failure and the retries never ran
    @CircuitBreaker(name = "snsPublisher")
    @Retry(name = "snsPublisher", fallbackMethod = "snsFallback")
    public void publishAnomaly(AnomalyEvent event) {
        try {
            String topicArn = resolveTopicArn();
            Map<String, Object> payload = new HashMap<>();
            payload.put("serviceName", event.serviceName());
            payload.put("timestamp", event.timestamp().toString());
            payload.put("observedValue", event.observedValue());
            payload.put("thresholdValue", event.thresholdValue());

            if (event instanceof ErrorRateExceeded err) {
                payload.put("anomalyType", AnomalyType.ERROR_RATE.name());
                payload.put("totalRequests", err.totalRequests());
                payload.put("errorCount", err.errorCount());
            } else if (event instanceof LatencyP99Exceeded lat) {
                payload.put("anomalyType", AnomalyType.LATENCY_P99.name());
                payload.put("windowSeconds", lat.windowSeconds());
            }

            String message = mapper.writeValueAsString(payload);
            snsClient.publish(PublishRequest.builder()
                    .topicArn(topicArn)
                    .message(message)
                    .subject("ORION Alert: Anomaly in " + event.serviceName())
                    .build());

            alertsPublished.increment();
            log.info("Published anomaly alert to SNS topic for service {}", event.serviceName());
        } catch (Exception e) {
            alertFailures.increment();
            log.error("Failed to publish anomaly to SNS: {}", e.getMessage(), e);
            throw new RuntimeException("SNS publish failure", e);
        }
    }

    public void snsFallback(AnomalyEvent event, Throwable t) {
        alertFailures.increment();   // also counts alerts rejected by an OPEN breaker, so the delivery alert fires
        log.error("SNS Alert Publisher circuit breaker fallback for service {}: {}", event.serviceName(), t.getMessage());
        try {
            Map<String, Object> payload = Map.of(
                    "serviceName", event.serviceName(),
                    "timestamp", event.timestamp().toString(),
                    "observedValue", event.observedValue(),
                    "thresholdValue", event.thresholdValue(),
                    "anomalyType", (event instanceof ErrorRateExceeded ? AnomalyType.ERROR_RATE : AnomalyType.LATENCY_P99).name(),
                    "error", String.valueOf(t.getMessage())
            );
            redis.opsForList().rightPush("orion:dlq:anomalies", mapper.writeValueAsString(payload));
            redis.opsForList().trim("orion:dlq:anomalies", -1000, -1);   // keep the newest 1000 so an SNS outage cannot fill Redis
        } catch (Exception ex) {
            log.error("Failed to persist failed alert to Redis DLQ: {}", ex.getMessage());
        }
    }

    private String resolveTopicArn() {
        if (topicArnOverride != null && !topicArnOverride.isBlank()) {
            return topicArnOverride;
        }
        return topicArnCache.get(topicName, k -> snsClient.createTopic(b -> b.name(k)).topicArn());
    }

    @Scheduled(fixedDelayString = "${orion.alerting.dlq-drain-interval-ms:30000}")
    public void drainDlq() {
        String item;
        while ((item = redis.opsForList().leftPop("orion:dlq:anomalies")) != null) {
            try {
                String topicArn = resolveTopicArn();
                snsClient.publish(PublishRequest.builder()
                        .topicArn(topicArn)
                        .message(item)
                        .subject("ORION Alert (DLQ Replay)")
                        .build());
                alertsPublished.increment();
                log.info("Successfully replayed DLQ alert to SNS");
            } catch (Exception e) {
                log.error("Failed to replay DLQ alert, re-enqueueing: {}", e.getMessage());
                redis.opsForList().leftPush("orion:dlq:anomalies", item);
                break;
            }
        }
    }
}
