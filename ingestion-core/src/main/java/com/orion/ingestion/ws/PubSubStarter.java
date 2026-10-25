package com.orion.ingestion.ws;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Starts the pub/sub listener without blocking or failing the application context; retries until Redis answers. PubSubWatchdog covers later drops. */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "orion.pubsub.auto-start", havingValue = "true", matchIfMissing = true)
public class PubSubStarter {

    private final RedisMessageListenerContainer container;

    @Scheduled(fixedDelayString = "${orion.pubsub.start-retry-ms:5000}")
    public void ensureRunning() {
        if (container.isRunning()) return;
        try {
            container.start();
            log.info("Redis pub/sub listener started");
        } catch (RuntimeException e) {
            log.warn("Redis pub/sub listener cannot start yet ({}): retrying", e.getMessage());
            try { container.stop(); } catch (RuntimeException ignored) { }   // reset a half-started container
        }
    }
}
