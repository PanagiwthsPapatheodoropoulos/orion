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
import com.orion.ingestion.project.repository.ProjectRepository;

@Slf4j
@RestController
@RequestMapping("/api/internal/findings")
public class InfraFindingController {

    private final FindingAggregator aggregator;
    private final String sharedSecret;
    private final ProjectRepository projects;

    public InfraFindingController(FindingAggregator aggregator,
                                  @Value("${orion.internal.shared-secret}") String sharedSecret,
                                  ProjectRepository projects) {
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
        List<String> locs = stack == null ? List.of() : Normalizers.appFrames(String.valueOf(stack), 5);
        if (!locs.isEmpty()) {
            ev.put("codeLocation", locs.get(0));
            ev.put("codeLocations", locs);
        }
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
            boolean identifier = "containerId".equals(e.getKey()) || "composeProject".equals(e.getKey());
            out.put(cut(e.getKey(), 60), (v instanceof Number || v instanceof Boolean) ? v
                    : identifier ? cut(String.valueOf(v), 64)
                    : Normalizers.mask(String.valueOf(v), "logStack".equals(e.getKey()) ? 6000 : 1500));
        }
        return out;
    }

    private static String cut(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }
}
