package com.orion.ingestion.ws;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Redis pub/sub is fire-and-forget: this notices a dead subscription and tells every browser to resync once it is back. */
@Slf4j
@Component
@RequiredArgsConstructor
public class PubSubWatchdog {

    private final StringRedisTemplate redis;
    private final IncidentWebSocketHandler ws;

    private volatile long sentAt;
    private volatile long receivedAt;
    private volatile boolean degraded;

    @Scheduled(fixedDelay = 15_000, initialDelay = 20_000)
    public void probe() {
        if (sentAt != 0 && receivedAt < sentAt && !degraded) {
            degraded = true;
            log.warn("Redis pub/sub probe was not received: live events may be lost until it recovers");
        }
        try {
            sentAt = System.currentTimeMillis();
            redis.convertAndSend(IncidentPubSubConfig.PROBE_CHANNEL, String.valueOf(sentAt));
        } catch (Exception e) {
            degraded = true;
        }
    }

    void onProbe() {
        receivedAt = System.currentTimeMillis();
        if (degraded) {
            degraded = false;
            log.info("Redis pub/sub recovered: asking every browser to resync");
            ws.broadcastIncident("{\"type\":\"RESYNC\"}");
        }
    }
}
