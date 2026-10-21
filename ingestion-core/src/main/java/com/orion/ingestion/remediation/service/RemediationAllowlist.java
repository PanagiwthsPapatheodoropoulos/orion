package com.orion.ingestion.remediation.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Single source of truth for "which services may ORION act on". Fails CLOSED: an empty list permits nothing. */
@Slf4j
@Component
public class RemediationAllowlist {

    private final Set<String> allowed;
    private final boolean allowAll;

    public RemediationAllowlist(@Value("${orion.remediation.monitored-services-allowlist:}") String raw,
                                @Value("${orion.remediation.allow-all-in-dev:false}") boolean allowAllFlag,
                                Environment env) {
        this.allowed = Arrays.stream(raw == null ? new String[0] : raw.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        this.allowAll = allowAllFlag && env.acceptsProfiles(Profiles.of("dev"));
        if (allowAllFlag && !allowAll) {
            log.warn("orion.remediation.allow-all-in-dev is ignored outside the dev profile");
        }
        if (allowed.isEmpty() && allowAll) {
            log.warn("Remediation allowlist is empty and allow-all-in-dev is ON: every service may be targeted (dev only)");
        } else if (allowed.isEmpty()) {
            log.warn("ORION_MONITORED_SERVICES_ALLOWLIST is empty: every remediation proposal is refused until services are listed");
        }
    }

    public boolean permits(String service) {
        if (service == null || service.isBlank()) return false;
        if (!allowed.isEmpty()) return allowed.contains(service);
        return allowAll;
    }

    public void require(String service) {
        if (!permits(service)) {
            throw new SecurityException("Target '" + service + "' is not in the monitored-services allowlist");
        }
    }
}
