package com.orion.ingestion.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Fail-closed, constant-time check of the X-Orion-Internal-Secret header. */
@Component
public class InternalSecretVerifier {
    private final byte[] secret;

    public InternalSecretVerifier(@Value("${orion.internal.shared-secret}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("orion.internal.shared-secret must not be blank");
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public boolean matches(String presented) {
        return presented != null && MessageDigest.isEqual(secret, presented.getBytes(StandardCharsets.UTF_8));
    }
}
