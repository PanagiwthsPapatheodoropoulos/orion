package com.orion.ingestion.ws;

import com.orion.ingestion.auth.service.CookieService;
import com.orion.ingestion.auth.service.JwtService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

@Component
@RequiredArgsConstructor
public class CookieHandshakeInterceptor implements HandshakeInterceptor {

    private final JwtService jwtService;
    private final CookieService cookieService;
    private final com.orion.ingestion.auth.LocalBypass localBypass;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            var http = servletRequest.getServletRequest();
            var tokenOpt = cookieService.extractCookie(http, CookieService.ACCESS_COOKIE_NAME);
            if (tokenOpt.isPresent()) {
                try {
                    var claims = jwtService.validateAndExtractClaims(tokenOpt.get());
                    if (jwtService.isRevoked(claims)) return false;
                    attributes.put("username", claims.getSubject());
                    if (claims.getExpiration() != null) attributes.put("exp", claims.getExpiration().getTime());
                    return true;
                } catch (Exception ignored) {}
            }
            if (localBypass.allows(http)) {   // dev bypass: no cookie, no expiry
                attributes.put("username", com.orion.ingestion.auth.LocalBypass.USER);
                return true;
            }
        }
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {}
}
