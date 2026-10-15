package com.orion.ingestion.incident.controller;

import com.orion.ingestion.ws.IncidentPubSubConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Slf4j
@RestController
@RequestMapping("/api/internal/incidents")
public class InternalIncidentController {

    private final StringRedisTemplate redis;
    private final String sharedSecret;
    private final com.orion.ingestion.findings.service.FindingNotifier notifier;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    public InternalIncidentController(StringRedisTemplate redis,
                                      @Value("${orion.internal.shared-secret}") String sharedSecret,
                                      com.orion.ingestion.findings.service.FindingNotifier notifier,
                                      com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.redis = redis;
        this.sharedSecret = sharedSecret;
        this.notifier = notifier;
        this.mapper = mapper;
    }

    @PostMapping("/notify")
    public ResponseEntity<?> receiveIncidentNotification(
            @RequestHeader(value = "X-Orion-Internal-Secret", required = false) String token,
            @RequestBody String incidentJson) {

        if (!constantTimeEquals(sharedSecret, token)) {
            log.warn("Unauthorized internal webhook call received.");
            return ResponseEntity.status(403).body("Forbidden");
        }

        log.info("Received verified incident notification. Publishing to Redis channel for all replicas...");
        redis.convertAndSend(IncidentPubSubConfig.CHANNEL, incidentJson);
        try {
            var n = mapper.readTree(incidentJson);
            notifier.notifyText("[ORION] INCIDENT root cause " + n.path("root_cause_service").asText("?")
                    + " (" + Math.round(n.path("confidence").asDouble() * 100) + "% confidence): " + n.path("summary").asText(""));
        } catch (Exception e) {
            log.debug("Incident webhook skipped: {}", e.getMessage());
        }
        return ResponseEntity.ok().build();
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
