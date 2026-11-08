package com.orion.ingestion.connect;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.time.Duration;

/** Framework-agnostic view of every docker-compose file below a project folder. Read-only, nothing is executed. */
final class ComposeModel {

    record Svc(String name, String image, Path buildContext, Set<Integer> ports, Set<Integer> published,
               Map<String, String> env, Map<String, String> labels, Set<String> dependsOn,
               Map<String, Object> raw, String file) {}

    static final ComposeModel EMPTY = new ComposeModel();

    /** First definition of each service name: bare-name lookups keep their old meaning. */
    final Map<String, Svc> services = new LinkedHashMap<>();
    /** Every definition of every compose file, so a second "db" in another file is not lost. */
    final List<Svc> all = new ArrayList<>();
    private final Map<String, String> aliases = new HashMap<>();

    /** The service defined in exactly this compose file (path relative to the scanned root), else the first one with that name. */
    Svc find(String file, String name) {
        for (Svc s : all) if (s.name().equals(name) && s.file().equals(file)) return s;
        return services.get(name);
    }

    private static final Pattern INTERP = Pattern.compile("\\$\\{([^}:?-]+)(?::?(-|\\?)([^}]*))?\\}");

    static boolean isCompose(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.matches("^(docker-)?compose(\\..+)?\\.ya?ml$") && !n.contains("orion-overlay") && !n.contains(".override.");
    }

    /** Dependencies, routes and the config audit parse the same files: share one parse for a few seconds. */
    private static final com.github.benmanes.caffeine.cache.Cache<Path, ComposeModel> CACHE =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(Duration.ofSeconds(15)).maximumSize(50).build();

    static ComposeModel load(Path root) {
        return CACHE.get(root, ComposeModel::parse);
    }

    private static ComposeModel parse(Path root) {
        ComposeModel m = new ComposeModel();
        for (Path f : ProjectTree.find(root, 4, 20_000, p -> isCompose(p.getFileName().toString()))) {
            try {
                String text = ProjectTree.read(f, 1_000_000);
                if (text == null) continue;
                m.add(root, f, map(new Yaml(new SafeConstructor(new LoaderOptions())).load(text)));
            } catch (Exception ignored) {
                // an unparsable compose file must not break discovery of the others
            }
        }
        return m;
    }

    /** Service name, container_name, hostname, links and network aliases all resolve to the compose service. */
    String resolve(String host) {
        if (host == null || host.isBlank()) return null;
        String h = host.toLowerCase(Locale.ROOT);
        String s = aliases.get(h);
        int dot = h.indexOf('.');
        if (s == null && dot > 0 && (h.endsWith(".local") || h.endsWith(".internal") || h.contains(".svc"))) {
            s = aliases.get(h.substring(0, dot));   // orders.default.svc.cluster.local -> orders
        }
        return s;
    }

    String resolveOr(String host) {
        String s = resolve(host);
        return s != null ? s : host;
    }

    /** localhost:<port> / host.docker.internal:<port> -> the service that publishes that host port (unique match only). */
    String byPublishedPort(String port) {
        int p;
        try {
            p = Integer.parseInt(port);
        } catch (NumberFormatException e) {
            return null;
        }
        String found = null;
        for (Svc s : services.values()) {
            if (s.published().contains(p)) {
                if (found != null) return null;
                found = s.name();
            }
        }
        return found;
    }

