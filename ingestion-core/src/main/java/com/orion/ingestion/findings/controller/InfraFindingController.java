package com.orion.ingestion.findings.controller;

import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.dto.InfraFindingRequest;
import com.orion.ingestion.findings.service.FindingAggregator;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/internal/findings")
public class InfraFindingController {

    private final FindingAggregator aggregator;
    private final String sharedSecret;
    private final com.orion.ingestion.project.repository.ProjectRepository projects;

    public InfraFindingController(FindingAggregator aggregator,
                                  @Value("${orion.internal.shared-secret}") String sharedSecret,
                                  com.orion.ingestion.project.repository.ProjectRepository projects) {
        this.aggregator = aggregator;
        this.sharedSecret = sharedSecret;
        this.projects = projects;
    }

    @PostMapping("/infra")
    public ResponseEntity<?> ingest(@RequestHeader(value = "X-Orion-Internal-Secret", required = false) String token,
                                    @Valid @RequestBody InfraFindingRequest req) {
        if (token == null || !MessageDigest.isEqual(sharedSecret.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403).body(Map.of("error", "invalid internal secret"));
        }
        if (!req.type().isInfra()) {
            return ResponseEntity.unprocessableEntity().body(Map.of("error", req.type() + " is not an infrastructure finding type"));
        }
        Map<String, Object> ev = sanitize(req.evidence());
        // a stack trace in the logs becomes "File.java:42 (pkg.Class.method)": the source locator, fix brief and VS Code reuse it
        Object stack = req.evidence() == null ? null : req.evidence().get("logStack");
        String loc = stack == null ? null : Normalizers.appFrame(String.valueOf(stack));
        if (loc != null) ev.put("codeLocation", loc);
        aggregator.record(List.of(new Detection(req.type(), cut(req.service(), 200), cut(req.resource(), 500),
                req.severity(), cut(req.title(), 300), req.summary(), ev, null, 0)));
        return ResponseEntity.accepted().build();
    }

    /** Compose project names registered through Connect: the infra detector only watches these. */
    @GetMapping("/monitored-projects")
    public ResponseEntity<?> monitoredProjects(@RequestHeader(value = "X-Orion-Internal-Secret", required = false) String token) {
        if (token == null || !MessageDigest.isEqual(sharedSecret.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403).body(Map.of("error", "invalid internal secret"));
        }
        return ResponseEntity.ok(projects.findAll().stream().map(p -> p.getName()).toList());
    }

    /** Defence in depth: the detector already masks secrets, we mask again and bound the size. */
    private static Map<String, Object> sanitize(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (in == null) return out;
        for (Map.Entry<String, Object> e : in.entrySet()) {
            if (out.size() >= 30 || e.getValue() == null) continue;
            Object v = e.getValue();
            out.put(cut(e.getKey(), 60), (v instanceof Number || v instanceof Boolean) ? v : Normalizers.mask(String.valueOf(v), 1500));
        }
        return out;
    }

    private static String cut(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }
}
