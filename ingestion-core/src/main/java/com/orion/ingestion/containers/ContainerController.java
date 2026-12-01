package com.orion.ingestion.containers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.audit.Auditable;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import com.orion.ingestion.common.LogMasker;
import com.orion.ingestion.project.repository.ProjectRepository;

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
    private final ProjectRepository projects;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private final Cache<String, Set<String>> connectedCache =
            Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(5)).maximumSize(500).build();

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    /** Compose projects the CALLER registered (admins: all). Another tenant's containers are never listed or readable. */
    private Set<String> connected(Authentication auth) {
        boolean admin = isAdmin(auth);
        String user = auth == null ? "" : auth.getName();
        return connectedCache.get((admin ? "A:" : "U:") + user, k -> {
            Set<String> s = new HashSet<>();
            (admin ? projects.findAll() : projects.findByOwnerUsername(user)).forEach(p -> s.add(norm(p.getName())));
            return s;
        });
    }

    /** all=true is an explicit opt-in to look beyond the connected apps, and only an admin may use it. */
    private boolean visible(String project, boolean all, Authentication auth) {
        if (hidden(project)) return false;
        if (all && isAdmin(auth)) return true;
        return !project.isEmpty() && connected(auth).contains(norm(project));
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "false") boolean all, Authentication auth) throws IOException {
        JsonNode arr = mapper.readTree(fetch("/containers/json?all=1"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode c : arr) {
            JsonNode labels = c.path("Labels");
            String project = labels.path(PROJECT).asText("");
            if (!visible(project, all, auth)) continue;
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
                                    @RequestParam(required = false) String since,
                                    @RequestParam(defaultValue = "false") boolean all, Authentication auth) throws IOException {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("invalid container id");
        boolean incremental = since != null && !since.isBlank();
        if (incremental && !SINCE.matcher(since).matches()) throw new IllegalArgumentException("invalid since");
        JsonNode info = mapper.readTree(fetch("/containers/" + id + "/json"));
        if (!visible(info.path("Config").path("Labels").path(PROJECT).asText(""), all, auth)) {
            throw new SecurityException("container is not accessible");
        }
        boolean tty = info.path("Config").path("Tty").asBoolean(false);
        int n = Math.max(1, Math.min(tail, 1000));
        String window = incremental ? "since=" + since + "&tail=1000" : "tail=" + n;
        List<String> fetched = fetchLogLines("/containers/" + id + "/logs?stdout=1&stderr=1&timestamps=1&" + window, tty,
                incremental ? 1000 : n);

        List<String> raw = new ArrayList<>();
        String cursor = incremental ? since : null;
        for (String line : fetched) {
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
            String masked = LogMasker.mask(m);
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
    public Map<String, Object> remove(@PathVariable String id, @RequestParam(defaultValue = "false") boolean all,
                                      Authentication auth) throws IOException {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("invalid container id");
        JsonNode info = mapper.readTree(fetch("/containers/" + id + "/json"));
        if (!visible(info.path("Config").path("Labels").path(PROJECT).asText(""), all, auth)) {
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
    public Map<String, Object> prune(@RequestParam(required = false) String project,
                                     @RequestParam(defaultValue = "false") boolean all, Authentication auth) throws IOException {
        if (project != null && !project.isBlank() && !PROJECT_NAME.matcher(project).matches()) {
            throw new IllegalArgumentException("invalid project name");
        }
        List<String> removed = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (JsonNode c : mapper.readTree(fetch("/containers/json?all=1"))) {
            String proj = c.path("Labels").path(PROJECT).asText("");
            if (!visible(proj, all, auth) || !DEAD_STATES.contains(c.path("State").asText(""))) continue;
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

    private static final int MAX_JSON_BYTES = 8 * 1024 * 1024;
    private static final int MAX_STREAM_BYTES = 8 * 1024 * 1024;   // hard ceiling on what ONE log request may read
    private static final int MAX_LINE_BYTES = 4096;                // the UI shows 2000 chars: the rest of a line is never buffered
    private static final long READ_DEADLINE_NANOS = Duration.ofSeconds(10).toNanos();

    private HttpResponse<InputStream> open(String path) throws IOException {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.proxyUrl().replaceAll("/+$", "") + path))
                    .timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int code = r.statusCode();
            if (code != 200) {
                r.body().close();
                if (code == 404) throw new NoSuchElementException("container not found");
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Docker proxy answered HTTP " + code);
            }
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "interrupted");
        }
    }

    private byte[] fetchBytes(String path) throws IOException {
        try (InputStream in = open(path).body()) {
            byte[] body = in.readNBytes(MAX_JSON_BYTES + 1);
            if (body.length > MAX_JSON_BYTES) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Docker proxy answer is too large");
            return body;
        }
    }

    private List<String> fetchLogLines(String path, boolean tty, int keep) throws IOException {
        try (InputStream in = open(path).body()) {
            return readLogLines(in, tty, keep);
        }
    }

    /** Keeps the newest {@code keep} lines. Memory is bounded by keep * MAX_LINE_BYTES, whatever the container prints. */
    private static final class LineAssembler {
        private final Deque<String> ring = new ArrayDeque<>();
        private final ByteArrayOutputStream cur = new ByteArrayOutputStream(256);
        private final int keep;

        LineAssembler(int keep) {
            this.keep = Math.max(1, keep);
        }

        void accept(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') endLine();
                else if (cur.size() < MAX_LINE_BYTES) cur.write(b[i]);   // beyond the cap: dropped until the newline
            }
        }

        private void endLine() {
            if (cur.size() == 0) return;
            String s = cur.toString(StandardCharsets.UTF_8);
            cur.reset();
            if (s.endsWith("\r")) s = s.substring(0, s.length() - 1);
            ring.addLast(s);
            if (ring.size() > keep) ring.removeFirst();
        }

        List<String> finish() {
            endLine();
            return new ArrayList<>(ring);
        }
    }

    private static boolean isFrameHeader(byte[] h) {
        return h.length == 8 && h[0] >= 0 && h[0] <= 2 && h[1] == 0 && h[2] == 0 && h[3] == 0;
    }

    /** Docker multiplexes stdout/stderr with 8-byte frame headers unless the container has a TTY. Streams, never buffers the whole answer. */
    static List<String> readLogLines(InputStream in, boolean tty, int keep) throws IOException {
        LineAssembler out = new LineAssembler(keep);
        byte[] buf = new byte[8192];
        long total = 0;
        long deadline = System.nanoTime() + READ_DEADLINE_NANOS;
        byte[] head = new byte[0];
        boolean framed = false;
        if (!tty) {
            head = in.readNBytes(8);
            framed = isFrameHeader(head);
            if (!framed) out.accept(head, 0, head.length);   // plain text after all
        }
        while (framed) {
            long remaining = ((head[4] & 0xffL) << 24) | ((head[5] & 0xffL) << 16) | ((head[6] & 0xffL) << 8) | (head[7] & 0xffL);
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) return out.finish();
                out.accept(buf, 0, n);
                remaining -= n;
                total += n;
                if (total > MAX_STREAM_BYTES || System.nanoTime() > deadline) return out.finish();
            }
            head = in.readNBytes(8);
            if (head.length < 8) return out.finish();
            if (!isFrameHeader(head)) {   // not a frame: the rest is plain text
                out.accept(head, 0, 8);
                framed = false;
            }
        }
        int n;
        while ((n = in.read(buf)) > 0) {
            out.accept(buf, 0, n);
            total += n;
            if (total > MAX_STREAM_BYTES || System.nanoTime() > deadline) break;
        }
        return out.finish();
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
