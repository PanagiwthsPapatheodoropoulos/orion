package com.orion.ingestion.remediation.service;

import com.orion.ingestion.config.PolicyProperties;
import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.remediation.dto.RemediationEvaluation;
import com.orion.ingestion.remediation.enums.RemediationActionType;
import com.orion.ingestion.remediation.enums.RemediationState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Supplier;
import java.util.List;

@Slf4j
@Service
public class PolicyEngine {

    /** Read on every evaluation, so a change made in Settings applies without a restart. */
    private final Supplier<PolicyProperties> source;

    @Autowired
    public PolicyEngine(RuntimeSettings settings) {
        this.source = settings::policy;
    }

    /** Fixed policy (used by unit tests). */
    public PolicyEngine(PolicyProperties fixed) {
        this.source = () -> fixed;
    }

    public RemediationEvaluation evaluate(String serviceName, RemediationActionType actionType, Map<String, Object> parameters) {
        if (actionType == null) {
            return new RemediationEvaluation(RemediationState.BLOCKED, "Action type cannot be null");
        }
        return evaluate(serviceName, actionType.name(), parameters);
    }

    public RemediationEvaluation evaluate(String serviceName, String actionType, Map<String, Object> parameters) {
        if (actionType == null || actionType.isBlank()) {
            return new RemediationEvaluation(RemediationState.BLOCKED, "Action type cannot be blank");
        }

        PolicyProperties policy = source.get();   // one consistent snapshot per evaluation

        // Hard blocks win over everything, including the kill switch: a blocked action must never reach an approval button.
        if (in(policy.blockedActions(), actionType)) {
            return new RemediationEvaluation(RemediationState.BLOCKED, "Action '" + actionType + "' is strictly blocked by policy");
        }
        if ("INCREASE_MEMORY_LIMIT".equalsIgnoreCase(actionType)) {
            String veto = checkMemory(parameters, policy);
            if (veto != null) return new RemediationEvaluation(RemediationState.BLOCKED, veto);
        }

        if (!policy.enabled()) {
            return new RemediationEvaluation(RemediationState.PROPOSED,
                    "Autonomous execution globally disabled (AUTO_REMEDIATION_ENABLED=false); human operator sign-off required");
        }
        if (policy.protectedServices() != null
                && policy.protectedServices().stream().anyMatch(p -> p.equalsIgnoreCase(serviceName))) {
            return new RemediationEvaluation(RemediationState.PROPOSED, "Service '" + serviceName + "' is protected: requires human approval");
        }
        if (in(policy.requireApprovalActions(), actionType)) {
            return new RemediationEvaluation(RemediationState.PROPOSED, "Action '" + actionType + "' requires human operator approval");
        }
        if (in(policy.autoApprovedActions(), actionType)) {
            return new RemediationEvaluation(RemediationState.AUTO_APPROVED, "Action '" + actionType + "' is auto-approved by policy");
        }
        return new RemediationEvaluation(RemediationState.PROPOSED, "Action '" + actionType + "' requires manual verification");
    }

    /** Case-insensitive: "delete_volume" in an env list must still block DELETE_VOLUME. */
    private static boolean in(List<String> list, String value) {
        return list != null && list.stream().anyMatch(x -> x != null && x.trim().equalsIgnoreCase(value));
    }

    private String checkMemory(Map<String, Object> p, PolicyProperties policy) {
        if (p == null || !(p.get("new_limit_mb") instanceof Number n)) {
            return "INCREASE_MEMORY_LIMIT requires a numeric new_limit_mb";
        }
        if (n.intValue() > policy.maxMemoryLimitMb()) {
            return "Requested memory " + n.intValue() + "MB exceeds policy limit of " + policy.maxMemoryLimitMb() + "MB";
        }
        if (p.get("current_limit_mb") instanceof Number c && c.doubleValue() > 0) {
            double pct = (n.doubleValue() - c.doubleValue()) * 100.0 / c.doubleValue();
            if (pct > policy.maxMemoryIncreasePercent() + 0.5) {
                return String.format("Requested increase of %.1f%% exceeds the policy cap of %d%% per step",
                        pct, policy.maxMemoryIncreasePercent());
            }
        }
        return null;
    }
}
