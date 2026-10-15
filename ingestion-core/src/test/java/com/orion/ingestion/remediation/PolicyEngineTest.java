package com.orion.ingestion.remediation;

import com.orion.ingestion.config.PolicyProperties;
import com.orion.ingestion.remediation.service.PolicyEngine;
import com.orion.ingestion.remediation.enums.RemediationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyEngineTest {

    private final PolicyProperties props = new PolicyProperties(
            true, // enabled
            List.of("RESTART_CONTAINER", "CLEAR_CACHE"),
            List.of("INCREASE_MEMORY_LIMIT"),
            List.of("DELETE_VOLUME"),
            List.of("payment-service", "auth-service"),
            2048,
            20
    );

    private final PolicyEngine engine = new PolicyEngine(props);

    @Test
    @DisplayName("Auto-approved action on normal service returns AUTO_APPROVED")
    void autoApprovedAction() {
        var eval = engine.evaluate("catalog-service", "RESTART_CONTAINER", Map.of());
        assertThat(eval.state()).isEqualTo(RemediationState.AUTO_APPROVED);
    }

    @Test
    @DisplayName("Auto-approved action on protected service requires human approval")
    void protectedServiceRequiresApproval() {
        var eval = engine.evaluate("payment-service", "RESTART_CONTAINER", Map.of());
        assertThat(eval.state()).isEqualTo(RemediationState.PROPOSED);
        assertThat(eval.reason()).contains("protected");
    }

    @Test
    @DisplayName("Action requiring approval returns PROPOSED")
    void requireApprovalAction() {
        var eval = engine.evaluate("order-service", "INCREASE_MEMORY_LIMIT", Map.of("new_limit_mb", 1024));
        assertThat(eval.state()).isEqualTo(RemediationState.PROPOSED);
    }

    @Test
    @DisplayName("Action exceeding memory limit quota is BLOCKED")
    void memoryQuotaExceededBlocked() {
        var eval = engine.evaluate("order-service", "INCREASE_MEMORY_LIMIT", Map.of("new_limit_mb", 4096));
        assertThat(eval.state()).isEqualTo(RemediationState.BLOCKED);
        assertThat(eval.reason()).contains("exceeds policy limit");
    }

    @Test
    @DisplayName("Blocked action is strictly BLOCKED")
    void blockedAction() {
        var eval = engine.evaluate("order-service", "DELETE_VOLUME", Map.of());
        assertThat(eval.state()).isEqualTo(RemediationState.BLOCKED);
    }

    @Test
    @DisplayName("When global auto-remediation is disabled, auto-approved actions require human approval")
    void globalKillSwitchEnforced() {
        var disabledProps = new PolicyProperties(false, List.of("RESTART_CONTAINER"), List.of(), List.of("DELETE_VOLUME"), List.of(), 2048, 20);
        var disabledEngine = new PolicyEngine(disabledProps);
        var eval = disabledEngine.evaluate("catalog-service", "RESTART_CONTAINER", Map.of());
        assertThat(eval.state()).isEqualTo(RemediationState.PROPOSED);
        assertThat(eval.reason()).contains("disabled");
    }

    @Test
    @DisplayName("Blocked action stays BLOCKED even when autonomous mode is disabled")
    void blockedBeatsKillSwitch() {
        var e = new PolicyEngine(new PolicyProperties(false, List.of("RESTART_CONTAINER"), List.of(), List.of("DELETE_VOLUME"), List.of(), 2048, 20));
        assertThat(e.evaluate("svc", "DELETE_VOLUME", Map.of()).state()).isEqualTo(RemediationState.BLOCKED);
    }

    @Test
    @DisplayName("Memory increase above the percent cap is BLOCKED")
    void memoryPercentCap() {
        var eval = engine.evaluate("order-service", "INCREASE_MEMORY_LIMIT", Map.of("current_limit_mb", 1000, "new_limit_mb", 1500));
        assertThat(eval.state()).isEqualTo(RemediationState.BLOCKED);
        assertThat(eval.reason()).contains("exceeds");
    }
}
