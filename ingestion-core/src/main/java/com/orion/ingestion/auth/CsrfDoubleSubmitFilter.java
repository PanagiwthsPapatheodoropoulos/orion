package com.orion.ingestion.auth;

import com.orion.ingestion.auth.service.CookieService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

@Component
public class CsrfDoubleSubmitFilter extends OncePerRequestFilter {

    private final CookieService cookieService;
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    public CsrfDoubleSubmitFilter(CookieService cookieService) {
        this.cookieService = cookieService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String uri = request.getRequestURI();
        boolean isExempt = uri.startsWith("/api/auth/") || uri.startsWith("/api/internal/")
                || uri.startsWith("/api/remediation/internal/");

        if (!SAFE_METHODS.contains(request.getMethod()) && !isExempt) {
            String headerCsrf = request.getHeader("X-XSRF-TOKEN");
            var cookieCsrf = cookieService.extractCookie(request, CookieService.CSRF_COOKIE_NAME);

            if (headerCsrf == null || cookieCsrf.isEmpty() || !headerCsrf.equals(cookieCsrf.get())) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Invalid or missing CSRF Token");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
