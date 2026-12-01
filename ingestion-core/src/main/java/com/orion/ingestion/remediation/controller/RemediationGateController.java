package com.orion.ingestion.remediation.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.ServiceAccess;
import com.orion.ingestion.remediation.entity.RemediationActionEntity;
import com.orion.ingestion.remediation.repository.RemediationActionRepository;
import com.orion.ingestion.remediation.service.RemediationLedger;
import com.orion.ingestion.remediation.service.RemediationService;
import com.orion.ingestion.remediation.dto.LedgerEntry;
import com.orion.ingestion.remediation.dto.ProposeActionRequest;
import com.orion.ingestion.remediation.dto.ProposeRequest;
import com.orion.ingestion.remediation.dto.RejectActionRequest;
import com.orion.ingestion.remediation.dto.RemediationResultRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import com.orion.ingestion.auth.InternalSecretVerifier;
import org.springframework.security.access.AccessDeniedException;
import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.config.PolicyProperties;
import com.orion.ingestion.config.RuntimeSettings;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

@Tag(name = "Remediation Gate", description = "Autonomous & Human-in-the-Loop Remediation Gate with Hash-Chained Audit Ledger")
@RestController
@RequestMapping("/api/remediation")
@RequiredArgsConstructor
public class RemediationGateController {

    private final RemediationService remediationService;
    private final RemediationActionRepository actionRepo;
    private final RemediationLedger ledger;
    private final RuntimeSettings settings;
    private final AnomalyProperties anomalyProps;

    private final InternalSecretVerifier internalSecret;
    private final ServiceAccess access;

    /** Admins see everything. Others see an incident's actions/ledger only when every action targets their own services. */
    private boolean visibleIncident(String incidentId) {
        Set<String> allowed = access.allowed();
        if (allowed == null) return true;
        var actions = actionRepo.findByIncidentIdOrderByCreatedAtDesc(incidentId);
        return !actions.isEmpty() && actions.stream().allMatch(a -> allowed.contains(a.getTarget().toLowerCase(Locale.ROOT)));
    }

    private void requireOwnAction(String actionId) {
        var a = actionRepo.findById(actionId).orElseThrow(() -> new NoSuchElementException("Action not found: " + actionId));
        if (!access.permits(a.getTarget())) throw new AccessDeniedException("Action targets a service outside your projects");
    }

    @Operation(summary = "Propose a remediation action (Internal API called by RCA Worker)")
    @PostMapping("/internal/propose")
    public ResponseEntity<?> proposeInternal(@RequestBody @Valid ProposeActionRequest dto, HttpServletRequest request) {
        if (!internalSecret.matches(request.getHeader("X-Orion-Internal-Secret"))) {
            return ResponseEntity.status(403).body(Map.of("error", "invalid internal secret"));
        }
        var req = new ProposeRequest(dto.incident_id(), dto.service_name(), dto.action_type(), dto.parameters());
        RemediationActionEntity action = remediationService.propose(req, "RCA_WORKER");
        return ResponseEntity.ok(action);
    }

    @Operation(summary = "Approve proposed remediation action (Requires ADMIN or OPERATOR)")
    @PostMapping("/{actionId}/approve")
    @PreAuthorize("hasAnyRole('ADMIN', 'OPERATOR')")
    @Auditable
    public ResponseEntity<?> approve(@PathVariable String actionId, Principal principal) {
        requireOwnAction(actionId);
        String approver = principal != null ? principal.getName() : "operator";
        RemediationActionEntity action = remediationService.approve(actionId, approver);
        return ResponseEntity.ok(action);
    }

    @Operation(summary = "Reject proposed remediation action (Requires ADMIN or OPERATOR)")
    @PostMapping("/{actionId}/reject")
    @PreAuthorize("hasAnyRole('ADMIN', 'OPERATOR')")
    @Auditable
    public ResponseEntity<?> reject(@PathVariable String actionId, @RequestBody(required = false) RejectActionRequest dto, Principal principal) {
        requireOwnAction(actionId);
        String rejecter = principal != null ? principal.getName() : "operator";
        String reason = dto != null && dto.reason() != null ? dto.reason() : "Rejected by operator";
        RemediationActionEntity action = remediationService.reject(actionId, rejecter, reason);
        return ResponseEntity.ok(action);
    }

