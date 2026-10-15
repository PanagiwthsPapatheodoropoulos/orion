package com.orion.ingestion.kafka;

import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

@Configuration
public class KafkaErrorConfig {
    @Bean
    public CommonErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template,
                                                @Value("${orion.kafka.error-max-retries:6}") int retries,
                                                @Value("${orion.kafka.error-initial-backoff-ms:1000}") long initialMs) {
        ExponentialBackOffWithMaxRetries backoff = new ExponentialBackOffWithMaxRetries(retries);
        backoff.setInitialInterval(initialMs);
        backoff.setMultiplier(2.0);
        backoff.setMaxInterval(30_000L);
        // exhausted batches are parked in <topic>.DLT instead of being dropped
        var recoverer = new DeadLetterPublishingRecoverer(template,
                (rec, ex) -> new TopicPartition(rec.topic() + ".DLT", -1));
        return new DefaultErrorHandler(recoverer, backoff);
    }
}
