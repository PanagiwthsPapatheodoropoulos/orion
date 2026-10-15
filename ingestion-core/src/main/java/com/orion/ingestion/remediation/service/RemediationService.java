package com.orion.ingestion.remediation.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.remediation.dto.ActionDispatchedEvent;
import com.orion.ingestion.remediation.dto.ActionStatusEvent;
import com.orion.ingestion.remediation.dto.ParamDiff;
import com.orion.ingestion.remediation.dto.ProposeRequest;
import com.orion.ingestion.remediation.dto.RemediationEvaluation;
import com.orion.ingestion.remediation.entity.RemediationActionEntity;
import com.orion.ingestion.remediation.enums.RemediationActionType;
import com.orion.ingestion.remediation.enums.RemediationState;
import com.orion.ingestion.remediation.repository.RemediationActionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class RemediationService {

    private final RemediationActionRepository actionRepo;
    private final PolicyEngine policyEngine;
    private final RemediationLedger ledger;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    @Value("${orion.remediation.monitored-services-allowlist:}")
    private String allowlistRaw;

    @Value("${orion.remediation.action-validity-seconds:300}")
    private long actionValiditySeconds;

    @Value("${orion.remediation.approval-ttl-seconds:900}")
    private long approvalTtlSeconds;

    @Value("${orion.remediation.dispatch-timeout-seconds:600}")
    private long dispatchTimeoutSeconds;

    @Value("${orion.remediation.max-auto-per-hour:3}")
    private int defaultMaxAutoPerHour;

    private final org.springframework.data.redis.core.StringRedisTemplate redis;
    private final com.orion.ingestion.config.RuntimeSettings settings;

    private String computeDiff(Map<String, Object> params, RemediationActionType actionType) {
        List<ParamDiff> diffs = new ArrayList<>();
        if (params != null) {
            if (params.containsKey("current_limit_mb") && params.containsKey("new_limit_mb")) {
                diffs.add(new ParamDiff("memory_limit_mb",
                        String.valueOf(params.get("current_limit_mb")),
                        String.valueOf(params.get("new_limit_mb"))));
            }
            if (actionType == RemediationActionType.RESTART_CONTAINER) {
                String curr = params.containsKey("current_status") ? String.valueOf(params.get("current_status")) : "unhealthy";
                diffs.add(new ParamDiff("container_state", curr, "restarting"));
                if (params.containsKey("current_restart_count")) {
                    try {
                        int count = Integer.parseInt(String.valueOf(params.get("current_restart_count")));
                        diffs.add(new ParamDiff("restart_count", String.valueOf(count), String.valueOf(count + 1)));
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        try {
            return mapper.writeValueAsString(diffs);
        } catch (Exception e) {
            return "[]";
        }
    }

    private int autoCap() {
        return settings.integer("policy.maxAutoPerHour", defaultMaxAutoPerHour);
    }

    /** Counts one auto-approval in the current clock hour. false = the cap is used up (0 = unlimited). */
    private boolean takeAutoBudget() {
        int cap = autoCap();
        if (cap <= 0) return true;
        try {
            String key = "orion:auto-remediation:" + (System.currentTimeMillis() / 3_600_000L);
            Long n = redis.opsForValue().increment(key);
            if (n != null && n == 1L) redis.expire(key, java.time.Duration.ofHours(2));
            return n != null && n <= cap;
        } catch (Exception e) {
            log.warn("Auto-remediation budget check failed, requiring human approval: {}", e.getMessage());
            return false;
        }
    }

    /** The SNS publish of a dispatched action failed: close it now instead of waiting for the reaper. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void failDispatch(String actionId, String reason) {
        recordResult(actionId, "FAILED", Map.of("reason", reason));
    }

    @Transactional
    public RemediationActionEntity propose(ProposeRequest req, String actor) {
        if (req.incidentId() == null || !req.incidentId().matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid incident id");
        }
        // the Gate is the single authority: every proposal (RCA worker, findings, manual) passes the same allowlist
        List<String> allow = Arrays.stream(allowlistRaw.split(",")).map(String::trim).filter(s -> !s.isBlank()).toList();
        if (!allow.isEmpty() && !allow.contains(req.serviceName())) {
            throw new SecurityException("Target '" + req.serviceName() + "' is not in the monitored-services allowlist");
        }
        String actionId = "act-" + UUID.randomUUID().toString().substring(0, 12);
        String paramJson = toJson(req.parameters() != null ? req.parameters() : Map.of());
        String diffJson = computeDiff(req.parameters(), req.actionType());

        // Policy evaluation
        RemediationEvaluation eval = policyEngine.evaluate(req.serviceName(), req.actionType(), req.parameters());
        if (eval.state() == RemediationState.AUTO_APPROVED && !takeAutoBudget()) {
            eval = new RemediationEvaluation(RemediationState.PROPOSED,
                    "Hourly auto-remediation cap (" + autoCap() + ") reached: human approval required");
        }
        RemediationState initialState = eval.state();

        // Supersede earlier pending proposals and leave a ledger entry for each one
        for (RemediationActionEntity old : actionRepo.findByIncidentIdOrderByCreatedAtAsc(req.incidentId())) {
            if (old.getState() == RemediationState.PROPOSED || old.getState() == RemediationState.AUTO_APPROVED) {
                ledger.recordTransition(req.incidentId(), old.getId(), old.getState(), RemediationState.SUPERSEDED,
                        "SYSTEM", toJson(Map.of("superseded_by", actionId)));
            }
        }
        actionRepo.supersedePendingActions(req.incidentId(), actionId, Instant.now());

        RemediationActionEntity action = RemediationActionEntity.builder()
                .id(actionId)
                .incidentId(req.incidentId())
                .target(req.serviceName())
                .actionType(req.actionType())
                .params(paramJson)
                .diff(diffJson)
                .state(initialState)
                .policyDecision(eval.state().name())
                .policyReasons(eval.reason())
                .proposedBy(actor)
                .expiresAt(Instant.now().plusSeconds(approvalTtlSeconds))   // how long a human has to approve
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        action = actionRepo.save(action);
        ledger.recordTransition(req.incidentId(), actionId, null, initialState, actor, paramJson);
        meters.counter("orion.remediation.actions", "state", initialState.name()).increment();

        if (initialState == RemediationState.AUTO_APPROVED) {
            dispatchAction(action, "AUTO_APPROVAL_ENGINE");
        } else {
            eventPublisher.publishEvent(new ActionStatusEvent(
                    actionId, req.incidentId(), req.serviceName(), req.actionType(), initialState, actor, eval.reason(), diffJson));
        }

        return action;
    }

    @Transactional
    public RemediationActionEntity approve(String actionId, String approver) {
        RemediationActionEntity action = actionRepo.findByIdForUpdate(actionId)
                .orElseThrow(() -> new NoSuchElementException("Action not found: " + actionId));

        if (action.getState() != RemediationState.PROPOSED) {
            throw new IllegalStateException("Action " + actionId + " cannot be approved in state " + action.getState());
        }
        if (action.getExpiresAt() != null && action.getExpiresAt().isBefore(Instant.now())) {
            throw new IllegalStateException("Proposal " + actionId + " expired at " + action.getExpiresAt() + "; request a fresh proposal");
        }

        RemediationState from = action.getState();
        action.setState(RemediationState.APPROVED);
        action.setDecidedBy(approver);
        action.setUpdatedAt(Instant.now());
        actionRepo.save(action);

        ledger.recordTransition(action.getIncidentId(), actionId, from, RemediationState.APPROVED, approver, action.getParams());
        dispatchAction(action, approver);

        return action;
    }

    @Transactional
    public RemediationActionEntity reject(String actionId, String rejecter, String reason) {
        RemediationActionEntity action = actionRepo.findByIdForUpdate(actionId)
                .orElseThrow(() -> new NoSuchElementException("Action not found: " + actionId));

        if (action.getState() != RemediationState.PROPOSED) {
            throw new IllegalStateException("Action " + actionId + " cannot be rejected in state " + action.getState());
        }

        RemediationState from = action.getState();
        action.setState(RemediationState.REJECTED);
        action.setDecidedBy(rejecter);
        action.setUpdatedAt(Instant.now());
        actionRepo.save(action);

        ledger.recordTransition(action.getIncidentId(), actionId, from, RemediationState.REJECTED, rejecter, reason);

        eventPublisher.publishEvent(new ActionStatusEvent(
                actionId, action.getIncidentId(), action.getTarget(), action.getActionType(),
                RemediationState.REJECTED, rejecter, reason, action.getDiff()));

        return action;
    }

    @Transactional
    public RemediationActionEntity recordResult(String actionId, String status, Map<String, Object> resultPayload) {
        RemediationActionEntity action = actionRepo.findByIdForUpdate(actionId)
                .orElseThrow(() -> new NoSuchElementException("Action not found: " + actionId));

        RemediationState from = action.getState();
        RemediationState target = "SUCCESS".equalsIgnoreCase(status) ? RemediationState.EXECUTED : RemediationState.FAILED;
        if (from == target) return action;   // idempotent callback
        if (from != RemediationState.DISPATCHED) {
            throw new IllegalStateException("Action " + actionId + " is " + from + "; result ignored");
        }
        action.setState(target);
        action.setUpdatedAt(Instant.now());
        actionRepo.save(action);

        meters.counter("orion.remediation.actions", "state", target.name()).increment();
        String resultJson = toJson(resultPayload);
        ledger.recordTransition(action.getIncidentId(), actionId, from, target, "LAMBDA_HANDLER", resultJson);

        eventPublisher.publishEvent(new ActionStatusEvent(
                actionId, action.getIncidentId(), action.getTarget(), action.getActionType(),
                target, "LAMBDA_HANDLER", status, action.getDiff()));

        return action;
    }

    private void dispatchAction(RemediationActionEntity action, String actor) {
        RemediationState from = action.getState();
        action.setState(RemediationState.DISPATCHED);
        action.setUpdatedAt(Instant.now());
        actionRepo.save(action);

        ledger.recordTransition(action.getIncidentId(), action.getId(), from, RemediationState.DISPATCHED, actor, action.getParams());

        long nowSec = Instant.now().getEpochSecond();
        long expSec = nowSec + actionValiditySeconds;   // execution window starts at dispatch, not at proposal

        Map<String, Object> params = fromJson(action.getParams());
        eventPublisher.publishEvent(new ActionDispatchedEvent(
                action.getId(),
                action.getIncidentId(),
                action.getTarget(),
                action.getActionType(),
                params,
                action.getDiff(),
                nowSec,
                expSec
        ));
    }

    /** Closes proposals nobody approved in time and dispatched actions that never reported back. */
    @Scheduled(fixedDelayString = "${orion.remediation.reaper-interval-ms:30000}")
    public void reapStaleActions() {
        Instant now = Instant.now();
        for (var a : actionRepo.findByStateAndExpiresAtBefore(RemediationState.PROPOSED, now)) {
            closeStale(a.getId(), RemediationState.PROPOSED, RemediationState.SUPERSEDED, "approval window expired");
        }
        for (var a : actionRepo.findByStateAndUpdatedAtBefore(RemediationState.DISPATCHED, now.minusSeconds(dispatchTimeoutSeconds))) {
            closeStale(a.getId(), RemediationState.DISPATCHED, RemediationState.FAILED, "no execution result received");
        }
    }

    private void closeStale(String id, RemediationState expected, RemediationState to, String reason) {
        try {
            tx.executeWithoutResult(s -> {
                RemediationActionEntity a = actionRepo.findByIdForUpdate(id).orElse(null);
                if (a == null || a.getState() != expected) return;   // another replica or a callback got there first
                a.setState(to);
                a.setUpdatedAt(Instant.now());
                actionRepo.save(a);
                ledger.recordTransition(a.getIncidentId(), id, expected, to, "SYSTEM", toJson(Map.of("reason", reason)));
                meters.counter("orion.remediation.actions", "state", to.name()).increment();
                eventPublisher.publishEvent(new ActionStatusEvent(id, a.getIncidentId(), a.getTarget(),
                        a.getActionType(), to, "SYSTEM", reason, a.getDiff()));
            });
        } catch (Exception e) {
            log.warn("Could not close stale action {}: {}", id, e.getMessage());
        }
    }

    private String toJson(Object obj) {
        try { return mapper.writeValueAsString(obj); }
        catch (JsonProcessingException e) { return "{}"; }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromJson(String json) {
        try { return mapper.readValue(json, Map.class); }
        catch (Exception e) { return Map.of(); }
    }
}
