package com.orion.ingestion.integration;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.SNS;

@Testcontainers
class FlociSnsIntegrationTest {

    // Το floci/floci είναι API-compatible με LocalStack, οπότε χρησιμοποιούμε το επίσημο
    // org.testcontainers:localstack module με custom image name (ΜΗ επαληθευμένο: βλ. §13.3).
    @Container
    static LocalStackContainer floci = new LocalStackContainer(
            DockerImageName.parse("floci/floci:latest-compat")
                    .asCompatibleSubstituteFor("localstack/localstack")
    ).withServices(SNS);

    @Test
    void shouldCreateTopicAndVerifyOnFloci() {
        SnsClient sns = SnsClient.builder()
                .endpointOverride(floci.getEndpointOverride(SNS))
                .region(Region.of(floci.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(floci.getAccessKey(), floci.getSecretKey())))
                .build();

        var res = sns.createTopic(b -> b.name("orion-incidents"));
        assertThat(res.topicArn()).contains("orion-incidents");

        var topics = sns.listTopics().topics();
        assertThat(topics).anyMatch(t -> t.topicArn().equals(res.topicArn()));
    }
}
