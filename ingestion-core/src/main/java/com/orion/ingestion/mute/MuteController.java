package com.orion.ingestion.mute;

import com.orion.ingestion.audit.Auditable;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

@Tag(name = "Maintenance windows", description = "Silence anomaly alerts for a service while you deploy or debug")
@RestController
@RequestMapping("/api/mutes")
@PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
@RequiredArgsConstructor
public class MuteController {

    private static final String PREFIX = "mute:service:";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.:*-]{1,100}");
    private static final int MAX_MINUTES = 24 * 60;

    private final StringRedisTemplate redis;

    public record MuteRequest(String service, Integer minutes, String reason) {}

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(200).build())) {
            while (keys.hasNext() && out.size() < 200) {
                String key = keys.next();
                Long ttl = redis.getExpire(key);
                if (ttl == null || ttl == -2L) continue;   // expired between SCAN and TTL: never list a dead window
                out.add(Map.of("service", key.substring(PREFIX.length()),
                        "secondsLeft", ttl,
                        "reason", Objects.toString(redis.opsForValue().get(key), "")));
            }
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("service"))));
        return out;
    }

    @PostMapping
    @Auditable
    public ResponseEntity<?> mute(@RequestBody MuteRequest req, Authentication auth) {
        String svc = req.service() == null ? "" : req.service().trim();
        if (!NAME.matcher(svc).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid service name"));
        }
        if ("*".equals(svc) && !isAdmin(auth)) {
            return ResponseEntity.status(403).body(Map.of("error", "Only an admin can mute every service"));
        }
        int minutes = req.minutes() == null ? 60 : Math.max(1, Math.min(req.minutes(), MAX_MINUTES));
        String reason = req.reason() == null ? "" : req.reason().trim();
        if (reason.length() > 200) reason = reason.substring(0, 200);
        redis.opsForValue().set(PREFIX + svc, reason, Duration.ofMinutes(minutes));
        return ResponseEntity.ok(Map.of("service", svc, "minutes", minutes));
    }

    @DeleteMapping
    @Auditable
    public ResponseEntity<?> unmute(@RequestParam String service, Authentication auth) {
        if (!NAME.matcher(service).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid service name"));
        }
        if ("*".equals(service) && !isAdmin(auth)) {
            return ResponseEntity.status(403).body(Map.of("error", "Only an admin can lift the global mute"));
        }
        redis.delete(PREFIX + service);
        return ResponseEntity.ok(Map.of("service", service, "muted", false));
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
