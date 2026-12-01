package com.orion.ingestion.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration
public class EnvValidationConfig {

    @Value("${orion.jwt.secret}") private String jwtSecret;
    @Value("${orion.internal.shared-secret}") private String sharedSecret;
    @Autowired private Environment env;
    @Value("${orion.oauth2.enabled:false}") private boolean oauth2Enabled;
    @Value("${orion.oauth2.worker-client-secret:}") private String workerSecret;
    @Value("${orion.remediation.signing-key:}") private String signingKey;

    private static boolean weak(String s) {
        if (s == null || s.length() < 32) return true;
        String l = s.toLowerCase();
        return l.contains("change-me") || l.contains("change-in-prod") || l.startsWith("dev-");
    }

    @PostConstruct
    public void validateSecrets() {
        if (!env.acceptsProfiles(Profiles.of("dev", "test"))) {
            if (weak(jwtSecret)) {
                throw new IllegalStateException("CRITICAL SECURITY ERROR: ORION_JWT_SECRET is invalid or using default value in non-dev profile!");
            }
            if (weak(sharedSecret)) {
                throw new IllegalStateException("CRITICAL SECURITY ERROR: ORION_INTERNAL_SHARED_SECRET is invalid in non-dev profile!");
            }
            if (weak(signingKey) || signingKey.equals(jwtSecret)) {
                throw new IllegalStateException("CRITICAL SECURITY ERROR: ORION_REMEDIATION_SIGNING_KEY must be set explicitly (32+ random chars, not 'change-me...') "
                        + "and must differ from ORION_JWT_SECRET in a non-dev profile. Add it to .env (see .env.example).");
            }
        }
        // fail closed in EVERY profile: there is no built-in default any more
        if (oauth2Enabled && weak(workerSecret)) {
            throw new IllegalStateException("ORION_WORKER_CLIENT_SECRET must be set (32+ chars) when ORION_OAUTH2_ENABLED=true");
        }
    }
}