    @Operation(summary = "Record action result callback (Internal webhook called by execution Lambda)")
    @PostMapping(value = {"/internal/{actionId}/result", "/internal/result"})
    public ResponseEntity<?> recordResult(
            @PathVariable(name = "actionId", required = false) String pathActionId,
            @RequestBody @Valid RemediationResultRequest dto,
            HttpServletRequest request) {
        if (!internalSecret.matches(request.getHeader("X-Orion-Internal-Secret"))) {
            return ResponseEntity.status(403).body(Map.of("error", "invalid internal secret"));
        }
        String actionId = pathActionId != null && !pathActionId.isBlank() ? pathActionId : dto.action_id();
        RemediationActionEntity action = remediationService.recordResult(actionId, dto.status(), dto.result());
        return ResponseEntity.ok(action);
    }

    @Operation(summary = "Get cryptographic audit ledger timeline for an incident")
    @GetMapping("/ledger/{incidentId}")
    public ResponseEntity<List<LedgerEntry>> getLedgerTimeline(@PathVariable String incidentId) {
        return ResponseEntity.ok(visibleIncident(incidentId) ? ledger.getTimeline(incidentId) : List.<LedgerEntry>of());
    }

    @Operation(summary = "Cryptographically verify hash-chain integrity of an incident's ledger")
    @GetMapping("/ledger/{incidentId}/verify")
    public ResponseEntity<?> verifyLedger(@PathVariable String incidentId) {
        if (!visibleIncident(incidentId)) return ResponseEntity.status(404).body(Map.of("error", "incident not found"));
        boolean valid = ledger.verifyChain(incidentId);
        return ResponseEntity.ok(Map.of(
                "incident_id", incidentId,
                "verified", valid,
                "status", valid ? "INTEGRITY_VERIFIED" : "TAMPERING_DETECTED"
        ));
    }

    @Operation(summary = "List remediation actions of one incident (used by the incident console)")
    @GetMapping("/incident/{incidentId}")
    public ResponseEntity<?> incidentActions(@PathVariable String incidentId) {
        if (!visibleIncident(incidentId)) return ResponseEntity.ok(List.of());
        return ResponseEntity.ok(actionRepo.findByIncidentIdOrderByCreatedAtDesc(incidentId));
    }

    @Operation(summary = "Ledger timeline + chain validity for one incident")
    @GetMapping("/incident/{incidentId}/timeline")
    public ResponseEntity<?> incidentTimeline(@PathVariable String incidentId) {
        List<LedgerEntry> entries = visibleIncident(incidentId) ? ledger.getTimeline(incidentId) : List.<LedgerEntry>of();
        return ResponseEntity.ok(Map.of(
                "incident_id", incidentId,
                "chain_valid", ledger.verifyChain(entries),
                "entry_count", entries.size(),
                "entries", entries));
    }

    @Operation(summary = "Active remediation policy (read-only)")
    @GetMapping("/policy")
    public ResponseEntity<PolicyProperties> policy() {
        return ResponseEntity.ok(settings.policy());
    }

    @Operation(summary = "Live autonomy switch for the RCA worker (internal)")
    @GetMapping("/internal/policy")
    public ResponseEntity<?> internalPolicy(HttpServletRequest request) {
        if (!internalSecret.matches(request.getHeader("X-Orion-Internal-Secret"))) {
            return ResponseEntity.status(403).body(Map.of("error", "invalid internal secret"));
        }
        var p = settings.policy();
        return ResponseEntity.ok(Map.of("enabled", p.enabled(),
                "maxMemoryLimitMb", p.maxMemoryLimitMb(),
                "maxMemoryIncreasePercent", p.maxMemoryIncreasePercent(),
                "anomalyMinSamples", settings.integer("anomaly.minSamples", (int) anomalyProps.minSamples())));
    }

    @Operation(summary = "List all remediation actions (optionally filtered by incident)")
    @GetMapping("/actions")
    public ResponseEntity<?> listActions(@RequestParam(required = false) String incidentId,
                                         @RequestParam(defaultValue = "100") int limit) {
        if (incidentId != null && !incidentId.isBlank()) {
            return ResponseEntity.ok(visibleIncident(incidentId)
                    ? actionRepo.findByIncidentIdOrderByCreatedAtDesc(incidentId) : List.of());
        }
        var page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        var rows = actionRepo.findAll(page).getContent();
        Set<String> allowed = access.allowed();
        return ResponseEntity.ok(allowed == null ? rows
                : rows.stream().filter(a -> allowed.contains(a.getTarget().toLowerCase(Locale.ROOT))).toList());
    }
}
