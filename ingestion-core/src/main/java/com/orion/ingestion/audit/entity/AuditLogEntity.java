package com.orion.ingestion.audit.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Table(name = "audit_logs")
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AuditLogEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100) private String principal;
    @Column(nullable = false, length = 100) private String action;
    @Column(nullable = false, length = 200) private String targetResource;
    @Column(nullable = false, length = 500) private String result;
    @Column(nullable = false, length = 50) private String clientIp;
    @Column(nullable = false) private Instant timestamp;

    public static AuditLogEntity of(String principal, String action, String targetResource, String result, String clientIp) {
        return new AuditLogEntity(null, principal, action, targetResource, result, clientIp, Instant.now());
    }
}
