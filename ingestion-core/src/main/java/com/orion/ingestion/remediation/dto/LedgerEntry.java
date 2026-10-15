package com.orion.ingestion.remediation.dto;

public record LedgerEntry(
        long seq,
        String actionId,
        String incidentId,
        String fromState,
        String toState,
        String actor,
        String payloadHash,
        String prevHash,
        String entryHash,
        String createdAt
) {}
