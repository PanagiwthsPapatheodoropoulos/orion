package com.orion.ingestion.auth.service;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Optional;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Service
public class CookieService {

    public static final String ACCESS_COOKIE_NAME = "orion_access_token";
    public static final String REFRESH_COOKIE_NAME = "orion_refresh_token";
    public static final String CSRF_COOKIE_NAME = "XSRF-TOKEN";

    private final Environment env;

    @Value("${orion.jwt.access-token-validity-ms:900000}")
    private long accessMs;

    @Value("${orion.jwt.refresh-token-validity-ms:604800000}")
    private long refreshMs;

    @Value("${orion.cookies.secure:}")   // empty = secure everywhere except the dev profile
    private String secureOverride;

    public CookieService(Environment env) {
        this.env = env;
    }

    private boolean isSecure() {
        if (!secureOverride.isBlank()) return Boolean.parseBoolean(secureOverride);
        return !env.acceptsProfiles(Profiles.of("dev"));
    }

    public void setAccessCookie(HttpServletResponse response, String accessToken) {
        ResponseCookie access = ResponseCookie.from(ACCESS_COOKIE_NAME, accessToken)
                .httpOnly(true).secure(isSecure()).path("/").maxAge(accessMs / 1000).sameSite("Lax").build();
        response.addHeader(HttpHeaders.SET_COOKIE, access.toString());
    }

    public void setAuthCookies(HttpServletResponse response, String accessToken, String refreshToken) {
        setAccessCookie(response, accessToken);
        ResponseCookie refresh = ResponseCookie.from(REFRESH_COOKIE_NAME, refreshToken)
                .httpOnly(true).secure(isSecure()).path("/api/auth").maxAge(refreshMs / 1000).sameSite("Lax").build();
        response.addHeader(HttpHeaders.SET_COOKIE, refresh.toString());
    }

    public void setCsrfCookie(HttpServletResponse response, String csrfToken) {
        ResponseCookie csrf = ResponseCookie.from(CSRF_COOKIE_NAME, csrfToken)
                .httpOnly(false).secure(isSecure()).path("/").maxAge(refreshMs / 1000).sameSite("Lax").build();
        response.addHeader(HttpHeaders.SET_COOKIE, csrf.toString());
    }

    public void clearAuthCookies(HttpServletResponse response) {
        ResponseCookie clearAccess = ResponseCookie.from(ACCESS_COOKIE_NAME, "")
                .httpOnly(true).secure(isSecure()).path("/").maxAge(0).build();
        ResponseCookie clearRefresh = ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true).secure(isSecure()).path("/api/auth").maxAge(0).build();
        ResponseCookie clearCsrf = ResponseCookie.from(CSRF_COOKIE_NAME, "")
                .httpOnly(false).secure(isSecure()).path("/").maxAge(0).build();

        response.addHeader(HttpHeaders.SET_COOKIE, clearAccess.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, clearRefresh.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, clearCsrf.toString());
    }

    public Optional<String> extractCookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return Optional.empty();
        return Arrays.stream(request.getCookies())
                .filter(c -> name.equals(c.getName()))
                .map(Cookie::getValue)
                .findFirst();
    }
}
