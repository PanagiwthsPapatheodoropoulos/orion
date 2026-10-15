package com.orion.ingestion.mute;

import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Service muting support (e.g. for maintenance windows).
 * Checks Redis for mute markers: mute:service:<name> or mute:service:*
 */
public final class MuteService {
    private MuteService() {}

    public static boolean isMuted(StringRedisTemplate redis, String serviceName) {
        if (redis == null || serviceName == null || serviceName.isBlank()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey("mute:service:" + serviceName))
                    || Boolean.TRUE.equals(redis.hasKey("mute:service:*"));
        } catch (Exception e) {
            return false;
        }
    }
}
