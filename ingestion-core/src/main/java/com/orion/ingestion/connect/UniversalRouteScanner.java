package com.orion.ingestion.connect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import com.orion.ingestion.topology.service.TopologyGraphService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Four tiers, no language assumed: (1) OpenAPI/Swagger files, (2) route patterns per language and framework,
 * (3) reverse-proxy / gateway configs, (4) routes seen on real server spans (Redis).
 * Every route carries the tiers that found it: OpenAPI, Static, Proxy, Live.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UniversalRouteScanner {

    public record RouteEntry(String path, List<String> methods, List<String> sources) {}

    private record Raw(String service, String method, String path, String source) {}

    @FunctionalInterface
    private interface Emit {
        /** service == null: the service that owns the scanned file. */
        void accept(String service, String method, String path, String source);
    }

    private static final long MAX_FILE_BYTES = 400_000;
    private static final long MAX_SCAN_BYTES = 64L * 1024 * 1024;
    private static final Set<String> OPENAPI_NAMES = Set.of("openapi.json", "openapi.yaml", "openapi.yml",
            "swagger.json", "swagger.yaml", "swagger.yml");
    private static final Set<String> SOURCE_EXT = Set.of("java", "kt", "py", "go", "rs", "js", "mjs", "cjs", "ts",
            "jsx", "tsx", "cs", "rb", "php");
    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "delete", "patch", "head", "options");
    private static final List<String> SOURCE_ORDER = List.of("OpenAPI", "Static", "Proxy", "Live");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProjectRepository projects;
    private final ConnectService connect;
    private final TopologyGraphService topology;
    private final Cache<String, List<Raw>> cache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(60)).maximumSize(50).build();

    // API

    public Map<String, List<RouteEntry>> routes(String project) {
        String key = project == null ? "" : project.trim();
        List<Raw> raws = new ArrayList<>(cache.get(key, this::scan));
        Set<String> scope = scopeOf(key);
        if (scope != null) raws.forEach(r -> scope.add(r.service().toLowerCase(Locale.ROOT)));
        try {   // tier 4: routes observed on real traffic
            topology.getKnownRoutes().forEach((svc, list) -> {
                if (scope != null && !scope.contains(svc.toLowerCase(Locale.ROOT))) return;
                for (String r : list) raws.add(new Raw(svc, "", r, "Live"));
            });
        } catch (Exception e) {
            log.debug("Live routes unavailable: {}", e.getMessage());
        }
        return merge(raws);
    }

    private Set<String> scopeOf(String project) {
        if (project.isEmpty()) return null;
        return projects.findByName(project).map(p -> {
            Set<String> s = new HashSet<>();
            s.add(p.getName().toLowerCase(Locale.ROOT));
            if (p.getServices() != null) {
                for (String x : p.getServices().split(",")) if (!x.isBlank()) s.add(x.trim().toLowerCase(Locale.ROOT));
            }
            return s;
        }).orElse(null);
    }

    private static final class Acc {
        final String path;
        final Set<String> methods = new TreeSet<>();
        final Set<String> sources = new LinkedHashSet<>();

        Acc(String path) {
            this.path = path;
        }

        /** Confirmed by traffic first, then OpenAPI, code, live-only, and proxy prefixes last. */
        int rank() {
            if (sources.contains("Live") && (sources.contains("OpenAPI") || sources.contains("Static"))) return 0;
            if (sources.contains("OpenAPI")) return 1;
            if (sources.contains("Static")) return 2;
            if (sources.contains("Live")) return 3;
            return 4;
        }
    }

    private Map<String, List<RouteEntry>> merge(List<Raw> raws) {
        Map<String, String> canon = new HashMap<>();
        Map<String, Map<String, Acc>> by = new TreeMap<>();
        for (Raw r : raws) {
            if (r.service() == null || r.service().isBlank()) continue;
            String svc = canon.computeIfAbsent(r.service().toLowerCase(Locale.ROOT), k -> r.service());
            String path = join(r.path());
            Acc a = by.computeIfAbsent(svc, k -> new LinkedHashMap<>()).computeIfAbsent(path.toLowerCase(Locale.ROOT), k -> new Acc(path));
            if (!r.method().isBlank()) a.methods.add(r.method());
            a.sources.add(r.source());
        }
        Map<String, List<RouteEntry>> out = new TreeMap<>();
        by.forEach((svc, m) -> out.put(svc, m.values().stream()
                .sorted(Comparator.comparingInt(Acc::rank).thenComparing(x -> x.path))
                .limit(500)
                .map(a -> new RouteEntry(a.path, List.copyOf(a.methods),
                        a.sources.stream().sorted(Comparator.comparingInt(SOURCE_ORDER::indexOf)).toList()))
                .toList()));
        return out;
    }

    // scanning

    private List<Raw> scan(String project) {
        List<ProjectEntity> list = project.isEmpty() ? projects.findAll()
                : projects.findByName(project).map(List::of).orElse(List.of());
        List<Raw> out = new ArrayList<>();
        for (ProjectEntity p : list) {
            if (p.getRepoPath() == null || p.getRepoPath().isBlank()) continue;
            try {
                scanProject(p, connect.resolve(p.getRepoPath()), out);
            } catch (RuntimeException e) {
                log.debug("Route scan skipped for {}: {}", p.getName(), e.getMessage());
            }
        }
        return out;
    }

    private void scanProject(ProjectEntity p, Path root, List<Raw> out) {
        ComposeModel model = ComposeModel.load(root);
        Set<String> names = new LinkedHashSet<>();
        if (p.getServices() != null) for (String s : p.getServices().split(",")) if (!s.isBlank()) names.add(s.trim());
        names.addAll(model.services.keySet());
        Owner owner = new Owner(root, model, new ArrayList<>(names), p.getName());
        long[] budget = {MAX_SCAN_BYTES};

        for (Path f : ProjectTree.find(root, 12, 20_000, UniversalRouteScanner::interesting)) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            if (isTestPath(rel)) continue;
            String text = ProjectTree.read(f, MAX_FILE_BYTES);
            if (text == null) continue;
            budget[0] -= text.length();
            if (budget[0] < 0) break;
            String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
            String svc = owner.of(f);
            Emit emit = (s, m, path, src) -> out.add(new Raw(s == null ? svc : s, m, path, src));
            try {
                if (OPENAPI_NAMES.contains(name)) openApi(text, name, emit);                       // tier 1
                else if (isProxy(name, text)) proxy(name, text, model, emit);                      // tier 3
                else sourceRoutes(rel, name, text, emit);                                          // tier 2
            } catch (Exception e) {
                log.debug("Route extraction failed for {}: {}", rel, e.getMessage());
            }
        }
        for (ComposeModel.Svc s : model.services.values()) {   // Traefik labels on compose services
            s.labels().forEach((k, v) -> {
                if (!k.startsWith("traefik.http.routers.") || !k.endsWith(".rule")) return;
                Matcher m = TRAEFIK_RULE.matcher(v);
                while (m.find()) out.add(new Raw(s.name(), "", join(m.group(1)), "Proxy"));
            });
        }
    }

    private static boolean interesting(Path f) {
        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
        if (OPENAPI_NAMES.contains(n) || n.endsWith(".conf") || n.equals("caddyfile") || n.endsWith(".caddy")) return true;
        if ((n.contains("traefik") || n.startsWith("dynamic")) && (n.endsWith(".yml") || n.endsWith(".yaml"))) return true;
        int dot = n.lastIndexOf('.');
        return dot > 0 && SOURCE_EXT.contains(n.substring(dot + 1));
    }

    private static boolean isProxy(String name, String text) {
        return (name.endsWith(".conf") && text.contains("proxy_pass")) || name.equals("caddyfile") || name.endsWith(".caddy")
                || ((name.contains("traefik") || name.startsWith("dynamic")) && (name.endsWith(".yml") || name.endsWith(".yaml")));
    }

    private static boolean isTestPath(String rel) {
        String l = rel.toLowerCase(Locale.ROOT);
        for (String seg : l.split("/")) {
            if (Set.of("test", "tests", "__tests__", "spec", "specs", "e2e", "fixtures", "mocks").contains(seg)) return true;
        }
        return l.contains(".test.") || l.contains(".spec.") || l.contains("_test.") || l.contains("/test_");
    }

    /** Which service owns a file: its compose build context, else a folder named like a service, else the only service. */
    private static final class Owner {
        private final Path root;
        private final ComposeModel model;
        private final List<String> names;
        private final String project;

        Owner(Path root, ComposeModel model, List<String> names, String project) {
            this.root = root;
            this.model = model;
            this.names = names;
            this.project = project;
        }

        String of(Path file) {
            Path dir = file.getParent();
            String best = null;
            int depth = -1;
            for (ComposeModel.Svc s : model.services.values()) {
                Path ctx = s.buildContext();
                if (ctx != null && !ctx.equals(root) && dir.startsWith(ctx) && ctx.getNameCount() > depth) {
                    best = s.name();
                    depth = ctx.getNameCount();
                }
            }
            if (best != null) return best;
            Path rel = root.relativize(dir);
            for (int i = rel.getNameCount() - 1; i >= 0; i--) {
                String seg = rel.getName(i).toString();
                if (seg.isEmpty()) continue;
                String clean = seg.replaceAll("[^A-Za-z0-9_.-]", "-");
                for (String n : names) if (clean.equalsIgnoreCase(n)) return n;
            }
            return names.size() == 1 ? names.get(0) : project;
        }
    }

    // path normalisation

    private static final Pattern P_DJANGO = Pattern.compile("\\(\\?P<(\\w+)>[^)]*\\)");
    private static final Pattern P_BRACE = Pattern.compile("\\{(\\w+)[^}]*\\}");
    private static final Pattern P_ANGLE = Pattern.compile("<(?:[\\w.]+:)?(\\w+)>");
    private static final Pattern P_COLON = Pattern.compile("(?<=/):(\\w+)");
    private static final Pattern ARG_NAMED = Pattern.compile("(?:value|path)\\s*=\\s*[\\[{]?\\s*[\"']([^\"']*)[\"']");
    private static final Pattern ARG_FIRST = Pattern.compile("^\\s*[\\[{]?\\s*[\"'`]([^\"'`]*)[\"'`]");

    /** "/orders/:id", "/orders/<int:id>", "/orders/{id:\\d+}" -> "/orders/{id}"; prefixes are joined. */
    static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) if (p != null && !p.isBlank()) sb.append('/').append(p.trim());
        String s = sb.toString().replaceAll("/{2,}", "/");
        s = P_DJANGO.matcher(s).replaceAll("{$1}");
        s = P_BRACE.matcher(s).replaceAll("{$1}");
        s = P_ANGLE.matcher(s).replaceAll("{$1}");
        s = P_COLON.matcher(s).replaceAll("{$1}");
        s = s.replace("^", "").replace("$", "").replaceAll("/{2,}", "/");
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? "/" : s;
    }

    private static String pathArg(String args) {
        if (args == null) return "";
        Matcher m = ARG_NAMED.matcher(args);
        if (m.find()) return m.group(1);
        m = ARG_FIRST.matcher(args);
        return m.find() ? m.group(1) : "";
    }

    private static final Pattern BLOCK_COMMENT = Pattern.compile("(?ms)^\\s*/\\*.*?\\*/");
    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)^\\s*//.*$");

    /** Only whole-line comments: a "/*" inside a route string must survive. */
    private static String noComments(String t) {
        return LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(t).replaceAll(" ")).replaceAll("");
    }

    private static String block(String text, int open) {
        int depth = 1;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return text.substring(open, i);
        }
        return text.substring(open);
    }

    // tier 1: OpenAPI

    private static void openApi(String text, String fileName, Emit emit) throws IOException {
        Object doc = fileName.endsWith(".json") ? JSON.readValue(text, Object.class)
                : new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
        if (!(doc instanceof Map<?, ?> root) || !(root.get("paths") instanceof Map<?, ?> paths)) return;
        String base = basePath(root);
        for (Map.Entry<?, ?> e : paths.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> ops)) continue;
            String path = join(base, String.valueOf(e.getKey()));
            boolean any = false;
            for (Object op : ops.keySet()) {
                String m = String.valueOf(op).toLowerCase(Locale.ROOT);
                if (HTTP_METHODS.contains(m)) {
                    emit.accept(null, m.toUpperCase(Locale.ROOT), path, "OpenAPI");
                    any = true;
                }
            }
            if (!any) emit.accept(null, "", path, "OpenAPI");
        }
    }

    private static String basePath(Map<?, ?> root) {
        if (root.get("basePath") instanceof String b) return b;
        if (root.get("servers") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> s
                && s.get("url") instanceof String url) {
            try {
                String p = URI.create(url.replace("{", "").replace("}", "")).getPath();
                return p == null ? "" : p;
            } catch (IllegalArgumentException ignored) {
                // relative or templated server url: no base path
            }
        }
        return "";
    }

    // tier 3: proxies / gateways

    private static final Pattern URL_HOST = Pattern.compile("(?i)https?://([A-Za-z0-9_.-]+)");
    private static final Pattern NGX_SET = Pattern.compile("set\\s+\\$(\\w+)\\s+(https?://[^;\\s]+)");
    private static final Pattern NGX_UPSTREAM = Pattern.compile("upstream\\s+(\\S+)\\s*\\{([^}]*)\\}");
    private static final Pattern NGX_SERVER = Pattern.compile("server\\s+([A-Za-z0-9_.-]+)");
    private static final Pattern NGX_LOCATION = Pattern.compile("location\\s+(?:[=~^*]+\\s+)?(\\S+)\\s*\\{");
    private static final Pattern NGX_PASS = Pattern.compile("proxy_pass\\s+([^;\\s]+)");
    private static final Pattern CADDY_HANDLE = Pattern.compile("(?m)^\\s*(?:handle|handle_path|route)\\s+(/\\S*)\\s*\\{");
    private static final Pattern CADDY_PROXY = Pattern.compile("reverse_proxy\\s+(?:(/\\S+)\\s+)?(?:https?://)?([\\w.-]+)");
    private static final Pattern TRAEFIK_RULE = Pattern.compile("Path(?:Prefix)?\\(\\s*[`'\"]([^`'\"]+)[`'\"]");

    private static void proxy(String name, String text, ComposeModel model, Emit emit) {
        if (name.endsWith(".conf")) nginx(text, model, emit);
        else if (name.equals("caddyfile") || name.endsWith(".caddy")) caddy(text, model, emit);
        else traefikFile(text, model, emit);
    }

    private static void nginx(String text, ComposeModel model, Emit emit) {
        Map<String, String> vars = new HashMap<>();
        Matcher s = NGX_SET.matcher(text);
        while (s.find()) vars.put(s.group(1), s.group(2));
        Map<String, String> upstreams = new HashMap<>();
        Matcher u = NGX_UPSTREAM.matcher(text);
        while (u.find()) {
            Matcher sv = NGX_SERVER.matcher(u.group(2));
            if (sv.find()) upstreams.put(u.group(1), sv.group(1));
        }
        Matcher loc = NGX_LOCATION.matcher(text);
        while (loc.find()) {
            String path = loc.group(1);
            if (path.contains("(") || path.contains("\\") || path.contains("$")) continue;   // regex locations
            Matcher pass = NGX_PASS.matcher(block(text, loc.end()));
            if (!pass.find()) continue;
            String target = pass.group(1);
            if (target.startsWith("$")) target = vars.getOrDefault(target.substring(1), "");
            Matcher h = URL_HOST.matcher(target);
            if (!h.find()) continue;
            String host = upstreams.getOrDefault(h.group(1), h.group(1));
            emit.accept(model.resolveOr(host), "", join(path), "Proxy");
        }
    }

    private static void caddy(String text, ComposeModel model, Emit emit) {
        Matcher h = CADDY_HANDLE.matcher(text);
        while (h.find()) {
            Matcher p = CADDY_PROXY.matcher(block(text, h.end()));
            if (p.find()) emit.accept(model.resolveOr(p.group(2)), "", join(h.group(1)), "Proxy");
        }
        Matcher p = CADDY_PROXY.matcher(text);
        while (p.find()) if (p.group(1) != null) emit.accept(model.resolveOr(p.group(2)), "", join(p.group(1)), "Proxy");
    }

    private static Map<?, ?> asMap(Object o) {
        return o instanceof Map<?, ?> m ? m : Collections.emptyMap();
    }

    private static void traefikFile(String text, ComposeModel model, Emit emit) {
        Object doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
        Map<?, ?> http = asMap(asMap(doc).get("http"));
        Map<?, ?> services = asMap(http.get("services"));
        for (Object r : asMap(http.get("routers")).values()) {
            Map<?, ?> router = asMap(r);
            String host = null;
            Object servers = asMap(asMap(services.get(String.valueOf(router.get("service")))).get("loadBalancer")).get("servers");
            if (servers instanceof List<?> l && !l.isEmpty() && asMap(l.get(0)).get("url") instanceof String url) {
                Matcher h = URL_HOST.matcher(url);
                if (h.find()) host = h.group(1);
            }
            Matcher rule = TRAEFIK_RULE.matcher(String.valueOf(router.get("rule")));
            while (rule.find()) emit.accept(host == null ? null : model.resolveOr(host), "", join(rule.group(1)), "Proxy");
        }
    }

    // tier 2: source code, per language

    private static void sourceRoutes(String rel, String name, String text, Emit emit) {
        String ext = name.substring(name.lastIndexOf('.') + 1);
        switch (ext) {
            case "java", "kt" -> jvm(text, emit, false);
            case "py" -> python(text, emit);
            case "go" -> golang(text, emit);
            case "rs" -> rust(text, emit);
            case "js", "mjs", "cjs", "ts", "jsx", "tsx" -> node(rel, name, text, emit);
            case "cs" -> dotnet(text, emit);
            case "rb" -> ruby(name, text, emit);
            case "php" -> php(rel, text, emit);
            default -> { }
        }
    }

    // Java / Kotlin: Spring, JAX-RS / Quarkus, Micronaut (and NestJS decorators through ts = true)
    private static final Pattern CLASS_KW = Pattern.compile("\\b(?:class|interface|object)\\s+\\w+");
    private static final Pattern CLASS_ANN = Pattern.compile("@(RequestMapping|Controller|Path|Route)\\s*\\(([^)]*)\\)");
    private static final Pattern VERB_ANN = Pattern.compile("@(Get|Post|Put|Delete|Patch|Head|Options|All)(?:Mapping)?\\b\\s*(?:\\(([^)]*)\\))?");
    private static final Pattern REQ_MAP = Pattern.compile("@RequestMapping\\s*\\(([^)]*)\\)");
    private static final Pattern REQ_METHOD = Pattern.compile("RequestMethod\\.(\\w+)");
    private static final Pattern JAXRS = Pattern.compile("@(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\b(?!\\s*\\()");
    private static final Pattern JAXRS_PATH = Pattern.compile("@Path\\s*\\(\\s*\"([^\"]*)\"");
    private static final Pattern SIGNATURE_END = Pattern.compile("\\)\\s*\\{");

    private static void jvm(String raw, Emit emit, boolean ts) {
        if (raw.contains("@FeignClient")) return;   // client interfaces use the same annotations for OUTBOUND calls
        String text = noComments(raw);
        Matcher kw = CLASS_KW.matcher(text);
        int classAt = kw.find() ? kw.start() : 0;
        String prefix = "";
        Matcher ca = CLASS_ANN.matcher(text);
        while (ca.find() && ca.start() < classAt) {
            String cand = pathArg(ca.group(2));
            if ("Controller".equals(ca.group(1)) && !ts && !cand.startsWith("/")) continue;   // Spring bean name, not a path
            prefix = cand;
        }
        Matcher v = VERB_ANN.matcher(text);
        while (v.find()) {
            if (v.start() < classAt) continue;
            String m = v.group(1).equalsIgnoreCase("all") ? "ANY" : v.group(1).toUpperCase(Locale.ROOT);
            emit.accept(null, m, join(prefix, pathArg(v.group(2))), "Static");
        }
        Matcher r = REQ_MAP.matcher(text);
        while (r.find()) {
            if (r.start() < classAt) continue;
            Matcher mm = REQ_METHOD.matcher(r.group(1));
            emit.accept(null, mm.find() ? mm.group(1) : "ANY", join(prefix, pathArg(r.group(1))), "Static");
        }
        Matcher j = JAXRS.matcher(text);
        while (j.find()) {
            if (j.start() < classAt) continue;
            emit.accept(null, j.group(1), join(prefix, nearbyPath(text, j.start(), j.end())), "Static");
        }
    }

    /** JAX-RS puts @Path before or after the verb annotation. */
    private static String nearbyPath(String text, int start, int end) {
        String after = text.substring(end, Math.min(text.length(), end + 160));
        Matcher sig = SIGNATURE_END.matcher(after);
        if (sig.find()) after = after.substring(0, sig.start() + 1);
        Matcher stop = JAXRS.matcher(after);
        if (stop.find()) after = after.substring(0, stop.start());
        Matcher m = JAXRS_PATH.matcher(after);
        if (m.find()) return m.group(1);
        String before = text.substring(Math.max(0, start - 120), start);
        int cut = Math.max(before.lastIndexOf("}\n"), before.lastIndexOf("}\r\n"));
        if (cut >= 0) before = before.substring(cut);
        String found = "";
        m = JAXRS_PATH.matcher(before);
        while (m.find()) found = m.group(1);
        return found;
    }

    // Python: FastAPI, Litestar, Flask, Blueprint, Django, DRF routers, aiohttp
    private static final Pattern PY_PREFIX = Pattern.compile("(?:url_prefix|prefix)\\s*=\\s*[\"']([^\"']*)[\"']");
    private static final Pattern PY_ROUTER = Pattern.compile("(\\w+)\\s*=\\s*(?:\\w+\\.)?(?:APIRouter|Blueprint|Router)\\s*\\(([^)]*)\\)");
    private static final Pattern PY_INCLUDE = Pattern.compile("include_router\\(\\s*(?:\\w+\\.)?(\\w+)[^)]*?prefix\\s*=\\s*[\"']([^\"']*)[\"']");
    private static final Pattern PY_DECOR = Pattern.compile("@(\\w+)\\.(get|post|put|delete|patch|head|options|websocket)\\(\\s*[\"']([^\"']*)[\"']");
    private static final Pattern PY_FLASK = Pattern.compile("@(\\w+)\\.route\\(\\s*[\"']([^\"']*)[\"']([^)]*)\\)");
    private static final Pattern VERBS_QUOTED = Pattern.compile("[\"'](GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern PY_DJANGO = Pattern.compile("(?<![\\w.])(?:re_)?path\\(\\s*r?[\"']([^\"']*)[\"']\\s*,\\s*(?!include\\b)");
    private static final Pattern PY_DRF = Pattern.compile("\\.register\\(\\s*r?[\"']([^\"']+)[\"']");
    private static final Pattern PY_AIO = Pattern.compile("(?:\\bweb\\.|\\.add_)(get|post|put|delete|patch)\\(\\s*[\"'](/[^\"']*)[\"']");

    private static void python(String text, Emit emit) {
        Map<String, String> prefixes = new HashMap<>();
        Matcher rt = PY_ROUTER.matcher(text);
        while (rt.find()) {
            Matcher pm = PY_PREFIX.matcher(rt.group(2));
            if (pm.find()) prefixes.put(rt.group(1), pm.group(1));
        }
        Matcher inc = PY_INCLUDE.matcher(text);
        while (inc.find()) prefixes.merge(inc.group(1), inc.group(2), (old, extra) -> extra + old);
        Matcher d = PY_DECOR.matcher(text);
        while (d.find()) emit.accept(null, d.group(2).toUpperCase(Locale.ROOT), join(prefixes.get(d.group(1)), d.group(3)), "Static");
        Matcher f = PY_FLASK.matcher(text);
        while (f.find()) {
            Matcher mm = VERBS_QUOTED.matcher(f.group(3));
            boolean any = false;
            while (mm.find()) {
                emit.accept(null, mm.group(1).toUpperCase(Locale.ROOT), join(prefixes.get(f.group(1)), f.group(2)), "Static");
                any = true;
            }
            if (!any) emit.accept(null, "GET", join(prefixes.get(f.group(1)), f.group(2)), "Static");
        }
        if (text.contains("urlpatterns")) {
            Matcher dj = PY_DJANGO.matcher(text);
            while (dj.find()) emit.accept(null, "ANY", join(dj.group(1)), "Static");
            Matcher drf = PY_DRF.matcher(text);
            while (drf.find()) {
                emit.accept(null, "ANY", join(drf.group(1)), "Static");
                emit.accept(null, "ANY", join(drf.group(1), "{pk}"), "Static");
            }
        }
        Matcher a = PY_AIO.matcher(text);
        while (a.find()) emit.accept(null, a.group(1).toUpperCase(Locale.ROOT), join(a.group(2)), "Static");
    }

    // Go: Gin, Echo, Chi, Fiber, Gorilla Mux, net/http (incl. "GET /path" patterns)
    private static final Pattern GO_GROUP = Pattern.compile("(\\w+)\\s*:?=\\s*(\\w+)\\.Group\\(\\s*\"([^\"]*)\"");
    private static final Pattern GO_ROUTE = Pattern.compile("\\b(\\w+)\\.(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS|Get|Post|Put|Delete|Patch|Head|Options|Any|ANY)\\(\\s*\"(/[^\"]*)\"");
    private static final Pattern GO_HANDLE = Pattern.compile("\\.(?:HandleFunc|Handle)\\(\\s*\"([^\"]*)\"");
    private static final Pattern GO_METHODS = Pattern.compile("\\.Methods\\(\\s*\"(\\w+)\"");
    private static final Pattern METHOD_PATH = Pattern.compile("^([A-Z]+)\\s+(/.*)$");

    private static void golang(String text, Emit emit) {
        Map<String, String> groups = new HashMap<>();
        Matcher g = GO_GROUP.matcher(text);
        while (g.find()) groups.put(g.group(1), join(groups.get(g.group(2)), g.group(3)));
        Matcher r = GO_ROUTE.matcher(text);
        while (r.find()) emit.accept(null, r.group(2).toUpperCase(Locale.ROOT), join(groups.get(r.group(1)), r.group(3)), "Static");
        Matcher h = GO_HANDLE.matcher(text);
        while (h.find()) {
            String p = h.group(1);
            String method = "ANY";
            Matcher mp = METHOD_PATH.matcher(p);
            if (mp.matches()) {
                method = mp.group(1);
                p = mp.group(2);
            } else if (!p.startsWith("/")) {
                continue;
            }
            int eol = text.indexOf('\n', h.end());
            Matcher mm = GO_METHODS.matcher(text.substring(h.end(), eol < 0 ? text.length() : eol));
            if (mm.find()) method = mm.group(1).toUpperCase(Locale.ROOT);
            emit.accept(null, method, join(p), "Static");
        }
    }

    // Rust: Actix-web, Rocket (attributes), Axum / Actix (.route / resource)
    private static final Pattern RS_ATTR = Pattern.compile("#\\[(get|post|put|delete|patch|head|options)\\s*\\(\\s*\"([^\"]*)\"");
    private static final Pattern RS_ROUTE = Pattern.compile("\\.route\\(\\s*\"([^\"]*)\"\\s*,([^;]{0,200})");
    private static final Pattern RS_RESOURCE = Pattern.compile("resource\\(\\s*\"([^\"]*)\"\\s*\\)([^;]{0,200})");
    private static final Pattern RS_VERB = Pattern.compile("\\b(get|post|put|delete|patch|head|options)\\s*\\(");

    private static void rust(String text, Emit emit) {
        Matcher a = RS_ATTR.matcher(text);
        while (a.find()) emit.accept(null, a.group(1).toUpperCase(Locale.ROOT), join(a.group(2)), "Static");
        for (Pattern p : List.of(RS_ROUTE, RS_RESOURCE)) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                String window = m.group(2);
                int next = window.indexOf(".route(");
                if (next >= 0) window = window.substring(0, next);
                Matcher v = RS_VERB.matcher(window);
                boolean any = false;
                while (v.find()) {
                    emit.accept(null, v.group(1).toUpperCase(Locale.ROOT), join(m.group(1)), "Static");
                    any = true;
                }
                if (!any) emit.accept(null, "ANY", join(m.group(1)), "Static");
            }
        }
    }

    // Node / TypeScript: Express, Koa-router, Fastify, Hono, NestJS, Next.js file routes
    private static final Set<String> HTTP_CLIENTS = Set.of("axios", "http", "https", "request", "superagent", "got", "ky",
            "client", "fetch", "cy", "agent", "session", "instance", "apiclient", "$http", "supertest");
    private static final Pattern JS_ROUTE = Pattern.compile("\\b(\\w+)\\.(get|post|put|delete|patch|head|options|all)\\(\\s*['\"`](/[^'\"`]*)['\"`]");
    private static final Pattern JS_USE = Pattern.compile("\\.use\\(\\s*['\"`](/[^'\"`]*)['\"`]\\s*,\\s*(?:\\w+\\.)?(\\w+)");
    private static final Pattern JS_FASTIFY = Pattern.compile("method\\s*:\\s*['\"`](\\w+)['\"`]\\s*,\\s*url\\s*:\\s*['\"`](/[^'\"`]*)['\"`]");
    private static final Pattern NEXT_VERB = Pattern.compile("export\\s+(?:async\\s+)?(?:function|const)\\s+(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\b");
    private static final String NEXT_PARAM = "\\[+(?:\\.\\.\\.)?(\\w+)\\]+";

    private static void node(String rel, String name, String text, Emit emit) {
        nextRoute(rel, text, emit);
        if (name.endsWith(".jsx") || name.endsWith(".tsx") || name.endsWith(".d.ts")) return;   // browser code
        if (text.contains("@Controller(")) jvm(text, emit, true);
        Map<String, String> prefixes = new HashMap<>();
        Matcher u = JS_USE.matcher(text);
        while (u.find()) prefixes.put(u.group(2), u.group(1));
        Matcher r = JS_ROUTE.matcher(text);
        while (r.find()) {
            if (HTTP_CLIENTS.contains(r.group(1).toLowerCase(Locale.ROOT))) continue;   // outbound call, not a route
            String m = r.group(2).equals("all") ? "ANY" : r.group(2).toUpperCase(Locale.ROOT);
            emit.accept(null, m, join(prefixes.get(r.group(1)), r.group(3)), "Static");
        }
        Matcher f = JS_FASTIFY.matcher(text);
        while (f.find()) emit.accept(null, f.group(1).toUpperCase(Locale.ROOT), join(f.group(2)), "Static");
    }

    private static void nextRoute(String rel, String text, Emit emit) {
        String[] seg = rel.split("/");
        String stem = seg[seg.length - 1].replaceFirst("\\.[^.]+$", "");
        for (int i = 0; i < seg.length - 1; i++) {
            boolean app = seg[i].equals("app");
            boolean pages = seg[i].equals("pages") && i + 1 < seg.length - 1 && seg[i + 1].equals("api");
            if (!app && !pages) continue;
            StringBuilder p = new StringBuilder();
            for (int k = i + 1; k < seg.length - 1; k++) {
                String s = seg[k];
                if ((s.startsWith("(") && s.endsWith(")")) || s.startsWith("@")) continue;
                p.append('/').append(s.replaceAll(NEXT_PARAM, "{$1}"));
            }
            if (app && stem.equals("route")) {
                Matcher v = NEXT_VERB.matcher(text);
                while (v.find()) emit.accept(null, v.group(1), join(p.toString()), "Static");
            } else if (app && stem.equals("page") && text.contains("export default")) {
                emit.accept(null, "GET", join(p.toString()), "Static");
            } else if (pages && !stem.startsWith("_") && text.contains("export default")) {
                emit.accept(null, "ANY", join(p.toString(), stem.equals("index") ? "" : stem.replaceAll(NEXT_PARAM, "{$1}")), "Static");
            }
            return;
        }
    }

    // C# / .NET: controllers ([Route], [HttpGet]) and Minimal APIs (MapGet, MapGroup)
    private static final Pattern CS_CLASS = Pattern.compile("public\\s+(?:abstract\\s+|sealed\\s+|partial\\s+)*class\\s+(\\w+)");
    private static final Pattern CS_ROUTE = Pattern.compile("\\[Route\\(\\s*\"([^\"]*)\"\\s*\\)\\]");
    private static final Pattern CS_HTTP = Pattern.compile("\\[Http(Get|Post|Put|Delete|Patch|Head|Options)(?:\\(\\s*\"([^\"]*)\"\\s*\\))?\\]");
    private static final Pattern CS_MIN = Pattern.compile("\\b(\\w+)\\.Map(Get|Post|Put|Delete|Patch)\\(\\s*\"([^\"]*)\"");
    private static final Pattern CS_GROUP = Pattern.compile("(\\w+)\\s*=\\s*\\w+\\.MapGroup\\(\\s*\"([^\"]*)\"");

    private static void dotnet(String raw, Emit emit) {
        String text = noComments(raw);
        String prefix = "";
        int classAt = 0;
        Matcher cls = CS_CLASS.matcher(text);
        if (cls.find()) {
            classAt = cls.start();
            Matcher rt = CS_ROUTE.matcher(text.substring(Math.max(0, classAt - 400), classAt));
            while (rt.find()) prefix = rt.group(1);
            prefix = prefix.replace("[controller]", cls.group(1).replaceAll("Controller$", "").toLowerCase(Locale.ROOT));
        }
        Matcher h = CS_HTTP.matcher(text);
        while (h.find()) emit.accept(null, h.group(1).toUpperCase(Locale.ROOT), join(prefix, h.group(2)), "Static");
        Map<String, String> groups = new HashMap<>();
        Matcher g = CS_GROUP.matcher(text);
        while (g.find()) groups.put(g.group(1), g.group(2));
        Matcher m = CS_MIN.matcher(text);
        while (m.find()) emit.accept(null, m.group(2).toUpperCase(Locale.ROOT), join(groups.get(m.group(1)), m.group(3)), "Static");
    }

    // Ruby: Rails routes.rb (namespace / scope / resources nesting) and Sinatra
    private static final Pattern RB_VERB = Pattern.compile("(?m)^\\s*(get|post|put|patch|delete|options|head)\\s+['\"](/[^'\"]*)['\"]");
    private static final Pattern RAILS_NS = Pattern.compile("^(?:namespace|scope)\\s*\\(?\\s*(?::|['\"]/?)(\\w[\\w/-]*)['\"]?.*\\bdo\\b");
    private static final Pattern RAILS_RES = Pattern.compile("^(resources?)\\s+:(\\w+)");
    private static final Pattern RAILS_VERB = Pattern.compile("^(get|post|put|patch|delete)\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern RAILS_DO = Pattern.compile("\\bdo(\\s*\\|[^|]*\\|)?\\s*$");

    private static void ruby(String name, String text, Emit emit) {
        if (name.equals("routes.rb")) {
            rails(text, emit);
        } else if (text.contains("Sinatra")) {
            Matcher m = RB_VERB.matcher(text);
            while (m.find()) emit.accept(null, m.group(1).toUpperCase(Locale.ROOT), join(m.group(2)), "Static");
        }
    }

    private static void rails(String text, Emit emit) {
        Deque<String> stack = new ArrayDeque<>();
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.equals("end")) {
                if (!stack.isEmpty()) stack.removeLast();
                continue;
            }
            String prefix = String.join("", stack);
            boolean opens = RAILS_DO.matcher(line).find();
            Matcher ns = RAILS_NS.matcher(line);
            if (ns.find()) {
                stack.addLast("/" + ns.group(1));
                continue;
            }
            Matcher res = RAILS_RES.matcher(line);
            if (res.find()) {
                String base = join(prefix, res.group(2));
                boolean plural = res.group(1).equals("resources");
                String member = plural ? base + "/{id}" : base;
                if (plural) {
                    emit.accept(null, "GET", base, "Static");
                    emit.accept(null, "POST", base, "Static");
                } else {
                    emit.accept(null, "POST", base, "Static");
                }
                for (String m : List.of("GET", "PUT", "PATCH", "DELETE")) emit.accept(null, m, member, "Static");
                if (opens) stack.addLast("/" + res.group(2) + "/{" + res.group(2).replaceAll("s$", "") + "_id}");
                continue;
            }
            Matcher v = RAILS_VERB.matcher(line);
            if (v.find()) emit.accept(null, v.group(1).toUpperCase(Locale.ROOT), join(prefix, v.group(2)), "Static");
            else if (line.equals("root") || line.startsWith("root ")) emit.accept(null, "GET", join(prefix, "/"), "Static");
            if (opens) stack.addLast("");   // member / collection / constraints blocks do not change the path
        }
    }

    // PHP: Laravel (routes/api.php prefix, prefix groups, resources), Slim, Symfony attributes / annotations
    private static final Pattern PHP_ROUTE = Pattern.compile("Route::(get|post|put|patch|delete|any|options)\\(\\s*['\"]([^'\"]*)['\"]");
    private static final Pattern PHP_RES = Pattern.compile("Route::(?:api)?[rR]esource\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern PHP_PREFIX1 = Pattern.compile("prefix\\(\\s*['\"]([^'\"]*)['\"]\\s*\\)");
    private static final Pattern PHP_PREFIX2 = Pattern.compile("['\"]prefix['\"]\\s*=>\\s*['\"]([^'\"]*)['\"]");
    private static final Pattern PHP_SLIM = Pattern.compile("\\$\\w+->(get|post|put|patch|delete)\\(\\s*['\"](/[^'\"]*)['\"]");
    private static final Pattern PHP_SYMFONY = Pattern.compile("(?:#\\[|@)Route\\(\\s*['\"]([^'\"]*)['\"]([^)\\]]*)");

    private static void php(String rel, String raw, Emit emit) {
        String text = noComments(raw);
        String base = rel.endsWith("routes/api.php") ? "/api" : "";
        Deque<String> stack = new ArrayDeque<>();
        for (String l : text.split("\\R")) {
            String line = l.trim();
            if (line.matches("^\\}\\)\\s*;?$")) {
                if (!stack.isEmpty()) stack.removeLast();
                continue;
            }
            String prefix = base + String.join("", stack);
            if (line.contains("group(")) {
                Matcher p1 = PHP_PREFIX1.matcher(line);
                Matcher p2 = PHP_PREFIX2.matcher(line);
                stack.addLast(p1.find() ? "/" + p1.group(1) : p2.find() ? "/" + p2.group(1) : "");
                continue;
            }
            Matcher rt = PHP_ROUTE.matcher(line);
            if (rt.find()) emit.accept(null, rt.group(1).toUpperCase(Locale.ROOT), join(prefix, rt.group(2)), "Static");
            Matcher rs = PHP_RES.matcher(line);
            if (rs.find()) {
                String res = join(prefix, rs.group(1));
                emit.accept(null, "GET", res, "Static");
                emit.accept(null, "POST", res, "Static");
                for (String m : List.of("GET", "PUT", "PATCH", "DELETE")) emit.accept(null, m, join(res, "{id}"), "Static");
            }
            Matcher sl = PHP_SLIM.matcher(line);
            if (sl.find()) emit.accept(null, sl.group(1).toUpperCase(Locale.ROOT), join(sl.group(2)), "Static");
        }
        Matcher kw = CLASS_KW.matcher(text);
        int classAt = kw.find() ? kw.start() : 0;
        String sPrefix = "";
        Matcher s = PHP_SYMFONY.matcher(text);
        while (s.find()) {
            if (s.start() < classAt) {
                sPrefix = s.group(1);
                continue;
            }
            Matcher mm = VERBS_QUOTED.matcher(s.group(2));
            emit.accept(null, mm.find() ? mm.group(1).toUpperCase(Locale.ROOT) : "ANY", join(sPrefix, s.group(1)), "Static");
        }
    }
}
