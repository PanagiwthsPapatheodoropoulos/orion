package com.orion.ingestion.metrics;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Learns "which service answers at this address" from real traces, so edges point at service names, not hosts. */
@Slf4j
@Component
public class PeerAliases {
    public static final String KEY = "orion:peer-alias";

    private final StringRedisTemplate redis;
    private volatile Map<String, String> snapshot = Map.of();
    private final Set<String> written = ConcurrentHashMap.newKeySet();

    public PeerAliases(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public String resolve(String peer) {
        return peer == null ? null : snapshot.getOrDefault(peer, peer);
    }

    public void learn(String peer, String service) {
        if (peer == null || service == null || peer.equals(service)) return;
        if (!written.add(peer + "\u0000" + service)) return;   // once per pair per refresh cycle
        try {
            redis.opsForHash().put(KEY, peer, service);
            redis.expire(KEY, Duration.ofHours(24));
        } catch (Exception e) {
            log.debug("Peer alias not stored: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 5_000)
    public void refresh() {
        written.clear();
        try {
            Map<String, String> next = new HashMap<>();
            redis.opsForHash().entries(KEY).forEach((k, v) -> next.put(String.valueOf(k), String.valueOf(v)));
            snapshot = Map.copyOf(next);
        } catch (Exception e) {
            log.debug("Peer alias refresh failed, keeping the previous snapshot: {}", e.getMessage());
        }
    }
}
