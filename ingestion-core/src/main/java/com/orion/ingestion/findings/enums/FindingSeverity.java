package com.orion.ingestion.findings.enums;

public enum FindingSeverity {
    LOW, MEDIUM, HIGH, CRITICAL;

    public static FindingSeverity max(FindingSeverity a, FindingSeverity b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
