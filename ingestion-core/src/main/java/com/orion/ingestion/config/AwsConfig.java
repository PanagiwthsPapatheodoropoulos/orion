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

/**
 * Default credential chain: env (AWS_ACCESS_KEY_ID/SECRET) σε dev/Floci, IRSA/instance role σε πραγματικό AWS.
 * Το endpoint override είναι προαιρετικό (κενό = πραγματικό AWS).
 */
@Configuration
public class AwsConfig {

    @Value("${orion.aws.endpoint-override:}") private String endpointOverride;
    @Value("${orion.aws.region}") private String region;
    @Value("${orion.aws.timeout-seconds:15}") private int timeoutSeconds;

    private <B extends AwsClientBuilder<B, C>, C> B configure(B builder) {
        builder.region(Region.of(region)).credentialsProvider(DefaultCredentialsProvider.create())
                .overrideConfiguration(software.amazon.awssdk.core.client.config.ClientOverrideConfiguration.builder()
                        .apiCallTimeout(java.time.Duration.ofSeconds(timeoutSeconds))
                        .apiCallAttemptTimeout(java.time.Duration.ofSeconds(Math.max(1, timeoutSeconds / 3)))
                        .build());
        if (!endpointOverride.isBlank()) builder.endpointOverride(URI.create(endpointOverride));
        return builder;
    }

    @Bean public SnsClient snsClient() { return configure(SnsClient.builder()).build(); }
    @Bean public DynamoDbClient dynamoDbClient() { return configure(DynamoDbClient.builder()).build(); }
}
