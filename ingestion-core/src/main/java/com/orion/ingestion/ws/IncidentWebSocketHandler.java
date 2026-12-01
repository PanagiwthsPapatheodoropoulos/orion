package com.orion.ingestion.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.auth.SessionValidator;
import com.orion.ingestion.project.service.ProjectService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Component
public class IncidentWebSocketHandler extends TextWebSocketHandler {

    private static final String HEARTBEAT = "{\"type\":\"HEARTBEAT\"}";

    private final Map<String, WebSocketSession> activeSessions = new ConcurrentHashMap<>();
    private final SessionValidator sessions;
    private final ProjectService projects;
    private final ObjectMapper mapper;
    private final Cache<String, Set<String>> allowedCache =
            Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(10)).maximumSize(1000).build();

    public IncidentWebSocketHandler(SessionValidator sessions, ProjectService projects, ObjectMapper mapper) {
        this.sessions = sessions;
        this.projects = projects;
        this.mapper = mapper;
    }

    /** A socket without a valid, unexpired, unrevoked session token is never served. */
    private boolean stillAuthorised(WebSocketSession session) {
        Object token = session.getAttributes().get("token");
        return token != null && sessions.validate(String.valueOf(token)).isPresent();
    }

    private static String lc(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private Set<String> allowedOf(WebSocketSession s) {
        String user = String.valueOf(s.getAttributes().get("username"));
        try {
            return allowedCache.get(user, u -> projects.allowedServicesFor(u).stream().map(IncidentWebSocketHandler::lc)
                    .collect(Collectors.toUnmodifiableSet()));
        } catch (RuntimeException e) {
            return Set.of();   // fail closed
        }
    }

    /** Admins get everything. Others get service-less "refetch" hints and events about their own services only. */
    private boolean canReceive(WebSocketSession s, JsonNode n) {
        if ("ROLE_ADMIN".equals(s.getAttributes().get("role"))) return true;
        if (n == null) return false;
        switch (n.path("type").asText("")) {
            case "HEARTBEAT", "TOPOLOGY_EVENT", "PROJECTS_EVENT", "SYSTEM_EVENT", "RESYNC", "INCIDENT_RESOLVED":
                return true;
            case "FINDING_EVENT":
                return !n.hasNonNull("service") || allowedOf(s).contains(lc(n.path("service").asText()));
            case "REMEDIATION_EVENT":
                return allowedOf(s).contains(lc(n.path("service_name").asText()));
            default:
                if (!n.hasNonNull("incident_id")) return false;
                Set<String> a = allowedOf(s);
                if (a.contains(lc(n.path("root_cause_service").asText())) || a.contains(lc(n.path("trigger_service").asText()))) return true;
                for (JsonNode x : n.path("impacted_services")) if (a.contains(lc(x.asText()))) return true;
                return false;
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        // Decorator ensures one slow client never blocks broadcast to other sessions
        activeSessions.put(session.getId(), new ConcurrentWebSocketSessionDecorator(session, 5_000, 512 * 1024));
        log.info("WebSocket client connected: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        activeSessions.remove(session.getId());
        log.info("WebSocket client disconnected: {}", session.getId());
    }

    public void broadcastIncident(String payload) {
        JsonNode node;
        try {
            node = mapper.readTree(payload);
        } catch (Exception e) {
            node = null;
        }
        TextMessage message = new TextMessage(payload);
        for (WebSocketSession session : activeSessions.values()) {
            try {
                if (session.isOpen() && canReceive(session, node)) session.sendMessage(message);
            } catch (Exception e) {
                log.error("Failed to send WebSocket message to {}: {}", session.getId(), e.getMessage());
            }
        }
    }

    @Scheduled(fixedRate = 30000)
    public void sweepStaleSessions() {
        PingMessage ping = new PingMessage();
        activeSessions.values().removeIf(session -> {
            if (!session.isOpen()) return true;
            if (!stillAuthorised(session)) {
                try { session.close(CloseStatus.POLICY_VIOLATION); } catch (IOException ignored) { }
                return true;
            }
            try {
                session.sendMessage(ping);
                session.sendMessage(new TextMessage(HEARTBEAT));   // a half-open socket never fires onclose: the browser watches for this
                return false;
            } catch (Exception e) {
                try { session.close(CloseStatus.GOING_AWAY); } catch (IOException ignored) {}
                return true;
            }
        });
    }
}
