package com.orion.ingestion.findings.entity;

import com.orion.ingestion.findings.enums.*;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "findings")
@Getter
@Setter
@NoArgsConstructor
public class FindingEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(nullable = false, unique = true, length = 64) private String fingerprint;
    @Column(nullable = false, length = 16) private String source;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 40) private FindingType type;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private FindingSeverity severity;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private FindingStatus status;
    @Column(nullable = false, length = 200) private String service;
    @Column(nullable = false, columnDefinition = "TEXT") private String resource;
    @Column(nullable = false, length = 300) private String title;
    @Column(nullable = false, columnDefinition = "TEXT") private String summary;
    @Column(nullable = false, columnDefinition = "TEXT") private String evidence = "{}";
    @Column(name = "sample_trace_ids", nullable = false, columnDefinition = "TEXT") private String sampleTraceIds = "";
    @Column(nullable = false) private long occurrences;
    @Column(name = "total_impact_ms", nullable = false) private double totalImpactMs;
    @Column(name = "max_impact_ms", nullable = false) private double maxImpactMs;
    @Column(name = "first_seen", nullable = false) private Instant firstSeen;
    @Column(name = "last_seen", nullable = false) private Instant lastSeen;
    @Column(name = "updated_by", length = 100) private String updatedBy;
    @Column(name = "fix_action_id", length = 40) private String fixActionId;
}
