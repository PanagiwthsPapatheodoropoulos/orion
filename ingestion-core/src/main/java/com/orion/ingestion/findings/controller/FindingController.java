package com.orion.ingestion.findings.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.auth.ServiceAccess;
import com.orion.ingestion.findings.dto.FindingDto;
import com.orion.ingestion.findings.enums.FindingStatus;
import com.orion.ingestion.findings.service.FindingService;
import com.orion.ingestion.findings.service.FullReportService;
import com.orion.ingestion.project.service.ProjectService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.ArrayList;

@Tag(name = "Findings", description = "Dynamic findings (performance, silent bugs, infrastructure) with generated fix suggestions")
@RestController
@RequestMapping("/api/findings")
@RequiredArgsConstructor
public class FindingController {

    private static final Set<FindingStatus> SETTABLE =
            Set.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED, FindingStatus.RESOLVED, FindingStatus.IGNORED);

    private final FindingService service;
    private final FullReportService fullReport;
    private final ProjectService projectService;
    private final ServiceAccess access;

    @Operation(summary = "List findings (default: OPEN). Suggestions are only included in the detail call.")
    @GetMapping
    public List<FindingDto> list(@RequestParam(defaultValue = "OPEN") List<FindingStatus> status,
                                 @RequestParam(name = "service", required = false) String serviceName,
                                 @RequestParam(defaultValue = "200") int limit) {
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        if (allowed != null && serviceName != null && !allowed.contains(serviceName)) {
            return List.of();
        }
        List<FindingDto> out = service.list(status, serviceName, limit);
        if (allowed == null) return out;
        return out.stream().filter(f -> allowed.contains(f.service())).toList();
    }

    @Operation(summary = "Markdown report of the open findings with fix suggestions")
    @GetMapping("/report")
    public Map<String, String> report(@RequestParam(defaultValue = "25") int limit) {
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        if (allowed != null) {
            if (allowed.isEmpty()) return Map.of("markdown", "# ORION open findings\n\nNo open findings for your projects.\n");
            Object md = fullReport.build(false, 100_000, new ArrayList<>(allowed), false, true).get("markdown");
            return Map.of("markdown", String.valueOf(md));
        }
        return Map.of("markdown", service.report(limit));
    }

    @Operation(summary = "Everything ORION knows (findings, incidents, topology, thresholds) as one markdown document for an AI assistant")
    @GetMapping("/report/full")
    public Map<String, Object> fullReport(@RequestParam(defaultValue = "false") boolean closed,
                                          @RequestParam(defaultValue = "200000") int maxChars,
                                          @RequestParam(required = false) List<String> services,
                                          @RequestParam(defaultValue = "true") boolean prefix) {
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        if (allowed != null) {
            List<String> effective = (services == null || services.isEmpty())
                    ? new ArrayList<>(allowed)
                    : services.stream().filter(allowed::contains).toList();
            if (effective.isEmpty()) {
                return Map.of("markdown", "# ORION full report\n\nNo findings.\n", "findings", 0, "truncated", false);
            }
            return fullReport.build(closed, maxChars, effective, false, true);
        }
        return fullReport.build(closed, maxChars, services, prefix);
    }

    @Operation(summary = "Open findings that point at a source location (for IDE extensions)")
    @GetMapping("/locations")
    public List<Map<String, Object>> locations(@RequestParam(defaultValue = "300") int limit) {
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        List<Map<String, Object>> out = service.locations(limit);
        if (allowed == null) return out;
        return out.stream().filter(m -> allowed.contains(String.valueOf(m.getOrDefault("service", "")))).toList();
    }

    @Operation(summary = "Finding detail including generated fix suggestions")
    @GetMapping("/{id}")
    public FindingDto get(@PathVariable Long id) {
        FindingDto dto = service.get(id);
        Set<String> allowed = projectService.allowedServicesForCurrentUser();
        if (allowed != null && !allowed.contains(dto.service())) {
            throw new AccessDeniedException("Finding belongs to a service outside your projects");
        }
        return dto;
    }

    @Operation(summary = "Acknowledge / resolve / ignore / re-open a finding")
    @PostMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public FindingDto setStatus(@PathVariable Long id, @RequestBody Map<String, String> body, Principal principal) {
        access.require(service.serviceOf(id));
        FindingStatus st = FindingStatus.valueOf(String.valueOf(body.getOrDefault("status", "")).trim().toUpperCase());
        if (!SETTABLE.contains(st)) throw new IllegalArgumentException("Status not allowed: " + st);
        FindingDto updated = service.setStatus(id, st, principal != null ? principal.getName() : "operator");
        service.announce("status");   // other tabs and users see it without a refresh
        return updated;
    }

    @Operation(summary = "Start fresh: close the given container-level findings (crash loops, log errors, memory...) left over from an earlier session")
    @PostMapping("/reset-runtime")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public Map<String, Object> resetRuntime(@RequestBody Map<String, Object> body, Principal principal) {
        Object raw = body.get("ids");
        if (!(raw instanceof List<?> l) || l.isEmpty() || l.size() > 500) {
            throw new IllegalArgumentException("ids: a list of 1 to 500 finding ids is required");
        }
        List<Long> ids = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof Number n)) throw new IllegalArgumentException("ids must be numbers");
            ids.add(n.longValue());
        }
        Set<String> mine = access.allowed();
        if (mine != null) ids = service.idsInServices(ids, mine);   // never close another tenant's findings
        if (ids.isEmpty()) return Map.of("closed", 0);
        return Map.of("closed", service.resolveRuntime(ids, principal != null ? principal.getName() : "operator"));
    }

    @Operation(summary = "Send an automatable fix through the Remediation Gate (policy check, ledger, approval)")
    @PostMapping("/{id}/fix/{suggestionId}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public Map<String, Object> applyFix(@PathVariable Long id, @PathVariable String suggestionId, Principal principal) {
        access.require(service.serviceOf(id));
        Map<String, Object> result = service.applyFix(id, suggestionId, principal != null ? principal.getName() : "operator");
        service.announce("fix");
        return result;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<?> notFound(NoSuchElementException e) {
        return ResponseEntity.status(404).body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<?> forbidden(SecurityException e) {
        return ResponseEntity.status(403).body(Map.of("error", String.valueOf(e.getMessage())));
    }
}
