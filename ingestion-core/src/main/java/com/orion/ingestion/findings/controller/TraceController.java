package com.orion.ingestion.findings.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.orion.ingestion.auth.ServiceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.util.Set;

@RestController
@RequestMapping("/api/traces")
@RequiredArgsConstructor
public class TraceController {
    private static final String NOT_FOUND =
            "{\"error\":\"This trace was not stored: only traces behind a finding are kept, for a limited time and up to a per-minute cap\"}";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final ServiceAccess access;

    @GetMapping("/{traceId}")
    public ResponseEntity<String> get(@PathVariable String traceId) {
        if (!traceId.matches("[A-Za-z0-9]{16,64}")) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"invalid trace id\"}");
        }
        String json = redis.opsForValue().get("orion:trace:" + traceId);
        if (json == null) return notFound();
        Set<String> allowed = access.allowed();
        if (allowed != null) {   // a tenant only sees the spans of its own services
            try {
                JsonNode rows = mapper.readTree(json);
                ArrayNode kept = mapper.createArrayNode();
                if (rows.isArray()) {
                    for (JsonNode r : rows) {
                        if (allowed.contains(r.path("service").asText("").toLowerCase(Locale.ROOT))) kept.add(r);
                    }
                }
                if (kept.isEmpty()) return notFound();
                json = mapper.writeValueAsString(kept);
            } catch (Exception e) {
                return notFound();
            }
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    private static ResponseEntity<String> notFound() {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(NOT_FOUND);
    }
}
