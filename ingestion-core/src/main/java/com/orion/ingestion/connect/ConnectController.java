package com.orion.ingestion.connect;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.connect.ConnectDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;

@Tag(name = "Connect", description = "Connect local applications to ORION telemetry from the UI (admin only)")
@RestController
@RequestMapping("/api/connect")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class ConnectController {

    private final ConnectService service;

    @GetMapping("/config")
    public Map<String, Object> config() {
        return service.config();
    }

    @PostMapping("/scan")
    public ScanResponse scan(@RequestBody ScanRequest req) throws IOException {
        return service.scan(req.path());
    }

    @PostMapping("/apply")
    @Auditable
    public ApplyResponse apply(@RequestBody ApplyRequest req) throws IOException {
        return service.apply(req);
    }

    @PostMapping("/local-setup")
    @Auditable
    public LocalSetupResponse localSetup() {
        return service.localSetup();
    }

    @GetMapping("/browse")
    public BrowseResponse browse(@RequestParam(defaultValue = "") String path) throws IOException {
        return service.browse(path);
    }

    @PostMapping("/forget/{projectId}")
    @Auditable
    public Map<String, Object> forget(@PathVariable Long projectId) {
        return service.forgetProject(projectId);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> io(IOException e) {
        return ResponseEntity.status(500).body(Map.of("error", "File operation failed: " + e.getMessage()));
    }
}
