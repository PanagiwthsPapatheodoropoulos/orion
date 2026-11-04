package com.orion.ingestion.findings.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.enums.FindingSeverity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.orion.ingestion.common.NetGuard;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.mute.MuteService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Duration;
import java.util.Locale;

/** Optional webhook for new/regressed findings. The body works for Slack, Teams and Discord ("text" + "content"). */
@Slf4j
@Component
@RequiredArgsConstructor
public class FindingNotifier {
    private final ObjectMapper mapper;
    /** Names are resolved by NetGuard.GuardedDns (checked address == connected address). Redirects are never followed. */
    private final CloseableHttpClient http = HttpClients.custom()
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(new NetGuard.GuardedDns())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.ofSeconds(3))
                            .setSocketTimeout(Timeout.ofSeconds(5))
                            .build())
                    .build())
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .build();

    /** Bounded: a dead webhook can never pile up unbounded work (overflow is dropped). */
    private final ExecutorService sender = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100),
            r -> { Thread t = new Thread(r, "orion-webhook"); t.setDaemon(true); return t; },
            (r, ex) -> log.warn("Webhook queue is full (the webhook is slow or down): notification dropped"));

    @PreDestroy
    void close() {
        sender.shutdownNow();
        try { http.close(); } catch (Exception ignored) { }
    }

    @Value("${orion.notify.webhook-url:}") private String webhookUrl;
    @Value("${orion.notify.min-severity:HIGH}") private FindingSeverity minSeverity;
    @Value("${orion.notify.ui-url:}") private String uiUrl;

    public static final int DEFAULT_MAX_PER_MINUTE = 20;

    @Autowired(required = false)
    private StringRedisTemplate redis;

    private long windowStart;
    private int sentInWindow;

    /** Burst brake, shared by every replica through Redis (INCR + EXPIRE): N replicas no longer mean N times the limit. */
    private boolean underRateLimit() {
        int max = settings != null ? settings.integer("notify.maxPerMinute", DEFAULT_MAX_PER_MINUTE) : DEFAULT_MAX_PER_MINUTE;
        if (redis != null) {
            try {
                String key = "orion:notify:rate:" + System.currentTimeMillis() / 60_000;
                Long n = redis.opsForValue().increment(key);
                if (n != null && n == 1L) redis.expire(key, Duration.ofMinutes(2));
                if (n != null) {
                    if (n > max) {
                        log.warn("Finding webhook rate limit ({} per minute, all replicas) reached: notification skipped", max);
                        return false;
                    }
                    return true;
                }
            } catch (RuntimeException e) {
                log.debug("Shared webhook limiter unavailable, using the per-replica one: {}", e.getMessage());
            }
        }
        return underLocalRateLimit();
    }

    /** Fallback while Redis is unreachable. */
    private synchronized boolean underLocalRateLimit() {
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

    @Autowired(required = false)
    private RuntimeSettings settings;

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
                return FindingSeverity.valueOf(s.toUpperCase(Locale.ROOT));
            } catch (Exception ignored) {}
        }
        return minSeverity;
    }

    public void onFinding(Detection d) {
        String hook = webhookUrl();
        if (hook.isBlank() || d.severity().ordinal() < minSeverity().ordinal()) return;
        if (redis != null && MuteService.isMuted(redis, d.service())) return;   // maintenance window
        if (!underRateLimit()) return;
        notifyText("[ORION] " + d.severity() + " " + d.type() + " in " + d.service() + ": " + d.title());
    }

    /** Sends free-form text through the same webhook (used for incidents). */
    public void notifyText(String message) {
        String hook = webhookUrl();
        if (hook.isBlank()) return;
        try {
            URI uri = URI.create(hook);
            if (uri.getHost() == null || uri.getUserInfo() != null
                    || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
                log.warn("Finding webhook not sent: the configured URL is not a plain http(s) URL");
                return;
            }
            String text = message + (uiUrl.isBlank() ? "" : "\n" + uiUrl);
            String body = mapper.writeValueAsString(Map.of("text", text, "content", text));
            HttpPost post = new HttpPost(uri);
            post.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
            sender.execute(() -> {
                try {
                    http.execute(post, response -> {
                        if (response.getCode() >= 300) log.warn("Finding webhook answered HTTP {}", response.getCode());
                        return null;
                    });
                } catch (Exception e) {
                    log.warn("Finding webhook failed: {}", e.getMessage());   // includes "blocked address" from the guard
                }
            });
        } catch (Exception e) {
            log.warn("Finding webhook not sent: {}", e.getMessage());
        }
    }
}
