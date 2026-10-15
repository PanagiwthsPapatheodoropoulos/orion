package com.orion.ingestion.fixes;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.fixes.FixDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.security.Principal;
import java.util.List;
import java.util.Map;

@Tag(name = "Fixes", description = "Locate the code behind a finding, generate a patch and apply it to the connected project")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class FixController {

    private final PatchService patches;

    @GetMapping("/fixes/config")
    public FixConfig config() {
        return patches.config();
    }

    @GetMapping("/findings/{id}/source")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public SourceContext source(@PathVariable Long id) {
        return patches.source(id);
    }

    /** body: {"mode": "auto" | "ai"}. "auto" is deterministic only and never contacts an external service. */
    @PostMapping("/findings/{id}/patch")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Auditable
    public PatchProposal propose(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body, Principal principal) {
        String mode = body == null ? "auto" : body.getOrDefault("mode", "auto");
        return patches.propose(id, mode, principal != null ? principal.getName() : "operator");
    }

    @PostMapping("/fixes/{proposalId}/apply")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public ApplyResult apply(@PathVariable String proposalId, Principal principal) throws IOException {
        return patches.apply(proposalId, principal != null ? principal.getName() : "admin");
    }

    @PostMapping("/fixes/{proposalId}/revert")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public Map<String, List<String>> revert(@PathVariable String proposalId, Principal principal) throws IOException {
        return Map.of("restored", patches.revert(proposalId, principal != null ? principal.getName() : "admin"));
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> io(IOException e) {
        return ResponseEntity.status(500).body(Map.of("error", "File operation failed: " + e.getMessage()));
    }
}
