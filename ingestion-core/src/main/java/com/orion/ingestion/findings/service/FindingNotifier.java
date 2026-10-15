package com.orion.ingestion.findings.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.enums.FindingSeverity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Optional webhook for new/regressed findings. The body works for Slack, Teams and Discord ("text" + "content"). */
@Slf4j
@Component
@RequiredArgsConstructor
public class FindingNotifier {
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Value("${orion.notify.webhook-url:}") private String webhookUrl;
    @Value("${orion.notify.min-severity:HIGH}") private FindingSeverity minSeverity;
    @Value("${orion.notify.ui-url:}") private String uiUrl;

    public static final int DEFAULT_MAX_PER_MINUTE = 20;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.data.redis.core.StringRedisTemplate redis;

    private long windowStart;
    private int sentInWindow;

    /** Burst brake: connecting a noisy app must not flood Slack. The limit is editable in Settings. */
    private synchronized boolean underRateLimit() {
        long now = System.currentTimeMillis();
        if (now - windowStart > 60_000) {
            windowStart = now;
            sentInWindow = 0;
        }
        int max = settings != null ? settings.integer("notify.maxPerMinute", DEFAULT_MAX_PER_MINUTE) : DEFAULT_MAX_PER_MINUTE;
        if (sentInWindow >= max) {
            log.warn("Finding webhook rate limit ({} per minute) reached: notification skipped", max);
            return false;
        }
        sentInWindow++;
        return true;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orion.ingestion.config.RuntimeSettings settings;

    public String webhookUrl() {
        if (settings != null) {
            return settings.string("notify.webhookUrl", webhookUrl);
        }
        return webhookUrl;
    }

    public FindingSeverity minSeverity() {
        if (settings != null) {
            String s = settings.string("notify.minSeverity", minSeverity.name());
            try {
                return FindingSeverity.valueOf(s.toUpperCase(java.util.Locale.ROOT));
            } catch (Exception ignored) {}
        }
        return minSeverity;
    }

    public void onFinding(Detection d) {
        String hook = webhookUrl();
        if (hook.isBlank() || d.severity().ordinal() < minSeverity().ordinal()) return;
        if (redis != null && com.orion.ingestion.mute.MuteService.isMuted(redis, d.service())) return;   // maintenance window
        if (!underRateLimit()) return;
        notifyText("[ORION] " + d.severity() + " " + d.type() + " in " + d.service() + ": " + d.title());
    }

    /** Sends free-form text through the same webhook (used for incidents). */
    public void notifyText(String message) {
        String hook = webhookUrl();
        if (hook.isBlank()) return;
        try {
            String text = message + (uiUrl.isBlank() ? "" : "\n" + uiUrl);
            String body = mapper.writeValueAsString(Map.of("text", text, "content", text));
            http.sendAsync(HttpRequest.newBuilder(URI.create(hook)).timeout(Duration.ofSeconds(5))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                            HttpResponse.BodyHandlers.discarding())
                    .whenComplete((r, e) -> {
                        if (e != null) log.warn("Finding webhook failed: {}", e.getMessage());
                        else if (r.statusCode() >= 300) log.warn("Finding webhook answered HTTP {}", r.statusCode());
                    });
        } catch (Exception e) {
            log.warn("Finding webhook not sent: {}", e.getMessage());
        }
    }
}
