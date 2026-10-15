package com.orion.ingestion.findings.dto;

import java.util.List;
import java.util.Map;

public record FixSuggestion(
        String id, String title, String rationale, List<String> steps,
        String codeLanguage, String code, String risk,
        boolean automatable, String actionType, String targetService, Map<String, Object> actionParams) {}
