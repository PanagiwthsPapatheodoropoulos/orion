package com.orion.ingestion.remediation.entity;

import com.orion.ingestion.remediation.enums.RemediationActionType;
import com.orion.ingestion.remediation.enums.RemediationState;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "remediation_actions")
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class RemediationActionEntity {

    @Id
    @Column(name = "id", length = 40)
    private String id; // VARCHAR(40), e.g. "act-xxxxxxxx"

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L; // Optimistic locking for multi-replica concurrency control

    @Column(name = "incident_id", nullable = false, length = 64)
    private String incidentId;

    @Column(name = "target", nullable = false, columnDefinition = "TEXT")
    private String target;

    @Enumerated(EnumType.STRING)
    @Column(name = "action_type", nullable = false, length = 40)
    private RemediationActionType actionType;

    @Column(name = "params", columnDefinition = "TEXT", nullable = false)
    @Builder.Default
    private String params = "{}";

    @Column(name = "diff", columnDefinition = "TEXT", nullable = false)
    @Builder.Default
    private String diff = "[]"; // JSON: [{field, before, after}]

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 24)
    private RemediationState state;

    @Column(name = "policy_decision", nullable = false, length = 20)
    private String policyDecision;

    @Column(name = "policy_reasons", columnDefinition = "TEXT", nullable = false)
    @Builder.Default
    private String policyReasons = "[]";

    @Column(name = "proposed_by", nullable = false, length = 100)
    private String proposedBy;

    @Column(name = "decided_by", length = 100)
    private String decidedBy;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();
}
