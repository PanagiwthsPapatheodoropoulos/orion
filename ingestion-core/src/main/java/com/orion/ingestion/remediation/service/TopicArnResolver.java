package com.orion.ingestion.remediation.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sns.SnsClient;

import java.time.Duration;

@Slf4j
@Service
public class TopicArnResolver {

    private final SnsClient snsClient;
    private final Cache<String, String> cache;

    @Value("${orion.aws.remediation-topic-name:orion-remediation-actions}")
    private String defaultTopicName;

    @Value("${orion.aws.remediation-topic-arn:}")
    private String topicArnOverride;

    public TopicArnResolver(SnsClient snsClient) {
        this.snsClient = snsClient;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofHours(1))
                .maximumSize(20)
                .build();
    }

    public String resolve() {
        if (topicArnOverride != null && !topicArnOverride.isBlank()) {
            return topicArnOverride;
        }
        return cache.get(defaultTopicName, name -> {
            log.info("Resolving SNS topic ARN for: {}", name);
            return snsClient.createTopic(b -> b.name(name)).topicArn();
        });
    }
}
