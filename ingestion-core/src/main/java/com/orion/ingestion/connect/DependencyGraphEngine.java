package com.orion.ingestion.connect;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import com.orion.ingestion.topology.service.TopologyGraphService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Infers "who calls whom" without assuming a language or framework: compose depends_on / links / aliases,
 * URLs and host names found in every environment variable, port heuristics, and live telemetry edges.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DependencyGraphEngine {

    public record Graph(Map<String, List<String>> adjacency, Map<String, String> serviceTypes) {}

    private record Scanned(Map<String, Set<String>> adjacency, Map<String, String> types,
                           Set<String> scope, Set<String> prefixes) {}

    // any scheme: http, jdbc:postgresql, redis, amqp, mongodb, kafka, tcp ...
    private static final Pattern URL = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://(?:[^/\\s:@]+(?::[^@\\s/]*)?@)?([a-zA-Z0-9_.-]+)(?::(\\d+))?");
    private static final Pattern HOST_PORT = Pattern.compile("^([A-Za-z0-9_.-]+)(?::(\\d+))?$");
    private static final Pattern HOST_KEY = Pattern.compile("(?i).*(HOST|HOSTNAME|URL|URI|SERVER|SERVERS|BROKER|BROKERS|ADDR|ADDRESS|ENDPOINT|DSN)$");
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "host.docker.internal");
    private static final Set<String> DATASTORES = Set.of("DATABASE", "CACHE", "QUEUE");
    private static final Map<Integer, String> DATA_PORTS = Map.of(5432, "DATABASE", 3306, "DATABASE", 27017, "DATABASE",
            6379, "CACHE", 11211, "CACHE", 5672, "QUEUE", 9092, "QUEUE", 4222, "QUEUE", 1883, "QUEUE");
    private static final Set<Integer> INGRESS_PORTS = Set.of(80, 443, 3000, 5173);
    private static final Set<Integer> API_PORTS = Set.of(8000, 8080, 5000, 9000);
    private static final List<Map.Entry<String, Pattern>> KEYWORDS = List.of(
            Map.entry("DATABASE", Pattern.compile("(?i)postgres|mysql|maria|mongo|oracle|mssql|sqlserver|cockroach|cassandra|clickhouse|influx|elasticsearch|opensearch|dynamodb")),
            Map.entry("CACHE", Pattern.compile("(?i)redis|valkey|memcache|keydb|dragonfly")),
            Map.entry("QUEUE", Pattern.compile("(?i)kafka|rabbit|amqp|nats|sqs|sns|pulsar|activemq|redpanda|mosquitto|mqtt|zookeeper")));
    private static final Pattern INGRESS_IMAGE = Pattern.compile("(?i)nginx|traefik|haproxy|envoy|caddy|kong|apisix|httpd");

    private final ProjectRepository projects;
    private final ConnectService connect;
    private final TopologyGraphService topology;
    private final Cache<String, Scanned> cache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(30)).maximumSize(50).build();

    /** project blank = every registered project. An unknown project name behaves like blank. */
    public Graph build(String project) {
        String key = project == null ? "" : project.trim();
        Scanned st = cache.get(key, this::scan);

        Map<String, String> canon = new HashMap<>();   // lower-case -> display name (compose name wins over telemetry spelling)
        Map<String, Set<String>> adj = new TreeMap<>();
        Function<String, String> node = n -> {
            String c = canon.computeIfAbsent(lc(n), k -> n);
            adj.computeIfAbsent(c, k -> new TreeSet<>());
            return c;
        };
        st.adjacency().forEach((src, outs) -> {
            String a = node.apply(src);
            for (String o : outs) {
                String b = node.apply(o);
                if (!a.equals(b)) adj.get(a).add(b);
            }
        });

        // live telemetry edges (Redis), limited to the project when one is selected
        try {
            boolean unscoped = st.scope().isEmpty();
            Map<String, Object> live = topology.getLiveTopology();
            if (live.get("edges") instanceof List<?> edges) {
                for (Object o : edges) {
                    if (!(o instanceof Map<?, ?> edge)) continue;
                    String src = String.valueOf(edge.get("source"));
                    String dst = String.valueOf(edge.get("target"));
                    if (unscoped || inScope(st, src) || inScope(st, dst)) {
                        String a = node.apply(src);
                        String b = node.apply(dst);
                        if (!a.equals(b)) adj.get(a).add(b);
                    }
                }
            }
            if (live.get("nodes") instanceof Collection<?> nodes) {
                for (Object n : nodes) if (unscoped || inScope(st, String.valueOf(n))) node.apply(String.valueOf(n));
            }
        } catch (Exception e) {
            log.debug("Live topology not merged into the dependency graph: {}", e.getMessage());
        }

        Map<String, String> types = new TreeMap<>();
        for (String n : adj.keySet()) types.put(n, st.types().getOrDefault(lc(n), guess(n)));
        // an API nobody calls that calls other services is the entry point (gateway / frontend)
        Set<String> hasCaller = new HashSet<>();
        adj.values().forEach(hasCaller::addAll);
        for (Map.Entry<String, Set<String>> e : adj.entrySet()) {
            if ("API".equals(types.get(e.getKey())) && !hasCaller.contains(e.getKey())
                    && e.getValue().stream().anyMatch(o -> !DATASTORES.contains(types.get(o)))) {
                types.put(e.getKey(), "INGRESS");
            }
        }

        Map<String, List<String>> out = new TreeMap<>();
        adj.forEach((k, v) -> out.put(k, List.copyOf(v)));
        return new Graph(out, types);
    }

    // static scan

    private Scanned scan(String project) {
        List<ProjectEntity> list = project.isEmpty() ? projects.findAll()
                : projects.findByName(project).map(List::of).orElse(List.of());
        Map<String, Set<String>> adj = new TreeMap<>();
        Map<String, String> types = new HashMap<>();
        Set<String> scope = new HashSet<>();
        Set<String> prefixes = new HashSet<>();

        for (ProjectEntity p : list) {
            prefixes.add(lc(p.getName()));
            scope.add(lc(p.getName()));
            Set<String> owned = new HashSet<>();
            if (p.getServices() != null) {
                for (String s : p.getServices().split(",")) {
                    if (!s.isBlank()) {
                        owned.add(lc(s.trim()));
                        scope.add(lc(s.trim()));
                    }
                }
            }
            ComposeModel model = load(p);
            boolean all = owned.isEmpty();
            if (all) model.services.keySet().forEach(n -> scope.add(lc(n)));

            for (ComposeModel.Svc s : model.services.values()) {
                types.putIfAbsent(lc(s.name()), classify(s));
                boolean srcIn = all || owned.contains(lc(s.name()));
                Set<String> outs = new TreeSet<>(s.dependsOn());
                refs(s, model, outs::add);
                outs.remove(s.name());
                if (srcIn) adj.computeIfAbsent(s.name(), k -> new TreeSet<>());
                for (String dst : outs) {
                    if (srcIn || owned.contains(lc(dst))) {
                        adj.computeIfAbsent(s.name(), k -> new TreeSet<>()).add(dst);
                        adj.computeIfAbsent(dst, k -> new TreeSet<>());
                    }
                }
            }
            // monitored services that are not in a compose file (bare processes) still get a node
            for (String o : owned) if (adj.keySet().stream().noneMatch(k -> lc(k).equals(o))) adj.put(o, new TreeSet<>());
        }
        return new Scanned(adj, types, scope, prefixes);
    }

    private ComposeModel load(ProjectEntity p) {
        if (p.getRepoPath() == null || p.getRepoPath().isBlank()) return ComposeModel.EMPTY;
        try {
            return ComposeModel.load(connect.resolve(p.getRepoPath()));
        } catch (RuntimeException e) {
            log.debug("Project {} is not reachable from the workspace: {}", p.getName(), e.getMessage());
            return ComposeModel.EMPTY;
        }
    }

    /** Every URL and every host-like variable of one service that points at another compose service. */
    private static void refs(ComposeModel.Svc s, ComposeModel model, Consumer<String> hit) {
        for (Map.Entry<String, String> e : s.env().entrySet()) {
            String v = e.getValue();
            if (v == null || v.isBlank()) continue;
            Matcher m = URL.matcher(v);
            while (m.find()) target(model, m.group(1), m.group(2), hit);
            if (HOST_KEY.matcher(e.getKey()).matches() && !v.contains("://")) {
                for (String tok : v.split("[,;\\s]+")) {
                    Matcher t = HOST_PORT.matcher(tok);
                    if (t.matches()) target(model, t.group(1), t.group(2), hit);
                }
            }
        }
    }

    private static void target(ComposeModel model, String host, String port, Consumer<String> hit) {
        String svc = model.resolve(host);
        if (svc == null && port != null && LOOPBACK.contains(host.toLowerCase(Locale.ROOT))) svc = model.byPublishedPort(port);
        if (svc != null) hit.accept(svc);
    }

    // classification

    static String classify(ComposeModel.Svc s) {
        String image = s.image() == null ? "" : s.image();
        String byImage = byKeyword(image);
        if (byImage != null) return byImage;
        if (INGRESS_IMAGE.matcher(image).find()) return "INGRESS";
        for (int p : s.ports()) if (DATA_PORTS.containsKey(p)) return DATA_PORTS.get(p);
        if (image.isEmpty() && s.buildContext() == null) {
            String byName = byKeyword(s.name());
            if (byName != null) return byName;
        }
        for (int p : s.ports()) if (INGRESS_PORTS.contains(p)) return "INGRESS";
        for (int p : s.ports()) if (API_PORTS.contains(p)) return "API";
        return s.buildContext() != null ? "API" : "UNKNOWN";
    }

    /** Types for services that only exist in telemetry (peer names such as "postgresql:orders_db"). */
    private static String guess(String name) {
        String k = byKeyword(name);
        return k != null ? k : "API";
    }

    private static String byKeyword(String text) {
        for (Map.Entry<String, Pattern> e : KEYWORDS) if (e.getValue().matcher(text).find()) return e.getKey();
        return null;
    }

    private static boolean inScope(Scanned st, String name) {
        String l = lc(name);
        if (st.scope().contains(l)) return true;
        for (String p : st.prefixes()) {
            if (l.length() > p.length() && l.startsWith(p) && "-_.:".indexOf(l.charAt(p.length())) >= 0) return true;
        }
        return false;
    }

    private static String lc(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
