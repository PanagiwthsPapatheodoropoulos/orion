package com.orion.ingestion.audit.controller;

import com.orion.ingestion.audit.dto.AuditLogDto;
import com.orion.ingestion.audit.mapper.AuditLogMapper;
import com.orion.ingestion.audit.repository.AuditLogRepository;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "Audit", description = "Who did what (admin only)")
@RestController
@RequestMapping("/api/admin/audit")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AuditController {

    private final AuditLogRepository repo;
    private final AuditLogMapper mapper;

    @GetMapping
    public List<AuditLogDto> recent(@RequestParam(defaultValue = "50") int limit) {
        var page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)), Sort.by(Sort.Direction.DESC, "timestamp"));
        return repo.findAll(page).stream().map(mapper::toDto).toList();
    }
}
