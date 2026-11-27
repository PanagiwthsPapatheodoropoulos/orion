package com.orion.ingestion.auth;

import com.orion.ingestion.auth.service.CookieService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final SessionValidator sessions;
    private final CookieService cookieService;

    public static int claimedVersion(Claims c) {
        Integer v = c.get("tv", Integer.class);
        return v == null ? 0 : v;
    }

    public JwtAuthFilter(SessionValidator sessions, CookieService cookieService) {
        this.sessions = sessions;
        this.cookieService = cookieService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        var tokenOpt = cookieService.extractCookie(request, CookieService.ACCESS_COOKIE_NAME);
        if (tokenOpt.isPresent() && SecurityContextHolder.getContext().getAuthentication() == null) {
            sessions.validate(tokenOpt.get()).ifPresent(s ->
                    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                            s.username(), null, List.of(new SimpleGrantedAuthority(s.role())))));
        }
        filterChain.doFilter(request, response);
    }
}
