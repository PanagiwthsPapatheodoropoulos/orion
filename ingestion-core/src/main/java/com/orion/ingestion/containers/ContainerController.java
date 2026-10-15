package com.orion.ingestion.containers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.audit.Auditable;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/** Authenticated, read-only, secret-masking view of container logs. The raw Docker API is never exposed to the browser. */
@Tag(name = "Containers", description = "Read-only container list and masked logs (operators and admins)")
@RestController
@RequestMapping("/api/containers")
@PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
@ConditionalOnProperty(name = "orion.docker.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ContainerController {

    private static final Pattern ID = Pattern.compile("^[a-f0-9]{12,64}$");
    private static final String PROJECT = "com.docker.compose.project";
    private static final String SERVICE = "com.docker.compose.service";

    private final DockerProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @GetMapping
    public List<Map<String, Object>> list() throws IOException {
        JsonNode arr = mapper.readTree(fetch("/containers/json?all=1"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode c : arr) {
            JsonNode labels = c.path("Labels");
            String project = labels.path(PROJECT).asText("");
            if (hidden(project)) continue;
            List<String> names = new ArrayList<>();
            c.path("Names").forEach(n -> names.add(n.asText()));
            Map<String, String> keep = new LinkedHashMap<>();
            if (!project.isEmpty()) keep.put(PROJECT, project);
            if (!labels.path(SERVICE).asText("").isEmpty()) keep.put(SERVICE, labels.path(SERVICE).asText());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("Id", c.path("Id").asText());
            row.put("Names", names);
            row.put("Image", c.path("Image").asText());
            row.put("State", c.path("State").asText());
            row.put("Status", c.path("Status").asText());
            row.put("Labels", keep);
            out.add(row);
        }
        return out;
    }

    private static final Pattern SINCE = Pattern.compile("^\\d{1,12}(\\.\\d{1,9})?$");

    /** First call: last {@code tail} lines. Next calls: pass the returned {@code cursor} as {@code since} to get only new lines. */
    @GetMapping("/{id}/logs")
    public Map<String, Object> logs(@PathVariable String id, @RequestParam(defaultValue = "100") int tail,
                                    @RequestParam(required = false) String since) throws IOException {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("invalid container id");
        boolean incremental = since != null && !since.isBlank();
        if (incremental && !SINCE.matcher(since).matches()) throw new IllegalArgumentException("invalid since");
        JsonNode info = mapper.readTree(fetch("/containers/" + id + "/json"));
        if (hidden(info.path("Config").path("Labels").path(PROJECT).asText(""))) {
            throw new SecurityException("container is not accessible");
        }
        boolean tty = info.path("Config").path("Tty").asBoolean(false);
        int n = Math.max(1, Math.min(tail, 1000));
        String window = incremental ? "since=" + since : "tail=" + n;
        String text = decode(fetchBytes("/containers/" + id + "/logs?stdout=1&stderr=1&timestamps=1&" + window), tty);

        List<String> raw = new ArrayList<>();
        String cursor = incremental ? since : null;
        for (String line : text.split("\\R")) {
            if (line.isEmpty()) continue;
            int sp = line.indexOf(' ');
            String msg = line;
            if (sp > 0) {
                try {
                    cursor = cursorAfter(Instant.parse(line.substring(0, sp)));
                    msg = line.substring(sp + 1);
                } catch (DateTimeParseException ignored) {
                    // no timestamp prefix: keep the whole line
                }
            }
            raw.add(msg);
        }
        if (raw.size() > 1000) raw = raw.subList(raw.size() - 1000, raw.size());   // mask only what is returned
        List<String> lines = new ArrayList<>(raw.size());
        for (String m : raw) {
            String masked = com.orion.ingestion.common.LogMasker.mask(m);
            lines.add(masked.length() > 2000 ? masked.substring(0, 2000) + "..." : masked);
        }
        return Map.of("lines", lines, "cursor", cursor != null ? cursor : cursorAfter(Instant.now()));
    }

    /** Docker's "since" is inclusive, so the cursor points 1 ns past the last line already delivered. */
    private static String cursorAfter(Instant t) {
        Instant next = t.plusNanos(1);
        return next.getEpochSecond() + "." + String.format("%09d", next.getNano());
    }

    private static final Set<String> DEAD_STATES = Set.of("exited", "dead", "created");
    private static final Pattern PROJECT_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,100}");

    @GetMapping("/config")
    public Map<String, Object> config() {
        return Map.of("cleanupEnabled", !props.adminProxyUrl().isBlank());
    }

    /** Removes ONE stopped container (admin only). Running containers and ORION's own stack are refused. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public Map<String, Object> remove(@PathVariable String id) throws IOException {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("invalid container id");
        JsonNode info = mapper.readTree(fetch("/containers/" + id + "/json"));
        if (hidden(info.path("Config").path("Labels").path(PROJECT).asText(""))) {
            throw new SecurityException("container is not accessible");
        }
        String state = info.path("State").path("Status").asText("");
        if (!DEAD_STATES.contains(state)) {
            throw new IllegalStateException("Only stopped containers can be removed (this one is " + state + ")");
        }
        deleteContainer(id);
        return Map.of("removed", List.of(id.substring(0, 12)));
    }

    /** Removes every stopped container, optionally only of one compose project ("standalone" = no project). */
    @PostMapping("/prune")
    @PreAuthorize("hasRole('ADMIN')")
    @Auditable
    public Map<String, Object> prune(@RequestParam(required = false) String project) throws IOException {
        if (project != null && !project.isBlank() && !PROJECT_NAME.matcher(project).matches()) {
            throw new IllegalArgumentException("invalid project name");
        }
        List<String> removed = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (JsonNode c : mapper.readTree(fetch("/containers/json?all=1"))) {
            String proj = c.path("Labels").path(PROJECT).asText("");
            if (hidden(proj) || !DEAD_STATES.contains(c.path("State").asText(""))) continue;
            if (project != null && !project.isBlank() && !project.equals(proj.isEmpty() ? "standalone" : proj)) continue;
            String id = c.path("Id").asText();
            try {
                deleteContainer(id);
                removed.add(id.substring(0, 12));
            } catch (RuntimeException | IOException e) {
                failed.add(id.substring(0, 12));
            }
        }
        return Map.of("removed", removed, "failed", failed);
    }

    private void deleteContainer(String id) throws IOException {
        if (props.adminProxyUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
                    "Container cleanup is disabled (ORION_DOCKER_ADMIN_PROXY_URL is empty)");
        }
        try {
            // force=false: Docker itself refuses a container that started again after our state check
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.adminProxyUrl().replaceAll("/+$", "")
                            + "/containers/" + id + "?force=false&v=false"))
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
            int code = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code != 204 && code != 404) throw new IllegalStateException("Docker answered HTTP " + code);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> unreachable(IOException e) {
        return ResponseEntity.status(502).body(Map.of("error", "Docker proxy unreachable: " + e.getMessage()));
    }

    private boolean hidden(String project) {
        return !project.isEmpty() && props.hiddenProjects().contains(project);
    }

    private String fetch(String path) throws IOException {
        return new String(fetchBytes(path), StandardCharsets.UTF_8);
    }

    private byte[] fetchBytes(String path) throws IOException {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.proxyUrl().replaceAll("/+$", "") + path))
                    .timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<byte[]> r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() == 404) throw new NoSuchElementException("container not found");
            if (r.statusCode() != 200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Docker proxy answered HTTP " + r.statusCode());
            return r.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "interrupted");
        }
    }

    /** Docker multiplexes stdout/stderr with 8-byte frame headers unless the container has a TTY. */
    static String decode(byte[] raw, boolean tty) {
        if (tty) return new String(raw, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i + 8 <= raw.length) {
            if (raw[i] < 0 || raw[i] > 2 || raw[i + 1] != 0 || raw[i + 2] != 0 || raw[i + 3] != 0) {
                return new String(raw, StandardCharsets.UTF_8);
            }
            int size = ((raw[i + 4] & 0xff) << 24) | ((raw[i + 5] & 0xff) << 16) | ((raw[i + 6] & 0xff) << 8) | (raw[i + 7] & 0xff);
            i += 8;
            int end = Math.min(raw.length, i + Math.max(0, size));
            sb.append(new String(raw, i, end - i, StandardCharsets.UTF_8));
            i = end;
        }
        return sb.toString();
    }
}
