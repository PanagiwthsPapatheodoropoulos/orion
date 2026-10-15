package com.orion.ingestion.auth;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Zero-login for a developer's own machine. Active only with the dev profile AND orion.auth.local-bypass=true. */
@Slf4j
@Component
public class LocalBypass {
    public static final String USER = "local-admin";
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    private final boolean active;
    private final Set<String> origins;

    public LocalBypass(Environment env,
                       @Value("${orion.auth.local-bypass:false}") boolean flag,
                       @Value("${orion.cors.allowed-origins}") String allowedOrigins) {
        this.active = flag && env.acceptsProfiles(Profiles.of("dev"));
        this.origins = Arrays.stream(allowedOrigins.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        if (active) log.warn("LOCAL DEV BYPASS is ON: loopback requests are treated as admin. Never expose this stack beyond localhost.");
    }

    public boolean allows(HttpServletRequest req) {
        if (!active || req == null) return false;
        if (req.getHeader("X-Orion-Edge") != null) return false;                 // came through the public nginx
        if (!LOCAL_HOSTS.contains(hostOf(req.getHeader("Host")))) return false;  // DNS rebinding / LAN names
        String origin = req.getHeader("Origin");
        return origin == null || origins.contains(origin);                       // no cross-site pages
    }

    private static String hostOf(String header) {
        if (header == null) return "";
        String h = header.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) { int end = h.indexOf(']'); return end > 0 ? h.substring(0, end + 1) : ""; }
        int c = h.indexOf(':');
        return c >= 0 ? h.substring(0, c) : h;
    }
}
