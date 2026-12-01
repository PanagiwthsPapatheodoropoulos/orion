package com.orion.ingestion.auth;

import com.orion.ingestion.project.service.ProjectService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.*;
import java.util.stream.Collectors;

/** One answer to "may the current user touch this service / incident?". Admins are unrestricted (allowed() == null). */
@Component
@RequiredArgsConstructor
public class ServiceAccess {

    private final ProjectService projects;

    /** null = unrestricted. Otherwise the lower-cased service and project names the caller owns. */
    public Set<String> allowed() {
        Set<String> a = projects.allowedServicesForCurrentUser();
        if (a == null) return null;
        return a.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    public boolean permits(String service) {
        Set<String> a = allowed();
        return a == null || (service != null && a.contains(service.toLowerCase(Locale.ROOT)));
    }

    public void require(String service) {
        if (!permits(service)) throw new AccessDeniedException("Service is outside your projects");
    }

    /** An incident is visible when its root cause, trigger or any impacted service belongs to the caller. */
    public static boolean incidentVisible(Map<String, AttributeValue> item, Set<String> allowedLower) {
        if (allowedLower == null) return true;
        for (String k : List.of("root_cause_service", "trigger_service")) {
            AttributeValue v = item.get(k);
            if (v != null && v.s() != null && allowedLower.contains(v.s().toLowerCase(Locale.ROOT))) return true;
        }
        AttributeValue imp = item.get("impacted_services");
        if (imp != null && imp.hasL()) {
            for (AttributeValue x : imp.l()) {
                if (x.s() != null && allowedLower.contains(x.s().toLowerCase(Locale.ROOT))) return true;
            }
        }
        return false;
    }
}
