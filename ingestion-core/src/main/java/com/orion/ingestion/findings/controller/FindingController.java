package com.orion.ingestion.findings.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.findings.dto.FindingDto;
import com.orion.ingestion.findings.enums.FindingStatus;
import com.orion.ingestion.findings.service.FindingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

@Tag(name = "Findings", description = "Dynamic findings (performance, silent bugs, infrastructure) with generated fix suggestions")
@RestController
@RequestMapping("/api/findings")
@RequiredArgsConstructor
public class FindingController {

    private static final Set<FindingStatus> SETTABLE =
            Set.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED, FindingStatus.RESOLVED, FindingStatus.IGNORED);

    private final FindingService service;

    @Operation(summary = "List findings (default: OPEN). Suggestions are only included in the detail call.")
    @GetMapping
    public List<FindingDto> list(@RequestParam(defaultValue = "OPEN") List<FindingStatus> status,
                                 @RequestParam(name = "service", required = false) String serviceName,
                                 @RequestParam(defaultValue = "200") int limit) {
        return service.list(status, serviceName, limit);
    }

    @Operation(summary = "Markdown report of the open findings with fix suggestions")
    @GetMapping("/report")
    public Map<String, String> report(@RequestParam(defaultValue = "25") int limit) {
        return Map.of("markdown", service.report(limit));
    }

    @Operation(summary = "Open findings that point at a source location (for IDE extensions)")
    @GetMapping("/locations")
    public List<Map<String, Object>> locations(@RequestParam(defaultValue = "300") int limit) {
        return service.locations(limit);
    }

    @Operation(summary = "Finding detail including generated fix suggestions")
    @GetMapping("/{id}")
    public FindingDto get(@PathVariable Long id) {
        return service.get(id);
    }

    @Operation(summary = "Acknowledge / resolve / ignore / re-open a finding")
    @PostMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public FindingDto setStatus(@PathVariable Long id, @RequestBody Map<String, String> body, Principal principal) {
        FindingStatus st = FindingStatus.valueOf(String.valueOf(body.getOrDefault("status", "")).trim().toUpperCase());
        if (!SETTABLE.contains(st)) throw new IllegalArgumentException("Status not allowed: " + st);
        return service.setStatus(id, st, principal != null ? principal.getName() : "operator");
    }

    @Operation(summary = "Send an automatable fix through the Remediation Gate (policy check, ledger, approval)")
    @PostMapping("/{id}/fix/{suggestionId}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public Map<String, Object> applyFix(@PathVariable Long id, @PathVariable String suggestionId, Principal principal) {
        return service.applyFix(id, suggestionId, principal != null ? principal.getName() : "operator");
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
