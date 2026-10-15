package com.orion.ingestion.integration;

import com.orion.ingestion.alerting.service.SnsAlertPublisher;
import com.orion.ingestion.anomaly.SlidingWindowAnomalyDetector;
import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.threshold.service.ThresholdConfigService;
import com.orion.ingestion.metrics.BatchAggregate;
import com.orion.ingestion.metrics.MetricsStore;
import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Testcontainers
class SlidingWindowAnomalyDetectorIntegrationTest {

    @Container
    private static final RedisContainer REDIS = new RedisContainer(DockerImageName.parse("redis:7-alpine"));

    @Test
    void shouldTriggerAnomalyWhenThresholdExceeded() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getFirstMappedPort());
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);

        AnomalyProperties props = new AnomalyProperties(60, 20, 10000, 5, 900, List.of(5L, 10L, 50L, 100L, 1500L));
        SnsAlertPublisher mockPublisher = mock(SnsAlertPublisher.class);
        ThresholdConfigService mockConfig = mock(ThresholdConfigService.class);
        when(mockConfig.getThresholds("orders-api")).thenReturn(new ServiceThresholds(0.10, 1000.0, 60));

        MetricsStore store = new MetricsStore(redis, props);
        BatchAggregate agg = new BatchAggregate(System.currentTimeMillis(), props.latencyBucketsMs());
        for (int i = 0; i < 25; i++) agg.addInbound("orders-api", 50, i < 10);   // 40% errors
        store.flush(agg);

        new SlidingWindowAnomalyDetector(redis, mockPublisher, mockConfig, props).evaluateMetrics();
        verify(mockPublisher, times(1)).publishAnomaly(any());
    }
}
