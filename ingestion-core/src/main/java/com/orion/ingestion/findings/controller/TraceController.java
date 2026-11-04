package com.orion.ingestion.findings.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/traces")
@RequiredArgsConstructor
public class TraceController {
    private final StringRedisTemplate redis;

    @GetMapping("/{traceId}")
    public ResponseEntity<String> get(@PathVariable String traceId) {
        if (!traceId.matches("[A-Za-z0-9]{16,64}")) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"invalid trace id\"}");
        }
        String json = redis.opsForValue().get("orion:trace:" + traceId);
        if (json == null) {
            return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"This trace was not stored: only traces behind a finding are kept, for a limited time and up to a per-minute cap\"}");
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }
}
