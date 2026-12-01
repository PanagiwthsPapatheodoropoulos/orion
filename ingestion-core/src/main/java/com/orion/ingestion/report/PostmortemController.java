package com.orion.ingestion.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.orion.ingestion.auth.ServiceAccess;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

@Tag(name = "Reports", description = "Reliability reports built from the incident lakehouse")
@RestController
@RequestMapping("/api/reports")
@RequiredArgsConstructor
public class PostmortemController {

    private final ObjectMapper mapper;
    private final ServiceAccess access;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Value("${orion.rca.base-url:http://rca-worker:8000}") private String rcaBase;
    @Value("${orion.rca.report-timeout-seconds:20}") private int timeoutSeconds;
    @Value("${orion.internal.shared-secret}") private String internalSecret;

    /** Top root-cause services over the last N days (DuckDB over the S3 lakehouse, served by the RCA worker). */
    @GetMapping("/postmortem")
    public ResponseEntity<String> postmortem(@RequestParam(defaultValue = "30") int days,
                                             @RequestParam(defaultValue = "10") int limit) {
        int d = Math.max(1, Math.min(days, 365));
        int l = Math.max(1, Math.min(limit, 100));
        URI uri = URI.create(rcaBase.replaceAll("/+$", "") + "/api/postmortem/summary?days=" + d + "&limit=" + l);
        try {
            HttpResponse<String> res = http.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(timeoutSeconds))
                            .header("X-Orion-Internal-Secret", internalSecret).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "RCA worker answered HTTP " + res.statusCode());
            }
            String body = res.body();
            Set<String> allowed = access.allowed();
            if (allowed != null) {   // the lakehouse is global: a tenant only gets rows about its own services
                JsonNode rows = mapper.readTree(body);
                ArrayNode kept = mapper.createArrayNode();
                for (JsonNode r : rows) {
                    if (allowed.contains(r.path("root_cause_service").asText("").toLowerCase(Locale.ROOT))) kept.add(r);
                }
                body = mapper.writeValueAsString(kept);
            }
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "RCA worker unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "interrupted");
        }
    }
}
