package com.orion.ingestion.fixes;

import com.orion.ingestion.connect.ConnectService;
import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.dto.FindingDto;
import com.orion.ingestion.fixes.FixDtos.SourceContext;
import com.orion.ingestion.fixes.FixDtos.SourceSnippet;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds the source code behind a finding inside the connected (mounted) project. Never follows symlinks. */
@Slf4j
@Service
@RequiredArgsConstructor
public class SourceLocator {

    public record ProjectRoot(String name, String hostPath, Path root) {}

    static final Map<String, String> LANG = Map.ofEntries(
            Map.entry("java", "java"), Map.entry("kt", "kotlin"), Map.entry("py", "python"),
            Map.entry("js", "javascript"), Map.entry("mjs", "javascript"), Map.entry("cjs", "javascript"),
            Map.entry("ts", "typescript"), Map.entry("tsx", "tsx"), Map.entry("jsx", "jsx"),
            Map.entry("go", "go"), Map.entry("rb", "ruby"), Map.entry("php", "php"),
            Map.entry("cs", "csharp"), Map.entry("sql", "sql"),
            Map.entry("rs", "rust"), Map.entry("vue", "vue"), Map.entry("svelte", "svelte"), Map.entry("scala", "scala"));
    private static final Set<String> SKIP_DIRS = Set.of("node_modules", "target", "build", "dist", "venv",
            "__pycache__", "vendor", "out");
    private static final Set<String> DENY_SEGMENTS = Set.of(".git", ".orion", ".ssh", ".aws", "node_modules");
    private static final Pattern LOCATION = Pattern.compile("^(.+?):(\\d+)(?:\\s+\\((.*)\\))?\\s*$");
    private static final int MAX_FILES = 8000;
    private static final long MAX_SCAN_BYTES = 64L * 1024 * 1024;

    private final ProjectRepository projects;
    private final ConnectService connect;
    private final FixProperties props;

    /** Files ORION may edit: known source extensions only, never secrets or VCS internals. */
    static boolean isEditable(String rel) {
        String[] parts = rel.split("/");
        for (String p : parts) if (DENY_SEGMENTS.contains(p)) return false;
        String name = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        if (name.startsWith(".env") || name.endsWith(".pem") || name.endsWith(".key")) return false;
        int dot = name.lastIndexOf('.');
        return dot > 0 && LANG.containsKey(name.substring(dot + 1));
    }

    public Optional<ProjectRoot> projectFor(String service) {
        String svc = service == null ? "" : service.trim();
        for (ProjectEntity p : projects.findAll()) {
            boolean owns = p.getName().equalsIgnoreCase(svc)
                    || Arrays.stream(p.getServices().split(",")).map(String::trim).anyMatch(s -> s.equalsIgnoreCase(svc));
            if (!owns || p.getRepoPath() == null || p.getRepoPath().isBlank()) continue;
            try {
                return Optional.of(new ProjectRoot(p.getName(), p.getRepoPath(), connect.resolve(p.getRepoPath())));
            } catch (IllegalArgumentException e) {
                log.debug("Project {} is not reachable from the workspace: {}", p.getName(), e.getMessage());
            }
        }
        return Optional.empty();
    }

    public SourceContext locate(FindingDto f) {
        Optional<ProjectRoot> pr = projectFor(f.service());
        if (pr.isEmpty()) {
            return new SourceContext(false, null,
                    "No connected project owns '" + f.service() + "'. Use Connect App on the folder that contains this service "
                            + "(the workspace folder must be mounted).", List.of());
        }
        Path root = pr.get().root();
        Map<String, Object> ev = f.evidence() == null ? Map.of() : f.evidence();
        List<SourceSnippet> out = new ArrayList<>();
        String loc = str(ev, "codeLocation");
        if (!loc.isBlank()) exact(root, loc, f.service()).ifPresent(out::add);
        if (out.isEmpty()) out.addAll(heuristic(root, ev));
        String note = out.isEmpty()
                ? "No matching code found in " + pr.get().name() + ". Use the suggested fixes below."
                : "exact".equals(out.get(0).match()) ? "Located from the stack trace."
                : "Best guesses from table and route names in the trace. Verify before editing.";
        return new SourceContext(true, pr.get().name(), note, out);
    }

