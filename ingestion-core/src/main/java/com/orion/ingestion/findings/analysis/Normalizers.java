package com.orion.ingestion.findings.analysis;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.orion.ingestion.common.LogMasker;

public final class Normalizers {
    private Normalizers() {}

    private static final Pattern SQL_STR = Pattern.compile("'(?:[^']|'')*'");
    private static final Pattern SQL_PARAM = Pattern.compile("\\$\\d+|\\?\\d+");
    private static final Pattern SQL_NUM = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");
    private static final Pattern SQL_IN = Pattern.compile("\\(\\s*\\?(?:\\s*,\\s*\\?)+\\s*\\)");
    private static final Pattern WS = Pattern.compile("\\s+");
    private static final Pattern TABLE = Pattern.compile("(?i)\\b(?:from|join|update|into)\\s+([\\w.\"`]+)");
    private static final Pattern WHERE = Pattern.compile("(?is)\\bwhere\\b(.+?)(?:\\border\\s+by\\b|\\bgroup\\s+by\\b|\\blimit\\b|\\bhaving\\b|$)");
    private static final Pattern COL = Pattern.compile("(?i)([\\w.\"`]+)\\s*(?:=|<>|!=|>=|<=|>|<|\\blike\\b|\\bin\\b)\\s*(?:\\?|\\()");
    private static final Set<String> SQL_WORDS = Set.of("select", "and", "or", "not", "where", "on", "set", "values", "when", "then");

    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");
    private static final Pattern LONG_NUM = Pattern.compile("\\b\\d{6,}\\b");
    private static final Pattern TOKEN = Pattern.compile("\\b[A-Za-z0-9_\\-]{32,}\\b");

    private static final Pattern JAVA_FRAME = Pattern.compile("at ([\\w.$]+)\\(([\\w$]+\\.(?:java|kt)):(\\d+)\\)");
    private static final Pattern PY_FRAME = Pattern.compile("File \"([^\"]+)\", line (\\d+), in (\\S+)");
    private static final Pattern NODE_FRAME = Pattern.compile("at (?:(\\S+) )?\\(?((?:/|[A-Za-z]:\\\\)[^:)]+):(\\d+):\\d+\\)?");
    private static final Pattern GO_FRAME = Pattern.compile("(?m)^\\s+(\\S+?\\.go):(\\d+)");
    private static final Pattern RUST_FRAME = Pattern.compile("(?m)^\\s*\\d+:\\s+(\\S+)\\s*\\R\\s+at\\s+(\\S+?\\.rs):(\\d+)");
    private static final Pattern DOTNET_FRAME = Pattern.compile("at ([\\w.<>`+]+)\\(.*?\\) in (\\S+?\\.cs):line (\\d+)");
    private static final Pattern BROWSER_FRAME = Pattern.compile("https?://[^/\\s)]+(/[^\\s):?]+)(?:\\?[^\\s):]*)?:(\\d+):\\d+");
    private static final List<String> GO_LIB = List.of("/usr/local/go/", "/usr/lib/go", "/pkg/mod/", "/vendor/", "@v");
    private static final List<String> GO_STD_PREFIX = List.of("runtime/", "net/", "sync/", "reflect/", "internal/",
            "context/", "database/", "io/", "os/", "encoding/", "fmt/", "time/");
    private static final List<String> RUST_LIB = List.of("/rustc/", "/.cargo/", "/cargo/registry/", ".rustup");
    private static final List<String> JAVA_LIB_PREFIXES = List.of("java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.",
            "org.springframework.", "org.apache.", "org.hibernate.", "com.zaxxer.", "io.opentelemetry.", "io.netty.", "reactor.",
            "org.postgresql.", "com.mysql.", "org.mariadb.", "oracle.jdbc.", "com.microsoft.sqlserver.", "org.h2.", "com.mongodb.",
            "org.bson.", "redis.clients.", "io.lettuce.", "org.redisson.", "com.fasterxml.", "org.slf4j.", "ch.qos.logback.",
            "org.aspectj.", "net.bytebuddy.", "org.eclipse.jetty.", "io.undertow.", "io.grpc.", "io.micrometer.", "okhttp3.",
            "okio.", "software.amazon.", "com.amazonaws.", "kotlin.", "kotlinx.", "scala.");

