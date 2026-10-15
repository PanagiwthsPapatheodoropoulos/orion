package com.orion.ingestion.integration;

import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.metrics.BatchAggregate;
import com.orion.ingestion.metrics.MetricsStore;
import com.orion.ingestion.topology.service.TopologyGraphService;
import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Testcontainers
class TopologyGraphServiceIntegrationTest {

    @Container
    private static final RedisContainer REDIS = new RedisContainer(DockerImageName.parse("redis:7-alpine"));

    @DynamicPropertySource
    static void configureRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
    }

    @Test
    void shouldPersistAndReadTopologyEdges() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getFirstMappedPort());
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);

        AnomalyProperties props = new AnomalyProperties(300, 20, 10000, 5, 900, List.of(5L, 10L, 50L, 100L, 1500L));
        MetricsStore store = new MetricsStore(redis, props);
        BatchAggregate agg = new BatchAggregate(System.currentTimeMillis(), props.latencyBucketsMs());
        agg.addOutbound("api-gateway", "db-service", 120, false);
        store.flush(agg);

        var topology = new TopologyGraphService(redis, props).getLiveTopology();
        assertThat(topology.get("nodes")).asList().contains("api-gateway", "db-service");
        assertThat((List<?>) topology.get("edges")).hasSize(1);
    }
}