    public Optional<Path> findMigrationDir(Path root) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    if (skipDir(root, d)) return FileVisitResult.SKIP_SUBTREE;
                    if (d.endsWith(Path.of("db", "migration"))) {
                        found.add(d);
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("Migration dir search stopped: {}", e.getMessage());
        }
        return found.stream().findFirst();
    }

    // ------------------------------------------------------------------------------------------ exact location

    private Optional<SourceSnippet> exact(Path root, String loc, String service) {
        Matcher m = LOCATION.matcher(loc.trim());
        if (!m.matches()) return Optional.empty();
        String reported = m.group(1).replace('\\', '/');
        int line = Integer.parseInt(m.group(2));
        String fqn = m.group(3) == null ? "" : m.group(3);
        String fileName = reported.substring(reported.lastIndexOf('/') + 1);
        List<Path> candidates = walk(root, p -> p.getFileName().toString().equals(fileName), 200);
        if (candidates.isEmpty()) return Optional.empty();
        String tail = javaTail(fqn, fileName);
        String[] reportedParts = reported.split("/");
        String svc = service == null ? "" : service.toLowerCase(Locale.ROOT);
        Path best = candidates.stream()
                .max(Comparator.comparingInt(c -> {
                    String rel = root.relativize(c).toString().replace('\\', '/');
                    String low = "/" + rel.toLowerCase(Locale.ROOT);
                    int owner = svc.isEmpty() ? 0 : low.contains("/" + svc + "/") ? 50 : low.contains(svc) ? 10 : 0;
                    return score(rel, reportedParts, tail) + owner;   // main.go in ten services: the service's own folder wins
                }))
                .orElseThrow();
        return snippet(root, best, line, "exact");
    }

    /** "com.shop.OrderService.load" + "OrderService.java" -> "com/shop/OrderService.java" */
    private static String javaTail(String fqn, String fileName) {
        if (fqn.isBlank() || !(fileName.endsWith(".java") || fileName.endsWith(".kt"))) return "";
        String base = fileName.substring(0, fileName.lastIndexOf('.'));
        String[] seg = fqn.split("\\.");
        for (int i = 0; i < seg.length; i++) {
            if (seg[i].equals(base) || seg[i].startsWith(base + "$")) {
                return String.join("/", Arrays.copyOfRange(seg, 0, i)) + (i > 0 ? "/" : "") + fileName;
            }
        }
        return "";
    }

    private static int score(String rel, String[] reported, String tail) {
        String[] parts = rel.split("/");
        int common = 0;
        for (int i = 1; i <= Math.min(parts.length, reported.length); i++) {
            if (parts[parts.length - i].equals(reported[reported.length - i])) common++;
            else break;
        }
        return common + (!tail.isEmpty() && rel.endsWith(tail) ? 100 : 0);
    }

    // ------------------------------------------------------------------------------------- heuristic location

    private static final int MIN_HEURISTIC_SCORE = 3;
    private static final Pattern DOC_DELIM = Pattern.compile("\"\"\"|'''");

    private List<SourceSnippet> heuristic(Path root, Map<String, Object> ev) {
        record Probe(Pattern pattern, int weight) {}
        List<Probe> probes = new ArrayList<>();

        // table names: whole word, in real code
        for (String key : List.of("statement", "signature", "bottleneck", "failedCall")) {
            String sql = str(ev, key);
            if (sql.isBlank()) continue;
            for (String table : Normalizers.tables(sql)) {
                String n = table.contains(".") ? table.substring(table.lastIndexOf('.') + 1) : table;
                if (n.length() >= 3) {
                    probes.add(new Probe(Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(n) + "(?![A-Za-z0-9_])",
                            Pattern.CASE_INSENSITIVE), 3));
                }
            }
        }
        // peer service name: weak signal on its own (2), so it can never produce a result alone
        String peer = str(ev, "peer");
        if (peer.length() >= 3 && !peer.contains(":")) {
            probes.add(new Probe(Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(peer) + "(?![A-Za-z0-9_])",
                    Pattern.CASE_INSENSITIVE), 2));
        }
        // route: only the LAST meaningful segment, and only as a quoted path literal ("/workload", '/api/v1/workload')
        String route = str(ev, "route");
        String last = "";
        for (String seg : route.substring(route.lastIndexOf(' ') + 1).split("/")) {
            if (seg.length() < 4 || seg.startsWith("{") || seg.matches("\\d+") || seg.matches("v\\d+") || seg.equals("api")) continue;
            last = seg;
        }
        if (!last.isEmpty()) {
            probes.add(new Probe(Pattern.compile("[\"'`][^\"'`\\r\\n]*/" + Pattern.quote(last) + "[\"'`/?{:]",
                    Pattern.CASE_INSENSITIVE), 3));
        }
        if (probes.isEmpty()) return List.of();

        record Hit(Path file, int score, int line) {}
        List<Hit> hits = new ArrayList<>();
        long budget = MAX_SCAN_BYTES;
        for (Path p : walk(root, this::isSourceFile, 4000)) {
            try {
                long size = Files.size(p);
                if (size > props.maxFileBytes()) continue;
                budget -= size;
                if (budget < 0) break;
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                boolean[] code = codeLines(lines);
                int score = 0, line = 0, lineWeight = 0;
                for (Probe pr : probes) {
                    for (int i = 0; i < lines.size(); i++) {
                        if (code[i] && pr.pattern().matcher(lines.get(i)).find()) {
                            score += pr.weight();
                            if (pr.weight() > lineWeight) { lineWeight = pr.weight(); line = i + 1; }
                            break;
                        }
                    }
                }
                if (score >= MIN_HEURISTIC_SCORE) hits.add(new Hit(p, score, line));
            } catch (IOException ignored) {
                // unreadable or non-UTF-8 file: skip
            }
        }
        hits.sort(Comparator.comparingInt((Hit h) -> h.score() - (isTest(root, h.file()) ? 2 : 0)).reversed());
        List<SourceSnippet> out = new ArrayList<>();
        for (Hit h : hits.subList(0, Math.min(3, hits.size()))) snippet(root, h.file(), h.line(), "heuristic").ifPresent(out::add);
        return out;
    }

    /** false for comment lines and for the inside of docstrings / block comments: prose never counts as code. */
    static boolean[] codeLines(List<String> lines) {
        boolean[] code = new boolean[lines.size()];
        boolean inDoc = false, inBlock = false;
        for (int i = 0; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (inBlock) { if (t.contains("*/")) inBlock = false; continue; }
            if (t.startsWith("/*")) { inBlock = !t.contains("*/"); continue; }
            int delims = 0;
            Matcher m = DOC_DELIM.matcher(t);
            while (m.find()) delims++;
            if (inDoc) { if (delims % 2 == 1) inDoc = false; continue; }
            if (delims % 2 == 1) { inDoc = true; continue; }          // opening line of a docstring
            if (t.startsWith("\"\"\"") || t.startsWith("'''")) continue; // one-line docstring
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("//") || t.startsWith("--")
                    || t.equals("*") || t.startsWith("* ")) continue;
            code[i] = true;
        }
        return code;
    }

    private boolean isSourceFile(Path p) {
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot > 0 && !name.endsWith(".sql") && LANG.containsKey(name.substring(dot + 1));
    }

    private static boolean isTest(Path root, Path p) {
        String s = root.relativize(p).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return s.contains("/test/") || s.contains("/tests/") || s.contains("__tests__") || s.contains(".test.") || s.contains("_test.");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private Optional<SourceSnippet> snippet(Path root, Path file, int focus, String match) {
        try {
            if (Files.size(file) > props.maxFileBytes()) return Optional.empty();
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return Optional.empty();
            int f = Math.max(1, Math.min(focus, lines.size()));
            int start = Math.max(1, f - props.contextLines());
            int end = Math.min(lines.size(), f + props.contextLines());
            String rel = root.relativize(file).toString().replace('\\', '/');
            String name = file.getFileName().toString();
            String lang = LANG.getOrDefault(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT), "text");
            return Optional.of(new SourceSnippet(rel, start, end, f, lang, String.join("\n", lines.subList(start - 1, end)), match));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static boolean skipDir(Path root, Path d) {
        if (d.equals(root)) return false;
        String n = d.getFileName().toString();
        return SKIP_DIRS.contains(n) || n.startsWith(".");
    }

    private List<Path> walk(Path root, Predicate<Path> filter, int limit) {
        List<Path> out = new ArrayList<>();
        int[] seen = {0};
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    return skipDir(root, d) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (++seen[0] > MAX_FILES) return FileVisitResult.TERMINATE;
                    if (a.isRegularFile() && filter.test(f)) {
                        out.add(f);
                        if (out.size() >= limit) return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("Source walk stopped: {}", e.getMessage());
        }
        return out;
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v);
    }
}
