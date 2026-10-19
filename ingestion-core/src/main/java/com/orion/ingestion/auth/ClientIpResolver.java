package com.orion.ingestion.auth;

import jakarta.servlet.http.HttpServletRequest;

public final class ClientIpResolver {
    private ClientIpResolver() {}

    /** Resolves client IP using Tomcat's RemoteIpValve-rewritten remote address rather than raw headers. */
    public static String resolve(HttpServletRequest req) {
        if (req == null) return "unknown";
        // Never read X-Forwarded-For directly: it is client-controlled and defeats the login lockout.
        // Tomcat's RemoteIpValve (server.forward-headers-strategy=native) rewrites getRemoteAddr() for trusted proxies only.
        String addr = req.getRemoteAddr();
        return addr != null ? addr : "unknown";
    }
}