    private void add(Path root, Path file, Map<String, Object> doc) {
        for (Map.Entry<String, Object> e : map(doc.get("services")).entrySet()) {
            String name = e.getKey();
            Map<String, Object> d = map(e.getValue());

            Map<String, String> env = kv(d.get("environment"));
            for (String ef : paths(d.get("env_file"))) readEnvFile(root, file, ef, env);

            Set<Integer> ports = new TreeSet<>();
            Set<Integer> published = new TreeSet<>();
            for (Object p : list(d.get("ports"))) port(p, ports, published);
            for (Object p : list(d.get("expose"))) {
                int n = num(interp(str(p)));
                if (n > 0) ports.add(n);
            }

            Set<String> deps = new TreeSet<>();
            Object dep = d.get("depends_on");
            if (dep instanceof Map<?, ?> dm) dm.keySet().forEach(k -> deps.add(String.valueOf(k)));
            else list(dep).forEach(x -> deps.add(String.valueOf(x)));

            alias(name, name);
            alias(interp(str(d.get("container_name"))), name);
            alias(interp(str(d.get("hostname"))), name);
            for (Object l : list(d.get("links"))) {
                String[] parts = String.valueOf(l).split(":", 2);
                deps.add(parts[0]);
                if (parts.length > 1) alias(parts[1], parts[0]);
            }
            if (d.get("networks") instanceof Map<?, ?> nets) {
                for (Object n : nets.values()) {
                    if (n instanceof Map<?, ?> nm) list(nm.get("aliases")).forEach(a -> alias(interp(str(a)), name));
                }
            }

            Object b = d.get("build");
            String ctx = b instanceof String s ? s : (b instanceof Map<?, ?> bm && bm.get("context") != null ? String.valueOf(bm.get("context")) : null);
            Path buildDir = null;
            if (ctx != null) {
                Path p = file.getParent().resolve(interp(ctx)).normalize();
                if (p.startsWith(root) && ConnectService.realInside(root, p)) buildDir = p;   // never read outside the chosen folder
            }
            String image = interp(str(d.get("image")));
            Svc svc = new Svc(name, image.isEmpty() ? null : image, buildDir, ports, published, env,
                    kv(d.get("labels")), deps, d, root.relativize(file).toString().replace('\\', '/'));
            all.add(svc);
            services.putIfAbsent(name, svc);
        }
    }

    private void alias(String alias, String service) {
        if (alias == null || alias.isBlank()) return;
        aliases.putIfAbsent(alias.trim().toLowerCase(Locale.ROOT), service);
    }

    private static void readEnvFile(Path root, Path composeFile, String ef, Map<String, String> env) {
        Path p = composeFile.getParent().resolve(interp(ef)).normalize();
        if (!p.startsWith(root) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                || !ConnectService.realInside(root, p)) return;   // a symlinked parent folder must not lead outside the project
        String text = ProjectTree.read(p, 200_000);
        if (text == null) return;
        for (String line : text.split("\\R")) {
            String t = line.trim();
            int i = t.indexOf('=');
            if (t.startsWith("#") || i <= 0) continue;
            String v = t.substring(i + 1).trim();
            if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
                v = v.substring(1, v.length() - 1);
            }
            env.putIfAbsent(t.substring(0, i).trim(), v);   // only used to match host names: values are never returned
        }
    }

    private static void port(Object o, Set<Integer> container, Set<Integer> published) {
        if (o instanceof Map<?, ?> m) {
            int t = num(interp(str(m.get("target"))));
            if (t > 0) container.add(t);
            int p = num(interp(str(m.get("published"))));
            if (p > 0) published.add(p);
            return;
        }
        String s = interp(str(o));
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        String[] parts = s.split(":");
        int c = num(parts[parts.length - 1]);
        if (c > 0) container.add(c);
        if (parts.length >= 2) {
            int p = num(parts[parts.length - 2]);
            if (p > 0) published.add(p);
        }
    }

    /** ${VAR:-default} -> default; ${VAR} and ${VAR:?msg} -> empty. */
    static String interp(String s) {
        return INTERP.matcher(s).replaceAll(r -> "-".equals(r.group(2)) ? Matcher.quoteReplacement(r.group(3)) : "");
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<Object> list(Object o) {
        return o instanceof List<?> l ? new ArrayList<Object>(l) : List.<Object>of();
    }

    private static List<String> paths(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof String s) {
            out.add(s);
        } else {
            for (Object x : list(o)) {
                if (x instanceof String s) out.add(s);
                else if (x instanceof Map<?, ?> m && m.get("path") != null) out.add(String.valueOf(m.get("path")));
            }
        }
        return out;
    }

    private static Map<String, String> kv(Object o) {
        Map<String, String> out = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), interp(str(e.getValue())));
        } else {
            for (Object x : list(o)) {
                String s = String.valueOf(x);
                int i = s.indexOf('=');
                if (i > 0) out.put(s.substring(0, i), interp(s.substring(i + 1)));
            }
        }
        return out;
    }
}
