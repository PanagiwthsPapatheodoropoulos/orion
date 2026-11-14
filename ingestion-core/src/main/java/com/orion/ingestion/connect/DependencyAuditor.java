package com.orion.ingestion.connect;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.containers.DockerProperties;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import com.orion.ingestion.findings.service.FindingAggregator;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks up the pinned dependencies of connected projects in OSV.dev (only package names and versions leave the machine).
 * Cheap by design: results are cached for hours, only unseen packages are queried, one replica works per tick.
 * Findings close themselves once the vulnerable version is gone.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DependencyAuditor {

    record Dep(String eco, String name, String version, String file, int line, boolean dev) {
        String key() { return eco + "|" + name + "|" + version; }
    }

    record Vuln(String id, List<String> aliases, String summary, FindingSeverity severity, boolean withdrawn,
                Map<String, List<String>> fixed) {}

    private static final String LOCK = "orion:lock:dependency-audit";
    private static final int MAX_DEPS = 2500;
    private static final int MAX_FINDINGS_PER_PROJECT = 200;
    private static final int DETAIL_BUDGET = 60;
    private static final int BATCH = 500;
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");
    private static final Pattern PROP = Pattern.compile("\\$\\{([^}]+)}");
    private static final Pattern PLAIN_VERSION = Pattern.compile("\\d[\\w.+-]*");
    private static final Pattern LOCK_KEY = Pattern.compile("^\\s*\"(node_modules/[^\"]+)\"\\s*:\\s*\\{");
    private static final Pattern REQ = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9._-]*)(?:\\[[^\\]]*])?\\s*==\\s*([A-Za-z0-9.!+_-]+)");
    private static final Pattern GO = Pattern.compile("^\\s*(?:require\\s+)?([\\w.\\-/~]+\\.[\\w.\\-/~]+)\\s+v(\\d[\\w.+\\-]*)");
    private static final Pattern GO_BLOCK = Pattern.compile("^\\s*(\\w+)\\s*\\(\\s*$");
    private static final Pattern CARGO = Pattern.compile("(?m)^name = \"([^\"]+)\"\\s*\\nversion = \"([^\"]+)\"");

    private final ProjectRepository projects;
    private final ConnectService connect;
    private final FindingAggregator aggregator;
    private final DockerProperties docker;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    @Value("${orion.dependency-audit.enabled:true}") private boolean enabled;
    @Value("${orion.dependency-audit.interval-ms:120000}") private long intervalMs;   // keep it below infra-auto-resolve-minutes
    @Value("${orion.dependency-audit.osv-url:https://api.osv.dev}") private String osvUrl;

    private final Cache<String, List<String>> idsByPkg = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(12)).maximumSize(20_000).build();
    private final Cache<String, Vuln> vulnById = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(24)).maximumSize(20_000).build();
    private final Cache<String, List<Dep>> manifests = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(10)).maximumSize(50).build();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile long lastWarnMs;

    @Scheduled(fixedDelayString = "${orion.dependency-audit.interval-ms:120000}", initialDelay = 45_000)
    public void run() {
        if (!enabled) return;
        try {
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK, "1", Duration.ofMillis((long) (intervalMs * 0.8))))) return;
            for (ProjectEntity p : projects.findAll()) {
                if (docker.hiddenProjects().contains(p.getName()) || p.getRepoPath() == null || p.getRepoPath().isBlank()) continue;
                try {
                    List<Detection> found = audit(p);
                    if (!found.isEmpty()) aggregator.record(found);
                } catch (RuntimeException | IOException e) {
                    log.debug("Dependency audit skipped for {}: {}", p.getName(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Dependency audit failed: {}", e.getMessage());
        }
    }

    List<Detection> audit(ProjectEntity p) throws IOException {
        Path root = connect.resolve(p.getRepoPath());
        List<Dep> deps = manifests.get(p.getName(), k -> scanManifests(root));
        if (deps == null || deps.isEmpty()) return List.of();
        try {
            refreshIds(deps);
            Set<String> need = new LinkedHashSet<>();
            for (Dep d : deps) {
                List<String> ids = idsByPkg.getIfPresent(d.key());
                if (ids != null) need.addAll(ids);
            }
            fetchDetails(need);
        } catch (IOException e) {   // OSV unreachable (offline, air-gapped): keep working from the cache
            long now = System.currentTimeMillis();
            if (now - lastWarnMs > 30 * 60_000L) {
                lastWarnMs = now;
                log.warn("OSV lookup failed, using cached results only: {}", e.getMessage());
            }
        }
        List<Detection> out = new ArrayList<>();
        for (Dep d : deps) {
            List<String> ids = idsByPkg.getIfPresent(d.key());
            if (ids == null || ids.isEmpty()) continue;
            List<Vuln> vs = new ArrayList<>();
            for (String id : ids) {
                Vuln v = vulnById.getIfPresent(id);
                if (v != null && !v.withdrawn()) vs.add(v);
            }
            if (!vs.isEmpty()) out.add(detection(p, d, vs));
        }
        if (out.size() > MAX_FINDINGS_PER_PROJECT) {
            out.sort(Comparator.comparingInt((Detection x) -> x.severity().ordinal()).reversed());
            return new ArrayList<>(out.subList(0, MAX_FINDINGS_PER_PROJECT));
        }
        return out;
    }

    // OSV

    private String call(HttpRequest req) throws IOException {
        try {
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IOException("OSV answered HTTP " + r.statusCode());
            return r.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    private String base() {
        return osvUrl.replaceAll("/+$", "");
    }

    private void refreshIds(List<Dep> deps) throws IOException {
        List<Dep> todo = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Dep d : deps) if (idsByPkg.getIfPresent(d.key()) == null && seen.add(d.key())) todo.add(d);
        for (int i = 0; i < todo.size(); i += BATCH) {
            List<Dep> chunk = todo.subList(i, Math.min(todo.size(), i + BATCH));
            ObjectNode body = mapper.createObjectNode();
            ArrayNode qs = body.putArray("queries");
            for (Dep d : chunk) {
                ObjectNode q = qs.addObject();
                ObjectNode pk = q.putObject("package");
                pk.put("name", d.name());
                pk.put("ecosystem", d.eco());
                q.put("version", d.version());
            }
            JsonNode results = mapper.readTree(call(HttpRequest.newBuilder(URI.create(base() + "/v1/querybatch"))
                    .timeout(Duration.ofSeconds(30)).header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build())).path("results");
            if (results.size() != chunk.size()) {
                throw new IOException("OSV returned " + results.size() + " results for " + chunk.size() + " queries");
            }
            for (int k = 0; k < chunk.size(); k++) {
                List<String> ids = new ArrayList<>();
                for (JsonNode v : results.get(k).path("vulns")) {
                    String id = v.path("id").asText("");
                    if (SAFE_ID.matcher(id).matches()) ids.add(id);
                }
                idsByPkg.put(chunk.get(k).key(), ids);
            }
        }
    }

    private void fetchDetails(Set<String> ids) {
        int budget = DETAIL_BUDGET;
        for (String id : ids) {
            if (vulnById.getIfPresent(id) != null) continue;
            if (budget-- <= 0) return;   // the rest follows on the next tick
            try {
                JsonNode j = mapper.readTree(call(HttpRequest.newBuilder(
                        URI.create(base() + "/v1/vulns/" + URLEncoder.encode(id, StandardCharsets.UTF_8)))
                        .timeout(Duration.ofSeconds(15)).GET().build()));
                vulnById.put(id, parseVuln(id, j));
            } catch (IOException e) {
                log.debug("OSV detail {} unavailable: {}", id, e.getMessage());
            }
        }
    }

    private static Vuln parseVuln(String id, JsonNode j) {
        FindingSeverity sev = switch (j.path("database_specific").path("severity").asText("").toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> FindingSeverity.CRITICAL;
            case "HIGH" -> FindingSeverity.HIGH;
            case "LOW" -> FindingSeverity.LOW;
            default -> FindingSeverity.MEDIUM;
        };
        Map<String, List<String>> fixed = new HashMap<>();
        for (JsonNode a : j.path("affected")) {
            String pkg = norm(a.path("package").path("name").asText(""));
            for (JsonNode r : a.path("ranges")) {
                for (JsonNode e : r.path("events")) {
                    if (e.hasNonNull("fixed")) fixed.computeIfAbsent(pkg, k -> new ArrayList<>()).add(e.get("fixed").asText());
                }
            }
        }
        List<String> aliases = new ArrayList<>();
        j.path("aliases").forEach(x -> aliases.add(x.asText()));
        String summary = j.path("summary").asText(j.path("details").asText(""));
        return new Vuln(id, aliases, summary, sev, j.hasNonNull("withdrawn"), fixed);
    }

    // findings

    private Detection detection(ProjectEntity p, Dep d, List<Vuln> vs) {
        FindingSeverity sev = FindingSeverity.LOW;
        String rec = null;
        int unfixed = 0;
        List<Map<String, Object>> adv = new ArrayList<>();
        String pkg = norm(d.name());
        for (Vuln v : vs) {
            sev = FindingSeverity.max(sev, v.severity());
            String fix = null;   // lowest fixed release above the installed one
            for (String c : v.fixed().getOrDefault(pkg, List.of())) {
                if (compare(c, d.version()) > 0 && (fix == null || compare(c, fix) < 0)) fix = c;
            }
            if (fix == null) unfixed++;
            else if (rec == null || compare(fix, rec) > 0) rec = fix;
            if (adv.size() < 8) {
                adv.add(Normalizers.ev("id", v.id(), "aliases", v.aliases(), "severity", v.severity().name(),
                        "fixedIn", fix, "summary", Normalizers.shorten(v.summary(), 200)));
            }
        }
        if (d.dev() && sev.ordinal() > FindingSeverity.MEDIUM.ordinal()) sev = FindingSeverity.MEDIUM;   // build/test-only code
        String ids = String.join(", ", vs.stream().limit(4).map(Vuln::id).toList());
        Map<String, Object> ev = Normalizers.ev("ecosystem", d.eco(), "package", d.name(), "version", d.version(),
                "recommendedVersion", rec, "unfixedAdvisories", unfixed, "dependencyScope", d.dev() ? "dev/test" : "runtime",
                "file", d.file(), "codeLocation", d.file() + ":" + d.line(), "project", p.getName(),
                "advisories", adv, "fixCommand", fixCommand(d, rec));
        ev.values().removeIf(Objects::isNull);
        return new Detection(FindingType.DEPENDENCY_VULNERABILITY, p.getName(), d.eco() + ":" + d.name() + "@" + d.version(), sev,
                "Vulnerable dependency: " + d.name() + " " + d.version() + " (" + vs.size() + " advisor" + (vs.size() == 1 ? "y" : "ies") + ")",
                d.name() + " " + d.version() + " (" + d.file() + ") has " + vs.size() + " known vulnerabilit" + (vs.size() == 1 ? "y" : "ies")
                        + " (" + ids + (vs.size() > 4 ? ", ..." : "") + "). "
                        + (rec != null ? "Upgrade to " + rec + " or later." : "No fixed release is published yet.")
                        + (d.dev() ? " Only used for build/tests, so severity is capped." : ""),
                ev, null, 0);
    }

    private static String fixCommand(Dep d, String rec) {
        if (rec == null) return null;
        return switch (d.eco()) {
            case "npm" -> "npm install " + d.name() + "@" + rec + "\n# transitive? find who needs it: npm ls " + d.name()
                    + "   then add an \"overrides\": { \"" + d.name() + "\": \"" + rec + "\" } entry to package.json";
            case "Maven" -> "mvn versions:use-dep-version -Dincludes=" + d.name() + " -DdepVersion=" + rec + " -DforceVersion=true\n"
                    + "# or edit <version> in " + d.file() + " (check <properties> and the parent / BOM)";
            case "PyPI" -> "pip install \"" + d.name() + ">=" + rec + "\"\n# then update the pin in " + d.file();
            case "Go" -> "go get " + d.name() + "@v" + rec + " && go mod tidy";
            case "crates.io" -> "cargo update -p " + d.name() + " --precise " + rec;
            default -> null;
        };
    }

    // manifests

    private static boolean isManifest(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.equals("pom.xml") || n.equals("package-lock.json") || n.equals("go.mod") || n.equals("cargo.lock")
                || (n.startsWith("requirements") && n.endsWith(".txt"));
    }

    private List<Dep> scanManifests(Path root) {
        Map<String, Dep> out = new LinkedHashMap<>();
        for (Path f : ProjectTree.find(root, 8, 20_000, DependencyAuditor::isManifest)) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            String text = ProjectTree.read(f, 8_000_000);
            if (text == null) continue;
            try {
                for (Dep d : parse(f.getFileName().toString().toLowerCase(Locale.ROOT), rel, text)) {
                    if (out.size() >= MAX_DEPS) return new ArrayList<>(out.values());
                    out.putIfAbsent(d.key(), d);
                }
            } catch (Exception e) {
                log.debug("Dependency manifest {} skipped: {}", rel, e.getMessage());
            }
        }
        return new ArrayList<>(out.values());
    }

    private List<Dep> parse(String name, String rel, String text) throws Exception {
        List<String> lines = text.lines().toList();
        List<Dep> out = new ArrayList<>();
        switch (name) {
            case "pom.xml" -> parsePom(rel, text, lines, out);
            case "package-lock.json" -> parseNpm(rel, text, lines, out);
            case "go.mod" -> {
                String block = null;
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    Matcher b = GO_BLOCK.matcher(l);
                    if (b.matches()) { block = b.group(1); continue; }
                    if (l.trim().equals(")")) { block = null; continue; }
                    if (block != null && !block.equals("require")) continue;
                    Matcher m = GO.matcher(l);
                    if (m.find()) out.add(new Dep("Go", m.group(1), m.group(2), rel, i + 1, false));
                }
            }
            case "cargo.lock" -> {
                Matcher m = CARGO.matcher(text);
                while (m.find()) out.add(new Dep("crates.io", m.group(1), m.group(2), rel, lineOf(lines, "name = \"" + m.group(1) + "\""), false));
            }
            default -> {   // requirements*.txt
                boolean dev = name.contains("dev") || name.contains("test");
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    int c = l.indexOf(" #");
                    Matcher m = REQ.matcher((c >= 0 ? l.substring(0, c) : l).trim());
                    if (m.find()) out.add(new Dep("PyPI", m.group(1), m.group(2), rel, i + 1, dev));
                }
            }
        }
        return out;
    }

    private void parsePom(String rel, String text, List<String> lines, List<Dep> out) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);   // no XXE from a repository we do not control
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
        Element root = doc.getDocumentElement();
        Map<String, String> props = new HashMap<>();
        Element pe = child(root, "properties");
        if (pe != null) {
            for (Node n = pe.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element e) props.put(e.getTagName(), e.getTextContent().trim());
            }
        }
        Element parent = child(root, "parent");
        String parentVersion = parent == null ? null : text(parent, "version");
        String own = text(root, "version");
        props.put("project.version", own != null ? own : parentVersion);
        if (parentVersion != null) props.put("project.parent.version", parentVersion);
        var nodes = doc.getElementsByTagName("dependency");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element e = (Element) nodes.item(i);
            String g = text(e, "groupId"), a = text(e, "artifactId"), v = resolve(text(e, "version"), props);
            if (g == null || a == null || v == null || v.contains("${") || !PLAIN_VERSION.matcher(v).matches()) continue;   // BOM-managed: not resolvable here
            String scope = text(e, "scope");
            out.add(new Dep("Maven", g + ":" + a, v, rel, lineOf(lines, "<artifactId>" + a + "</artifactId>"), "test".equals(scope)));
        }
    }

    private void parseNpm(String rel, String text, List<String> lines, List<Dep> out) throws IOException {
        JsonNode root = mapper.readTree(text);
        JsonNode pk = root.path("packages");
        if (pk.isObject()) {
            Map<String, Integer> idx = new HashMap<>();
            for (int i = 0; i < lines.size(); i++) {
                Matcher m = LOCK_KEY.matcher(lines.get(i));
                if (m.find()) idx.put(m.group(1), i + 1);
            }
            pk.fields().forEachRemaining(e -> {
                String key = e.getKey();
                int i = key.lastIndexOf("node_modules/");
                String v = e.getValue().path("version").asText("");
                if (i < 0 || !PLAIN_VERSION.matcher(v).matches() || e.getValue().path("link").asBoolean(false)) return;
                out.add(new Dep("npm", key.substring(i + "node_modules/".length()), v, rel, idx.getOrDefault(key, 1),
                        e.getValue().path("dev").asBoolean(false)));
            });
        } else {
            walkNpmV1(root.path("dependencies"), rel, out);
        }
    }

    private static void walkNpmV1(JsonNode deps, String rel, List<Dep> out) {
        deps.fields().forEachRemaining(e -> {
            String v = e.getValue().path("version").asText("");
            if (PLAIN_VERSION.matcher(v).matches()) out.add(new Dep("npm", e.getKey(), v, rel, 1, e.getValue().path("dev").asBoolean(false)));
            walkNpmV1(e.getValue().path("dependencies"), rel, out);
        });
    }

    // helpers

    private static Element child(Element parent, String name) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && name.equals(e.getTagName())) return e;
        }
        return null;
    }

    private static String text(Element parent, String name) {
        Element e = child(parent, name);
        return e == null ? null : e.getTextContent().trim();
    }

    private static String resolve(String v, Map<String, String> props) {
        String cur = v;
        for (int i = 0; i < 4 && cur != null && cur.contains("${"); i++) {
            Matcher m = PROP.matcher(cur);
            StringBuilder sb = new StringBuilder();
            while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(Objects.toString(props.get(m.group(1)), m.group(0))));
            m.appendTail(sb);
            cur = sb.toString();
        }
        return cur;
    }

    private static int lineOf(List<String> lines, String needle) {
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(needle)) return i + 1;
        return 1;
    }

    private static String norm(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
    }

    /** Lenient version compare (numeric segments numerically, others textually): enough to pick "the lowest fix above this version". */
    static int compare(String a, String b) {
        String[] x = a.split("[^A-Za-z0-9]+"), y = b.split("[^A-Za-z0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "0", q = i < y.length ? y[i] : "0";
            int c = p.matches("\\d+") && q.matches("\\d+") ? new BigInteger(p).compareTo(new BigInteger(q)) : p.compareTo(q);
            if (c != 0) return c;
        }
        return 0;
    }
}
