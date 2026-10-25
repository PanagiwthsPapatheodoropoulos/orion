package com.orion.ingestion.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sns.SnsClient;

import java.net.URI;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import java.time.Duration;

/**
 * Default credential chain: env (AWS_ACCESS_KEY_ID/SECRET) in dev/Floci, IRSA/instance role in AWS.
 * Endpoint override is optional (empty uses real AWS).
 */
@Configuration
public class AwsConfig {

    @Value("${orion.aws.endpoint-override:}") private String endpointOverride;
    @Value("${orion.aws.region}") private String region;
    @Value("${orion.aws.timeout-seconds:15}") private int timeoutSeconds;

    private <B extends AwsClientBuilder<B, C>, C> B configure(B builder) {
        builder.region(Region.of(region)).credentialsProvider(DefaultCredentialsProvider.create())
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(Duration.ofSeconds(timeoutSeconds))
                        .apiCallAttemptTimeout(Duration.ofSeconds(Math.max(1, timeoutSeconds / 3)))
                        .build());
        if (!endpointOverride.isBlank()) builder.endpointOverride(URI.create(endpointOverride));
        return builder;
    }

    @Bean public SnsClient snsClient() { return configure(SnsClient.builder()).build(); }
    @Bean public DynamoDbClient dynamoDbClient() { return configure(DynamoDbClient.builder()).build(); }
}
