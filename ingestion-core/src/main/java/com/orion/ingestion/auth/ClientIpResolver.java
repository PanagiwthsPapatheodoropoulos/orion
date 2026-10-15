package com.orion.ingestion.auth;

import jakarta.servlet.http.HttpServletRequest;

public final class ClientIpResolver {
    private ClientIpResolver() {}

    /**
     * Bug 17 fix: Εξάγει την πραγματική IP πελάτη από το πρώτο entry του X-Forwarded-For header
     * εφόσον υπάρχει έγκυρος reverse proxy / ingress, διαφορετικά fallback στο getRemoteAddr().
     */
    public static String resolve(HttpServletRequest req) {
        if (req == null) return "unknown";
        // Never read X-Forwarded-For directly: it is client-controlled and defeats the login lockout.
        // Tomcat's RemoteIpValve (server.forward-headers-strategy=native) rewrites getRemoteAddr() for trusted proxies only.
        String addr = req.getRemoteAddr();
        return addr != null ? addr : "unknown";
    }
}
