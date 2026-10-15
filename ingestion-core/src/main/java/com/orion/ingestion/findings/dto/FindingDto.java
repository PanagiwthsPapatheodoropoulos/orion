package com.orion.ingestion.findings.dto;

import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingStatus;
import com.orion.ingestion.findings.enums.FindingType;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record FindingDto(
        Long id, FindingType type, FindingSeverity severity, FindingStatus status, String source,
        String service, String resource, String title, String summary, Map<String, Object> evidence,
        long occurrences, double totalImpactMs, double maxImpactMs, Instant firstSeen, Instant lastSeen,
        List<String> sampleTraceIds, String fixActionId, String fixActionState, List<FixSuggestion> suggestions) {}
