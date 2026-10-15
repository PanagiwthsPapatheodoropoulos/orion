package com.orion.ingestion.remediation.enums;

public enum RemediationState {
    PROPOSED,
    AUTO_APPROVED,
    APPROVED,
    REJECTED,
    DISPATCHED,
    EXECUTED,
    FAILED,
    SUPERSEDED,
    BLOCKED;

    public boolean isTerminal() {
        return this == REJECTED || this == EXECUTED || this == FAILED || this == SUPERSEDED || this == BLOCKED;
    }

    public boolean canTransitionTo(RemediationState next) {
        if (this == next) return true;
        if (isTerminal()) return false;
        return switch (this) {
            case PROPOSED -> next == APPROVED || next == REJECTED || next == AUTO_APPROVED || next == BLOCKED || next == SUPERSEDED;
            case AUTO_APPROVED, APPROVED -> next == DISPATCHED || next == SUPERSEDED;
            case DISPATCHED -> next == EXECUTED || next == FAILED;
            default -> false;
        };
    }
}
