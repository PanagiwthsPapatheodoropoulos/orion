package com.orion.ingestion.ws;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import org.springframework.util.backoff.FixedBackOff;
import java.util.List;

@Configuration
public class IncidentPubSubConfig {
    public static final String CHANNEL = "orion:incidents:live";
    public static final String PROBE_CHANNEL = "orion:events:probe";

    @Bean
    public RedisMessageListenerContainer incidentListenerContainer(RedisConnectionFactory cf, IncidentWebSocketHandler handler,
                                                                   PubSubWatchdog watchdog) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;   // started (and retried) by PubSubStarter: a Redis blip at boot is no longer fatal
            }
        };
        container.setConnectionFactory(cf);
        container.setRecoveryBackoff(new FixedBackOff(
                5_000L, FixedBackOff.UNLIMITED_ATTEMPTS));
        container.addMessageListener(
                (message, pattern) -> {
                    if (PROBE_CHANNEL.equals(new String(message.getChannel(), StandardCharsets.UTF_8))) {
                        watchdog.onProbe();
                        return;
                    }
                    handler.broadcastIncident(new String(message.getBody(), StandardCharsets.UTF_8));
                },
                List.of(
                        new ChannelTopic(CHANNEL),
                        new ChannelTopic("orion:events:remediation"),
                        new ChannelTopic("orion:events:findings"),
                        new ChannelTopic("orion:events:topology"),
                        new ChannelTopic("orion:events:projects"),
                        new ChannelTopic(PROBE_CHANNEL)));
        return container;
    }
}
