package com.orion.ingestion.auth;

import com.orion.ingestion.auth.service.CookieService;
import com.orion.ingestion.auth.service.JwtService;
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

    private final JwtService jwtService;
    private final CookieService cookieService;
    private final LocalBypass localBypass;
    private final com.orion.ingestion.auth.repository.UserRepository users;
    private final com.github.benmanes.caffeine.cache.Cache<String, String> currentRole =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(java.time.Duration.ofSeconds(30)).maximumSize(2000).build();

    public JwtAuthFilter(JwtService jwtService, CookieService cookieService,
                         com.orion.ingestion.auth.repository.UserRepository users, LocalBypass localBypass) {
        this.jwtService = jwtService;
        this.cookieService = cookieService;
        this.users = users;
        this.localBypass = localBypass;
    }

    /** The DB is the authority, not the role baked into a 15-minute token. "" = user no longer exists. */
    private String roleOf(String username, String claimRole) {
        try {
            return currentRole.get(username, u -> users.findByUsername(u).map(x -> x.getRole().name()).orElse(""));
        } catch (Exception e) {
            return claimRole == null ? "" : claimRole;   // DB hiccup: fall back to the signed claim
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        var tokenOpt = cookieService.extractCookie(request, CookieService.ACCESS_COOKIE_NAME);
        if (tokenOpt.isPresent()) {
            try {
                Claims claims = jwtService.validateAndExtractClaims(tokenOpt.get());
                String username = claims.getSubject();
                String role = username == null ? "" : roleOf(username, claims.get("role", String.class));

                if (username != null && !role.isEmpty() && !jwtService.isRevoked(claims)
                        && SecurityContextHolder.getContext().getAuthentication() == null) {
                    var auth = new UsernamePasswordAuthenticationToken(
                            username, null, List.of(new SimpleGrantedAuthority(role)));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            } catch (Exception e) {
                SecurityContextHolder.clearContext();
            }
        }
        if (SecurityContextHolder.getContext().getAuthentication() == null && localBypass.allows(request)) {
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    LocalBypass.USER, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        }
        filterChain.doFilter(request, response);
    }
}
