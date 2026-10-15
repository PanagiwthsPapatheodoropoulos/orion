package com.orion.ingestion.ws;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

@Configuration
public class IncidentPubSubConfig {
    public static final String CHANNEL = "orion:incidents:live";

    @Bean
    public RedisMessageListenerContainer incidentListenerContainer(RedisConnectionFactory cf, IncidentWebSocketHandler handler) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(cf);
        container.addMessageListener(
                (message, pattern) -> handler.broadcastIncident(new String(message.getBody(), StandardCharsets.UTF_8)),
                java.util.List.of(
                        new ChannelTopic(CHANNEL),
                        new ChannelTopic("orion:events:remediation"),
                        new ChannelTopic("orion:events:findings")));
        return container;
    }
}
