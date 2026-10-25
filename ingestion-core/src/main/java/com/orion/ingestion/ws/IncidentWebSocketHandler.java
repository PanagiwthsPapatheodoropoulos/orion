package com.orion.ingestion.ws;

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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.orion.ingestion.auth.SessionValidator;

@Slf4j
@Component
public class IncidentWebSocketHandler extends TextWebSocketHandler {

    private final Map<String, WebSocketSession> activeSessions = new ConcurrentHashMap<>();
    private final SessionValidator sessions;

    public IncidentWebSocketHandler(SessionValidator sessions) {
        this.sessions = sessions;
    }

    /** No token = the local dev bypass. Otherwise the handshake token must still be valid (not expired, revoked, deleted, demoted). */
    private boolean stillAuthorised(WebSocketSession session) {
        Object token = session.getAttributes().get("token");
        return token == null || sessions.validate(String.valueOf(token)).isPresent();
    }
    private static final String HEARTBEAT = "{\"type\":\"HEARTBEAT\"}";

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
        TextMessage message = new TextMessage(payload);
        activeSessions.values().forEach(session -> {
            try {
                if (session.isOpen()) {
                    session.sendMessage(message);
                }
            } catch (Exception e) {
                log.error("Failed to send WebSocket message to {}: {}", session.getId(), e.getMessage());
            }
        });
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
