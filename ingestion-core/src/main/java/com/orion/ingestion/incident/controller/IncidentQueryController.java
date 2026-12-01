package com.orion.ingestion.incident.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.ServiceAccess;
import com.orion.ingestion.incident.dto.ResolveIncidentResponse;
import com.orion.ingestion.incident.enums.IncidentStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.security.Principal;

@Tag(name = "Incidents", description = "Query active/resolved incidents and mark incidents as resolved")
@RestController
@RequestMapping("/api/incidents")
@RequiredArgsConstructor
public class IncidentQueryController {

    private final DynamoDbClient dynamoDbClient;
    private final StringRedisTemplate redis;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final ServiceAccess access;

    @Value("${orion.aws.incidents-table-name:ActiveIncidents}")
    private String tableName;

    @Value("${orion.api.incidents-max-page-size:200}")
    private int maxPageSize;

    @Operation(summary = "List incidents by status from DynamoDB GSI index")
    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(
            @Parameter(description = "Incident status filter", example = "OPEN")
            @RequestParam(defaultValue = "OPEN") IncidentStatus status,
            @Parameter(description = "Maximum records to return", example = "50")
            @RequestParam(defaultValue = "50") int limit) {
        var res = dynamoDbClient.query(QueryRequest.builder()
                .tableName(tableName)
                .indexName("status-created_at-index")
                .keyConditionExpression("#s = :s")
                .expressionAttributeNames(Map.of("#s", "status"))
                .expressionAttributeValues(Map.of(":s", AttributeValue.fromS(status.name())))
                .scanIndexForward(false)
                .limit(maxPageSize)   // the ownership filter runs after the query: fetch a full page, trim afterwards
                .build());
        var allowed = access.allowed();
        int cap = Math.max(1, Math.min(limit, maxPageSize));
        return ResponseEntity.ok(res.items().stream()
                .filter(i -> ServiceAccess.incidentVisible(i, allowed))
                .limit(cap).map(this::toPlainMap).collect(Collectors.toList()));
    }

    @PostMapping("/{incidentId}/resolve")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public ResponseEntity<?> resolve(@PathVariable String incidentId, Principal principal) {
        if (!incidentId.matches("[A-Za-z0-9_-]{1,64}")) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid incident id"));
        }
        var existing = dynamoDbClient.getItem(b -> b.tableName(tableName)
                .key(Map.of("incident_id", AttributeValue.fromS(incidentId)))).item();
        if (existing == null || existing.isEmpty() || !ServiceAccess.incidentVisible(existing, access.allowed())) {
            return ResponseEntity.status(404).body(Map.of("error", "incident not found"));
        }
        try {
            dynamoDbClient.updateItem(b -> b.tableName(tableName)
                    .key(Map.of("incident_id", AttributeValue.fromS(incidentId)))
                    .updateExpression("SET #s = :r, resolved_at = :t, resolved_by = :by")
                    .conditionExpression("attribute_exists(incident_id)")
                    .expressionAttributeNames(Map.of("#s", "status"))
                    .expressionAttributeValues(Map.of(
                            ":r", AttributeValue.fromS(IncidentStatus.RESOLVED.name()),
                            ":t", AttributeValue.fromS(Instant.now().toString()),
                            ":by", AttributeValue.fromS(principal != null ? principal.getName() : "operator"))));
            try {
                redis.convertAndSend("orion:events:findings",
                        mapper.writeValueAsString(Map.of("type", "INCIDENT_RESOLVED", "incident_id", incidentId)));
            } catch (Exception ignored) {
                // live push is best effort
            }
            return ResponseEntity.ok(new ResolveIncidentResponse(incidentId, IncidentStatus.RESOLVED));
        } catch (ConditionalCheckFailedException e) {
            return ResponseEntity.status(404).body(Map.of("error", "incident not found"));
        }
    }

    private Map<String, Object> toPlainMap(Map<String, AttributeValue> item) {
        Map<String, Object> result = new HashMap<>();
        item.forEach((k, v) -> result.put(k, convert(v)));
        return result;
    }

    private Object convert(AttributeValue v) {
        if (v == null || Boolean.TRUE.equals(v.nul())) return null;
        if (v.s() != null) return v.s();
        if (v.n() != null) return new BigDecimal(v.n());
        if (v.bool() != null) return v.bool();
        if (v.hasL()) return v.l().stream().map(this::convert).collect(Collectors.toList());
        if (v.hasM()) {
            Map<String, Object> nested = new HashMap<>();
            v.m().forEach((k, x) -> nested.put(k, convert(x)));
            return nested;
        }
        return null;
    }
}
