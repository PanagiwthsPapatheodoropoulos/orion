package com.orion.ingestion.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/** Creates the topic at startup so the consumer is assigned before the first span arrives (no 5-min metadata lag). */
@Configuration
public class KafkaTopicConfig {
    @Bean
    public NewTopic tracesTopic(@Value("${orion.kafka.traces-topic:otel.traces}") String name,
                                @Value("${orion.kafka.traces-partitions:${ORION_KAFKA_CONCURRENCY:6}}") int partitions,
                                @Value("${orion.kafka.traces-replicas:1}") int replicas) {
        return TopicBuilder.name(name).partitions(partitions).replicas(replicas).build();
    }

    @Bean
    public NewTopic tracesDltTopic(@Value("${orion.kafka.traces-topic:otel.traces}") String name,
                                   @Value("${orion.kafka.traces-replicas:1}") int replicas) {
        return TopicBuilder.name(name + ".DLT").partitions(1).replicas(replicas).build();
    }
}