    /** Literals out, one line, no length cap: shared by the signature and by the WHERE-column detection. */
    private static String stripLiterals(String raw) {
        String s = SQL_STR.matcher(raw).replaceAll("?");
        s = SQL_PARAM.matcher(s).replaceAll("?");
        s = SQL_NUM.matcher(s).replaceAll("?");
        s = SQL_IN.matcher(s).replaceAll("(?)");
        return WS.matcher(s).replaceAll(" ");
    }

    /** Replaces literals so identical statements share one signature (and no PII is stored). */
    public static String sql(String raw) {
        if (raw == null) return null;
        String s = stripLiterals(raw.trim());
        return s.length() > 400 ? s.substring(0, 400) : s;
    }

    public static String url(String raw) {
        if (raw == null) return null;
        String u = raw;
        String keys = "";
        int q = u.indexOf('?');
        if (q >= 0) {
            keys = queryKeys(u.substring(q + 1));
            u = u.substring(0, q);
        }
        u = u.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]+", "");
        u = u.replaceAll("/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", "/{id}");
        u = u.replaceAll("/\\d+(?=/|$)", "/{id}");
        return keys.isEmpty() ? u : u + "?" + keys;
    }

    /** Sorted, de-duplicated parameter NAMES, never values: ?op=A and ?op=B stay one call, ?op=A and ?page=1 do not. */
    private static String queryKeys(String query) {
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        TreeSet<String> keys = new TreeSet<>();
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            String k = (eq >= 0 ? part.substring(0, eq) : part).trim();
            if (!k.isEmpty() && !k.startsWith("<") && k.length() <= 40 && keys.size() < 8) keys.add(k);
        }
        return String.join("&", keys);
    }

    private static String ident(String id) {
        String c = id.replace("\"", "").replace("`", "");
        return c.contains(".") ? c.substring(c.lastIndexOf('.') + 1) : c;
    }

    private static final Pattern FROM_FUNC = Pattern.compile("(?i)\\b(?:extract|trim|substring|overlay)\\s*\\([^()]*\\bfrom\\b[^()]*\\)");

    public static List<String> tables(String sql) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = TABLE.matcher(FROM_FUNC.matcher(sql).replaceAll("?"));
        while (m.find()) out.add(m.group(1).replace("\"", "").replace("`", ""));
        return new ArrayList<>(out);
    }

    public static List<String> whereColumns(String sql) {
        Matcher w = WHERE.matcher(stripLiterals(sql));
        if (!w.find()) return List.of();
        Set<String> cols = new LinkedHashSet<>();
        Matcher c = COL.matcher(w.group(1));
        while (c.find() && cols.size() < 3) {
            String col = ident(c.group(1));
            if (!SQL_WORDS.contains(col.toLowerCase()) && !col.isBlank()) cols.add(col);
        }
        return new ArrayList<>(cols);
    }

    public static String indexDdl(String dbSystem, List<String> tables, List<String> cols) {
        // with joins/subqueries the filtered column may belong to another table: a wrong index breaks the migration
        if (tables.size() != 1 || cols.isEmpty()) return null;
        String table = tables.get(0);
        String tn = table.contains(".") ? table.substring(table.lastIndexOf('.') + 1) : table;
        String name = ("idx_" + tn + "_" + String.join("_", cols)).replaceAll("[^A-Za-z0-9_]", "_");
        if (name.length() > 60) name = name.substring(0, 60);
        boolean pg = dbSystem != null && dbSystem.toLowerCase().startsWith("postgres");
        return "CREATE INDEX " + (pg ? "CONCURRENTLY IF NOT EXISTS " : "") + name + " ON " + table
                + " (" + String.join(", ", cols) + ");";
    }

    public static String mask(String s, int max) {
        if (s == null) return null;
        String m = LogMasker.mask(s);
        m = LONG_NUM.matcher(m).replaceAll("<n>");
        m = TOKEN.matcher(m).replaceAll("<token>");
        return m.length() > max ? m.substring(0, max) + "..." : m;
    }

    public static String stackHead(String stack, int lines) {
        if (stack == null) return null;
        String[] parts = stack.split("\\R");
        return mask(String.join("\n", Arrays.copyOf(parts, Math.min(lines, parts.length))), 900);
    }

    public static String appFrame(String stack) {
        List<String> all = appFrames(stack, 1);
        return all.isEmpty() ? null : all.get(0);
    }

    /** Every plausible application frame, best first. Which one really belongs to the project is decided later, by looking for its file. */
    public static List<String> appFrames(String stack, int max) {
        List<String> out = new ArrayList<>();
        if (stack == null || max <= 0) return out;
        Matcher j = JAVA_FRAME.matcher(stack);
        while (out.size() < max && j.find()) {
            String cls = j.group(1);
            if (JAVA_LIB_PREFIXES.stream().noneMatch(cls::startsWith)) out.add(j.group(2) + ":" + j.group(3) + " (" + cls + ")");
        }
        List<String> py = new ArrayList<>();
        Matcher p = PY_FRAME.matcher(stack);
        while (p.find()) {
            if (!p.group(1).contains("site-packages") && !p.group(1).contains("/lib/python")) {
                py.add(p.group(1) + ":" + p.group(2) + " (" + p.group(3) + ")");
            }
        }
        for (int i = py.size() - 1; i >= 0 && out.size() < max; i--) out.add(py.get(i));   // python prints the newest frame last
        Matcher r = RUST_FRAME.matcher(stack);
        while (out.size() < max && r.find()) {
            if (RUST_LIB.stream().noneMatch(r.group(2)::contains)) out.add(r.group(2) + ":" + r.group(3) + " (" + r.group(1) + ")");
        }
        Matcher g = GO_FRAME.matcher(stack);
        while (out.size() < max && g.find()) {
            String file = g.group(1);
            boolean lib = GO_LIB.stream().anyMatch(file::contains) || GO_STD_PREFIX.stream().anyMatch(file::startsWith);
            if (!lib) out.add(file + ":" + g.group(2));
        }
        Matcher c = DOTNET_FRAME.matcher(stack);
        while (out.size() < max && c.find()) {
            if (!c.group(1).startsWith("System.") && !c.group(1).startsWith("Microsoft.")) {
                out.add(c.group(2) + ":" + c.group(3) + " (" + c.group(1) + ")");
            }
        }
        Matcher b = BROWSER_FRAME.matcher(stack);   // Vite dev server serves real source paths, e.g. /src/App.tsx
        while (out.size() < max && b.find()) {
            String path = b.group(1);
            if (path.contains("node_modules") || path.contains("/.vite/") || path.startsWith("/@") || path.startsWith("/assets/")) continue;
            out.add(path + ":" + b.group(2));
        }
        Matcher n = NODE_FRAME.matcher(stack);
        while (out.size() < max && n.find()) {
            if (!n.group(2).contains("node_modules")) out.add(n.group(2) + ":" + n.group(3) + (n.group(1) != null ? " (" + n.group(1) + ")" : ""));
        }
        return out;
    }

    /** Evidence lists arrive as untyped JSON: a safe view as strings. */
    public static List<String> strings(Object o) {
        if (!(o instanceof List<?> l)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object x : l) if (x != null) out.add(String.valueOf(x));
        return out;
    }

    public static String shorten(String s, int max) {
        return s == null ? "" : (s.length() > max ? s.substring(0, max) + "..." : s);
    }

    public static Map<String, Object> ev(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
