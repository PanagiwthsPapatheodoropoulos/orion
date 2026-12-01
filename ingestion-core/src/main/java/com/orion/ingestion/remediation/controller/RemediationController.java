package com.orion.ingestion.remediation.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.ServiceAccess;
import com.orion.ingestion.remediation.service.RemediationService;
import com.orion.ingestion.remediation.dto.ProposeRequest;
import com.orion.ingestion.remediation.entity.RemediationActionEntity;
import com.orion.ingestion.remediation.enums.RemediationActionType;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.orion.ingestion.remediation.service.RemediationAllowlist;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.HashMap;

@Tag(name = "Remediation", description = "Manual and automated incident remediation action dispatchers")
@RestController
@RequestMapping("/api/incidents")
@RequiredArgsConstructor
public class RemediationController {

    private final RemediationService remediationService;
    private final DynamoDbClient dynamoDbClient;

    @Value("${orion.aws.incidents-table-name:ActiveIncidents}")
    private String tableName;

    private final RemediationAllowlist allowlist;
    private final ServiceAccess access;

    @Operation(summary = "Trigger remediation action for an open incident against verified target service")
    @ApiResponse(responseCode = "202", description = "Remediation action proposed to Remediation Gate")
    @ApiResponse(responseCode = "403", description = "Target service not in monitored allowlist or blocked by policy")
    @ApiResponse(responseCode = "404", description = "Incident not found in DynamoDB")
    @PostMapping("/{incidentId}/remediate")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public ResponseEntity<?> remediate(
            @Parameter(description = "Incident identifier", example = "inc-a1b2c3d4")
            @PathVariable String incidentId,
            Principal principal) {
        if (!incidentId.matches("[A-Za-z0-9_-]{1,64}")) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid incident id format"));
        }
        var item = dynamoDbClient.getItem(b -> b.tableName(tableName)
                .key(Map.of("incident_id", AttributeValue.fromS(incidentId)))).item();
        if (item == null || item.isEmpty() || item.get("root_cause_service") == null) {
            return ResponseEntity.status(404).body(Map.of("error", "incident not found"));
        }
        if (!ServiceAccess.incidentVisible(item, access.allowed())) {
            return ResponseEntity.status(404).body(Map.of("error", "incident not found"));
        }
        String target = item.get("root_cause_service").s();

        if (!allowlist.permits(target)) {
            return ResponseEntity.status(403).body(Map.of("error", "target not in monitored-services allowlist", "target", target));
        }

        var rec = item.get("recommended_action");
        String actionName = (rec != null && rec.hasM() && rec.m().get("action") != null)
                ? rec.m().get("action").s() : "RESTART_CONTAINER";
        if ("NO_ACTION".equalsIgnoreCase(actionName)) {
            return ResponseEntity.status(409).body(Map.of("error", "RCA recommended no automated action for this incident"));
        }
        Map<String, Object> params = new HashMap<>();
        if (rec != null && rec.hasM() && rec.m().get("parameters") != null && rec.m().get("parameters").hasM()) {
            rec.m().get("parameters").m().forEach((k, v) -> {
                if (v.s() != null) params.put(k, v.s());
                else if (v.n() != null) params.put(k, new BigDecimal(v.n()));
            });
        }
        if (params.isEmpty()) params.put("container_id", target);
        var proposeReq = new ProposeRequest(incidentId, target, RemediationActionType.fromString(actionName), params);
        var action = remediationService.propose(proposeReq, "MANUAL:" + (principal != null ? principal.getName() : "operator"));

        return ResponseEntity.accepted().body(Map.of(
                "actionId", action.getId(),
                "incidentId", incidentId,
                "target", target,
                "state", action.getState().name(),
                "policyDecision", action.getPolicyDecision(),
                "policyReasons", action.getPolicyReasons()));
    }
}
