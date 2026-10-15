package com.orion.ingestion.findings.analysis;

import com.orion.ingestion.auth.service.TokenHasher;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;

import java.util.Map;

public record Detection(FindingType type, String service, String resource, FindingSeverity severity,
                        String title, String summary, Map<String, Object> evidence,
                        String traceId, double impactMs) {
    public String fingerprint() {
        return TokenHasher.sha256(type.name() + "|" + service + "|" + resource).substring(0, 40);
    }
}
