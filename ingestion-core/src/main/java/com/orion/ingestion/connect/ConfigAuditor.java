package com.orion.ingestion.connect;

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

import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read-only static checks of the compose files of connected projects. Findings close themselves once the problem is gone. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigAuditor {

    private static final String LOCK = "orion:lock:config-audit";
    private static final Set<String> DATA = Set.of("DATABASE", "CACHE", "QUEUE");
    private static final Pattern SECRET_KEY = Pattern.compile("(?i).*(PASSWORD|PASSWD|SECRET|TOKEN|API_?KEY|ACCESS_?KEY|PRIVATE_?KEY).*");
    private static final Pattern NOT_A_VALUE = Pattern.compile("(?i).*(_FILE|_PATH|_URL|_URI|_NAME|_ID|_ENABLED)$");

    private final ProjectRepository projects;
    private final ConnectService connect;
    private final FindingAggregator aggregator;
    private final DockerProperties docker;
    private final StringRedisTemplate redis;

    @Value("${orion.config-audit.enabled:true}") private boolean enabled;
    @Value("${orion.config-audit.interval-ms:120000}") private long intervalMs;
    @Value("${orion.config-audit.strict:false}") private boolean strict;   // opt-in lint: restart policy + memory limits

    @Scheduled(fixedDelayString = "${orion.config-audit.interval-ms:120000}", initialDelay = 30_000)
    public void run() {
        if (!enabled) return;
        try {
            // not released on purpose: the lock expires before the next tick, so one replica audits per interval
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK, "1", Duration.ofMillis((long) (intervalMs * 0.8))))) return;
            for (ProjectEntity p : projects.findAll()) {
                if (docker.hiddenProjects().contains(p.getName()) || p.getRepoPath() == null || p.getRepoPath().isBlank()) continue;
                try {
                    List<Detection> found = audit(p);
                    if (!found.isEmpty()) aggregator.record(found);
                } catch (RuntimeException e) {
                    log.debug("Config audit skipped for {}: {}", p.getName(), e.getMessage());   // folder not mounted, unreadable...
                }
            }
        } catch (Exception e) {
            log.warn("Config audit failed: {}", e.getMessage());
        }
    }

    List<Detection> audit(ProjectEntity p) {
        ComposeModel model = ComposeModel.load(connect.resolve(p.getRepoPath()));
        List<Detection> out = new ArrayList<>();
        Map<String, List<String>> secrets = new TreeMap<>();
        Map<String, List<String>> hostPorts = new TreeMap<>();
        List<String> floating = new ArrayList<>();
        Map<String, String> floatingImages = new LinkedHashMap<>();
        String floatingFile = null;
        List<String> noRestart = new ArrayList<>();
        List<String> noMemoryLimit = new ArrayList<>();

        for (ComposeModel.Svc s : model.all) {
            String type = DependencyGraphEngine.classify(s);
            boolean datastore = DATA.contains(type);
            // stable for existing findings: only a duplicate name from another file gets the file in its key
            String id = model.services.get(s.name()) == s ? s.name() : s.file() + "|" + s.name();

            List<Integer> open = datastore ? publicPorts(s.raw().get("ports")) : List.of();
            if (!open.isEmpty()) {
                out.add(issue(p, s.name(), "exposed:" + id, FindingSeverity.HIGH, "exposed-datastore",
                        s.name() + " (" + type.toLowerCase(Locale.ROOT) + ") is published on every network interface",
                        "Port " + open + " of '" + s.name() + "' is reachable from the whole network, not only from this machine. "
                                + "Databases and brokers with default credentials are scanned and attacked within hours.",
                        "Bind the port to loopback, or drop the mapping and let other services reach it by name on the Docker network.",
                        "services:\n  " + s.name() + ":\n    ports:\n      - \"127.0.0.1:" + open.get(0) + ":<container port>\"\n", s.file()));
            }

            if (!datastore) {
                for (String dep : s.dependsOn()) {
                    ComposeModel.Svc d = model.find(s.file(), dep);   // the dependency of THIS file, not of another one
                    if (d == null || !DATA.contains(DependencyGraphEngine.classify(d))) continue;
                    if (!"service_started".equals(condition(s.raw().get("depends_on"), dep))) continue;
                    out.add(issue(p, s.name(), "order:" + id + "->" + dep, FindingSeverity.MEDIUM, "start-order",
                            s.name() + " can start before " + dep + " accepts connections",
                            "depends_on only waits for the container to START, not to be READY. The first requests (or the app's startup) fail with connection refused until " + dep + " is up.",
                            "Give " + dep + " a health check and make " + s.name() + " wait for service_healthy.",
                            healthSnippet(d, s.name()), s.file(), "dependency", dep));
                }
            }

            if ("true".equalsIgnoreCase(String.valueOf(s.raw().get("privileged")))) {
                out.add(issue(p, s.name(), "privileged:" + id, FindingSeverity.HIGH, "privileged",
                        s.name() + " runs privileged",
                        "A privileged container has almost full access to the host. A bug or compromise in it is a host compromise.",
                        "Drop privileged and add only the capability or device the service really needs.",
                        "services:\n  " + s.name() + ":\n    privileged: false\n    cap_add: [<only what is needed>]\n", s.file()));
            }
            if (mountsDockerSocket(s.raw().get("volumes")) && (s.image() == null || !s.image().contains("socket-proxy"))) {
                out.add(issue(p, s.name(), "docker-sock:" + id, FindingSeverity.MEDIUM, "docker-socket",
                        s.name() + " mounts the Docker socket",
                        "Whoever controls this container controls every container on the host, even when the mount is read-only.",
                        "If it is intended, put a filtered docker-socket-proxy in front of it. Otherwise remove the mount.", null, s.file()));
            }

            List<String> keys = literalSecrets(s.raw().get("environment"));
            if (!keys.isEmpty()) secrets.merge(s.name(), keys, (a, b) -> { List<String> m = new ArrayList<>(a); m.addAll(b); return m; });
            if (floating(s.image())) {
                floating.add(s.name());
                floatingImages.put(s.name(), s.image());
                if (floatingFile == null) floatingFile = s.file();
            }
            if (strict) {
                if (!hasRestartPolicy(s.raw())) noRestart.add(s.name());
                if (!hasMemoryLimit(s.raw())) noMemoryLimit.add(s.name());
            }
            for (int port : s.published()) hostPorts.computeIfAbsent(s.file() + "|" + port, k -> new ArrayList<>()).add(s.name());
        }

        hostPorts.forEach((k, names) -> {
            if (names.size() < 2) return;
            String port = k.substring(k.lastIndexOf('|') + 1);
            out.add(issue(p, p.getName(), "port-conflict:" + k, FindingSeverity.HIGH, "port-conflict",
                    "Host port " + port + " is published by " + names.size() + " services",
                    names + " all publish host port " + port + ", so docker compose cannot start them together.",
                    "Give each service its own host port.", null, k.substring(0, k.lastIndexOf('|')), "services", names));
        });
        if (!secrets.isEmpty()) {
            out.add(issue(p, p.getName(), "plaintext-secrets", FindingSeverity.MEDIUM, "plaintext-secrets",
                    secrets.size() + " service(s) keep secrets as literals in the compose file",
                    "Literal passwords and tokens end up in Git, in docker inspect and in CI logs. Variables: " + secrets,
                    "Reference variables from an untracked .env file (${DB_PASSWORD}) or use Docker secrets.",
                    perService(secrets.keySet(), n -> "    environment:\n" + secrets.get(n).stream()
                            .map(k -> "      " + k + ": ${" + k + ":?set it in .env}\n").collect(Collectors.joining())),
                    null, "services", secrets));
        }
        if (!floating.isEmpty()) {
            out.add(issue(p, p.getName(), "floating-tags", FindingSeverity.LOW, "floating-tags",
                    floating.size() + " image(s) use :latest or no tag",
                    "A rebuild can silently pull a different version of " + floating + ".",
                    "Pin each image to a tested version tag or digest.",
                    perService(floating, n -> "    image: " + pinned(floatingImages.get(n)) + "\n"), floatingFile,
                    "services", floating, "images", floatingImages));
        }
        if (!noRestart.isEmpty()) {
            out.add(issue(p, p.getName(), "no-restart-policy", FindingSeverity.LOW, "no-restart-policy",
                    noRestart.size() + " service(s) have no restart policy",
                    "After a crash or a Docker restart " + noRestart + " stay down until someone starts them again.",
                    "Set restart: unless-stopped on long-running services (restart: \"no\" is fine for one-shot jobs).",
                    perService(noRestart, n -> "    restart: unless-stopped\n"), null, "services", noRestart));
        }
        if (!noMemoryLimit.isEmpty()) {
            out.add(issue(p, p.getName(), "no-memory-limit", FindingSeverity.LOW, "no-memory-limit",
                    noMemoryLimit.size() + " service(s) have no memory limit",
                    "Without a limit one leaking container can starve the host, and the OOM killer then picks a random victim: " + noMemoryLimit + ".",
                    "Set mem_limit (or deploy.resources.limits.memory) from the observed usage plus headroom.",
                    perService(noMemoryLimit, n -> "    mem_limit: <MB>m   # observed peak usage + headroom\n"), null, "services", noMemoryLimit));
        }
        try {
            List<String> connected = p.getServices() == null ? List.of() : Arrays.asList(p.getServices().split(","));
            List<String> missing = connect.unconnectedServices(p.getRepoPath(), p.getName(), connected);
            if (!missing.isEmpty()) {
                out.add(issue(p, p.getName(), "unconnected-services", FindingSeverity.LOW, "unconnected-services",
                        missing.size() + " service(s) of this project send no telemetry to ORION",
                        missing + " exist in the compose file but were not selected when the project was connected, so ORION sees nothing from them.",
                        "Open Projects & Apps and press Re-scan on this project: it adds them without touching your code. Ignore this finding if they should stay unmonitored.",
                        null, null, "services", missing));
            }
        } catch (Exception e) {
            log.debug("Unconnected-service check skipped for {}: {}", p.getName(), e.getMessage());
        }
        return out;
    }

    // helpers

    /** "services:" followed by the given body for each AFFECTED service only (at most 8, the rest is counted). */
    private static String perService(Collection<String> names, Function<String, String> body) {
        StringBuilder y = new StringBuilder("services:\n");
        int shown = 0;
        for (String n : names) {
            if (shown++ == 8) { y.append("  # ... and ").append(names.size() - 8).append(" more\n"); break; }
            y.append("  ").append(n).append(":\n").append(body.apply(n));
        }
        return y.toString();
    }

    /** The image as written today, with a version slot instead of :latest / no tag. */
    private static String pinned(String image) {
        if (image == null || image.isBlank()) return "<image>:<tested version>";
        String base = image.endsWith(":latest") ? image.substring(0, image.length() - ":latest".length()) : image;
        return base + ":<tested version>";
    }

    private static Detection issue(ProjectEntity p, String service, String resource, FindingSeverity sev, String check,
                                   String title, String summary, String advice, String snippet, String file, Object... extra) {
        Map<String, Object> ev = Normalizers.ev("check", check, "project", p.getName(), "file", file,
                "advice", advice, "fixSnippet", snippet);
        ev.values().removeIf(Objects::isNull);
        for (int i = 0; i + 1 < extra.length; i += 2) ev.put(String.valueOf(extra[i]), extra[i + 1]);
        return new Detection(FindingType.CONFIG_ISSUE, service, resource, sev, title, summary, ev, null, 0);
    }

    private static String condition(Object dependsOn, String dep) {
        if (dependsOn instanceof Map<?, ?> m && m.get(dep) instanceof Map<?, ?> c && c.get("condition") != null) {
            return String.valueOf(c.get("condition"));
        }
        return "service_started";
    }

    private static String healthSnippet(ComposeModel.Svc dep, String service) {
        StringBuilder y = new StringBuilder("services:\n");
        if (dep.raw().get("healthcheck") == null) {
            y.append("  ").append(dep.name()).append(":\n    healthcheck:\n      test: [\"CMD-SHELL\", \"").append(probe(dep)).append("\"]\n")
                    .append("      interval: 5s\n      timeout: 3s\n      retries: 12\n");
        }
        return y.append("  ").append(service).append(":\n    depends_on:\n      ").append(dep.name())
                .append(":\n        condition: service_healthy\n").toString();
    }

    private static String probe(ComposeModel.Svc dep) {
        String img = dep.image() == null ? "" : dep.image().toLowerCase(Locale.ROOT);
        if (img.contains("postgres")) return "pg_isready -U $${POSTGRES_USER:-postgres}";
        if (img.contains("mysql") || img.contains("maria")) return "mysqladmin ping -h 127.0.0.1";
        if (img.contains("mongo")) return "mongosh --quiet --eval 'db.adminCommand({ping:1})'";
        if (img.contains("redis") || img.contains("valkey")) return "redis-cli ping   # add -a $$REDIS_PASSWORD when requirepass is set";
        if (img.contains("rabbit")) return "rabbitmq-diagnostics -q ping";
        return "<command that exits 0 when " + dep.name() + " is ready>";
    }

    private static boolean hasRestartPolicy(Map<String, Object> raw) {
        return raw.get("restart") != null
                || (raw.get("deploy") instanceof Map<?, ?> d && d.get("restart_policy") != null);
    }

    private static boolean hasMemoryLimit(Map<String, Object> raw) {
        if (raw.get("mem_limit") != null) return true;
        return raw.get("deploy") instanceof Map<?, ?> d && d.get("resources") instanceof Map<?, ?> r
                && r.get("limits") instanceof Map<?, ?> l && l.get("memory") != null;
    }

    private static boolean floating(String image) {
        if (image == null || image.isBlank() || image.contains("@")) return false;
        String last = image.substring(image.lastIndexOf('/') + 1);
        int c = last.indexOf(':');
        if (c < 0) return true;
        return last.substring(c + 1).equalsIgnoreCase("latest");
    }

    private static boolean mountsDockerSocket(Object volumes) {
        if (!(volumes instanceof List<?> l)) return false;
        for (Object o : l) {
            String v = o instanceof Map<?, ?> m ? String.valueOf(m.get("source")) : String.valueOf(o);
            if (v.contains("docker.sock")) return true;
        }
        return false;
    }

    /** Names of secret-looking variables that hold a literal value. Values are never read out of this method. */
    private static List<String> literalSecrets(Object env) {
        List<String> keys = new ArrayList<>();
        if (env instanceof Map<?, ?> m) {
            m.forEach((k, v) -> literal(String.valueOf(k), v == null ? "" : String.valueOf(v), keys));
        } else if (env instanceof List<?> l) {
            for (Object o : l) {
                String x = String.valueOf(o);
                int i = x.indexOf('=');
                if (i > 0) literal(x.substring(0, i), x.substring(i + 1), keys);
            }
        }
        return keys;
    }

    private static void literal(String key, String value, List<String> out) {
        String v = value.trim();
        if (v.isEmpty() || v.startsWith("$") || v.contains("${")) return;
        if (SECRET_KEY.matcher(key).matches() && !NOT_A_VALUE.matcher(key).matches()) out.add(key);
    }

    /** Host ports published on every interface (no host_ip, 0.0.0.0 or ::). */
    private static List<Integer> publicPorts(Object ports) {
        List<Integer> out = new ArrayList<>();
        if (!(ports instanceof List<?> l)) return out;
        for (Object o : l) {
            if (o instanceof Map<?, ?> m) {
                String ip = ComposeModel.interp(m.get("host_ip") == null ? "" : String.valueOf(m.get("host_ip")));
                int pub = toInt(ComposeModel.interp(m.get("published") == null ? "" : String.valueOf(m.get("published"))));
                if (pub > 0 && allInterfaces(ip)) out.add(pub);
                continue;
            }
            String s = ComposeModel.interp(String.valueOf(o));
            int slash = s.indexOf('/');
            if (slash >= 0) s = s.substring(0, slash);
            String ip = "";
            if (s.startsWith("[")) {
                int end = s.indexOf(']');
                if (end < 0) continue;
                ip = s.substring(1, end);
                s = s.substring(end + 1).replaceFirst("^:", "");
            }
            String[] parts = s.split(":");
            int host;
            if (parts.length == 3) { ip = parts[0]; host = toInt(parts[1]); }
            else if (parts.length == 2) host = toInt(parts[0]);
            else continue;
            if (host > 0 && allInterfaces(ip)) out.add(host);
        }
        return out;
    }

    private static boolean allInterfaces(String ip) {
        return ip.isBlank() || "0.0.0.0".equals(ip) || "::".equals(ip);
    }

    private static int toInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
