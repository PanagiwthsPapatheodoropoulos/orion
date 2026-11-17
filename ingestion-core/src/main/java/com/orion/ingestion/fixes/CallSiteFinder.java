package com.orion.ingestion.fixes;

import com.orion.ingestion.findings.analysis.Normalizers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Static root-cause locator for runtimes whose spans carry no stack trace (Python, Node, ...).
 *
 *  1. route -> the handler registered for it (client code that merely calls the URL is ignored)
 *  2. handler -> the functions it calls, up to 3 hops (the "request path")
 *  3. table -> the entity class (from __tablename__ / @Table / Django db_table ...) -> the lines that query it
 *  4. a query is inside a loop? (indentation based, so it works for Python and for formatted brace languages)
 *
 * The best match is a query that sits in a loop and is reachable from the handler.
 */
final class CallSiteFinder {
    private CallSiteFinder() {}

    record Def(Path file, int line, String name) {}   // line is 0-based

    record CallLoop(Def caller, int line) {}   // caller line (1-based) whose loop invoked this function

    record Match(Path file, int line, int score, String match, int loopLine, boolean callerInLoop, Def via, String why, List<String> callPath) {
        boolean inLoop() { return loopLine > 0 || callerInLoop; }
    }

    private record Entities(Pattern sites, Set<Path> definitionFiles, String label) {}

    /** Every source file of one project, read once: lines, "is this real code" flags, function definitions by name. */
    static final class CodeIndex {
        final Path root;
        final Map<Path, List<String>> lines = new LinkedHashMap<>();
        final Map<Path, boolean[]> code = new HashMap<>();
        final Map<String, List<Def>> defs = new HashMap<>();

        CodeIndex(Path root, List<Path> files, long maxFileBytes, long budgetBytes) {
            this.root = root;
            long budget = budgetBytes;
            for (Path p : files) {
                try {
                    long size = Files.size(p);
                    if (size > maxFileBytes) continue;
                    budget -= size;
                    if (budget < 0) break;
                    List<String> ls = Files.readAllLines(p, StandardCharsets.UTF_8);
                    boolean[] c = SourceLocator.codeLines(ls);
                    lines.put(p, ls);
                    code.put(p, c);
                    for (int i = 0; i < ls.size(); i++) {
                        if (!c[i]) continue;
                        String name = defName(ls.get(i));
                        if (name != null) defs.computeIfAbsent(name, k -> new ArrayList<>()).add(new Def(p, i, name));
                    }
                } catch (IOException ignored) {
                    // unreadable or non-UTF-8 file: skip
                }
            }
        }
    }

    // patterns

    private static final int MAX_HOPS = 5;

    private static final Set<String> CONTROL = new HashSet<>(Arrays.asList(
            "if", "for", "while", "switch", "catch", "with", "else", "return", "try", "do", "synchronized", "function", "elif", "new", "when"));
    private static final Set<String> NOISE = new HashSet<>(Arrays.asList(
            "print", "len", "str", "int", "float", "dict", "list", "set", "tuple", "range", "super", "isinstance", "getattr", "setattr",
            "hasattr", "enumerate", "zip", "map", "filter", "sorted", "open", "min", "max", "sum", "abs", "round", "bool", "type", "next",
            "iter", "any", "all", "format", "join", "get", "items", "keys", "values", "append", "extend", "add", "pop", "update", "copy",
            "split", "strip", "lower", "upper", "require", "console", "log", "json", "parse", "String", "Integer", "Math", "Object",
            "Array", "Promise", "Error", "Exception", "ValueError", "Depends", "Query", "Body", "Header"));
    private static final Set<String> SQL_NOISE = new HashSet<>(Arrays.asList(
            "select", "dual", "information_schema", "pg_catalog", "sqlite_master", "set", "values", "lateral"));

    private static final List<Pattern> DEFS = List.of(
            Pattern.compile("^\\s*(?:async\\s+)?def\\s+(\\w+)\\s*\\("),
            Pattern.compile("^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?function\\s*\\*?\\s*(\\w+)\\s*\\("),
            Pattern.compile("^\\s*(?:export\\s+)?(?:const|let|var)\\s+(\\w+)\\s*=\\s*(?:async\\s*)?(?:\\([^)]*\\)|\\w+)\\s*=>"),
            Pattern.compile("^\\s*func\\s+(?:\\([^)]*\\)\\s*)?(\\w+)\\s*\\("),
            Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:async\\s+)?fn\\s+(\\w+)"),
            Pattern.compile("^\\s*(?:(?:public|private|protected|internal|static|final|abstract|synchronized|override|virtual|async)\\s+)+[\\w<>\\[\\],.?\\s]+?\\s+(\\w+)\\s*\\("),
            Pattern.compile("^\\s*(?:async\\s+)?(\\w+)\\s*\\([^)]*\\)\\s*\\{\\s*$"));

    /** group 1 = receiver (optional), group 2 = called name: "svc.load(x)" -> (svc, load), "load(x)" -> (null, load). */
    private static final Pattern CALL = Pattern.compile("(?<![A-Za-z0-9_$])(?:([A-Za-z_$][\\w$]*)\\s*(?:\\.|::|->)\\s*)?([A-Za-z_$][\\w$]*)\\s*\\(");
    private record CallRef(String receiver, String name) {}
    private record Call(String receiver, String name, int line, int loopLine) {
        Call(String receiver, String name) { this(receiver, name, 0, 0); }
    }
    private static final Pattern IMPORT = Pattern.compile("^\\s*(?:from\\s+\\S+\\s+import\\b|import\\s|using\\s|package\\s|#include\\b|(?:const|let|var)\\s+.*=\\s*require\\s*\\()");
    private static final Pattern CLASS = Pattern.compile("^\\s*(?:(?:export|public|abstract|final|data|open|sealed)\\s+)*(?:class|struct|model|type)\\s+(\\w+)");
    private static final Pattern CLASS_DECL = Pattern.compile("^\\s*(?:(?:export|public|abstract|final|data|open|sealed)\\s+)*(?:class|struct|interface|enum)\\s+\\w+");
    private static final Pattern QUERY_VERB = Pattern.compile(
            "(?i)\\.(?:query|select|filter|filter_by|where|first|all|one|one_or_none|scalar|scalars|execute|get|getone|find\\w*|fetch\\w*|exists|count)\\s*\\(|\\bobjects\\b|\\bselect\\b|\\bfrom\\b\\s");
    private static final Pattern LOOP_HEADER = Pattern.compile("(?:^|[\\s;{(])(?:for|while|foreach)\\b|\\.(?:forEach|map|flatMap|each)\\s*\\(");
    private static final Pattern LOOP_STATEMENT = Pattern.compile("^(?:async\\s+)?(?:for|while|foreach)\\b");
    private static final Pattern LOOP_INLINE = Pattern.compile("\\bfor\\s+\\w+(?:\\s*,\\s*\\w+)*\\s+in\\b|\\.(?:forEach|map|flatMap)\\s*\\(");
    /** Trailing clause of a multi-line comprehension/generator ("for s in symbols" without a trailing block ":"). */
    private static final Pattern LOOP_COMP_TRAIL = Pattern.compile("^\\s*(?:async\\s+)?for\\s+[\\w(),\\s]+\\bin\\b(?!.*:\\s*(?:#.*)?$)");
    /** A line that REGISTERS a route (decorator, router.post(...), @PostMapping(...)). */
    private static final Pattern HANDLER_HINT = Pattern.compile(
            "(?i)(?:^\\s*@\\w+[\\w.]*\\s*\\(|\\.(?:get|post|put|patch|delete|options|head|route|all|use|handle|handlefunc|api_route|add_api_route|add_url_rule)\\s*\\(|\\b(?:path|re_path)\\s*\\(|mapping\\s*\\()");
    /** A line that CALLS a URL (http client, base-URL constants): never a handler. */
    private static final Pattern CLIENT_HINT = Pattern.compile(
            "(?i:\\b(?:requests|httpx|aiohttp|axios|fetch|urllib|webclient|resttemplate|curl)\\b|\\bbase_?url\\b|\\burl\\s*=|\\w+_url\\s*=)|[A-Z][A-Z0-9_]*_URL\\b");
    private static final Pattern QUALIFIER = Pattern.compile("(?i)\\b([a-z_]\\w*)\\.[a-z_]\\w*\\s+AS\\s+\\1_");
    /** Opener of a route registration + its FIRST string argument (group 2 = the path). entities.get('assets', []) is a lookup, never a route. */
    private static final Pattern REGISTRATION = Pattern.compile(
            "(?:^\\s*@[\\w.]+\\s*\\(|\\.(?i:get|post|put|patch|delete|options|head|route|all|use|handle|handlefunc|api_route|add_api_route|add_url_rule)\\s*\\(|\\b(?:path|re_path)\\s*\\(|(?i:mapping)\\s*\\()"
                    + "\\s*(?:\\w+\\s*=\\s*)?[rfbuRFBU]{0,2}([\"'`])([^\"'`\\r\\n]*)\\1");
    private static final Pattern METHOD_PREFIX = Pattern.compile("^[A-Za-z]+\\s+(?=/)");   // Go 1.22: "GET /path"
    private static final Pattern INLINE_HANDLER = Pattern.compile("=>|\\bfunction\\b|\\blambda\\b|\\bfunc\\s*\\(");
    private static final Pattern NAMED_ARG = Pattern.compile(",\\s*([A-Za-z_$][\\w$]*)(?:\\s*\\.\\s*([A-Za-z_$][\\w$]*))?\\s*(?=[,)])");
    /** Spring: @GetMapping / @PostMapping ... without a path (the path is the class-level one). */
    private static final Pattern BARE_MAPPING = Pattern.compile("^\\s*@(?:Get|Post|Put|Delete|Patch)Mapping\\s*(?:\\(\\s*\\))?\\s*$");
    /** Spring: class-level @RequestMapping("/api/assets"). */
    private static final Pattern CLASS_PREFIX = Pattern.compile("@RequestMapping\\s*\\(\\s*(?:(?:value|path)\\s*=\\s*)?\\{?\\s*\"([^\"]*)\"");

    // entry point

    static List<Match> find(CodeIndex ix, String findingType, Map<String, Object> ev, String service) {
        boolean nPlusOne = "N_PLUS_ONE".equals(findingType);
        String route = routeOf(ev);
        Set<String> tables = tablesOf(ev);
        Entities ent = entitiesFor(ix, tables);

        List<Def> handlers = route.isBlank() ? List.of() : handlersFor(ix, route);
        Map<Def, Integer> depth = new HashMap<>();
        Map<Def, Def> parent = new HashMap<>();
        Map<Def, CallLoop> callerLoop = new HashMap<>();
        reach(ix, handlers, depth, parent, callerLoop);

        List<String> whereCols = new ArrayList<>(Normalizers.strings(ev.get("whereColumns")));
        if (whereCols.isEmpty()) {
            for (String key : List.of("statement", "signature", "bottleneck")) {
                String s = str(ev, key);
                if (!s.isBlank()) whereCols.addAll(Normalizers.whereColumns(s));
            }
        }

        List<Match> sites = new ArrayList<>();
        if (ent.sites() != null) {
            sites.addAll(scan(ix, ent.sites(), ent.definitionFiles(), whereCols, true, nPlusOne, depth, callerLoop, service));
        } else if ("http".equals(str(ev, "kind"))) {
            Pattern url = urlPattern(str(ev, "signature"));
            if (url != null) sites.addAll(scan(ix, url, Set.of(), List.of(), false, nPlusOne, depth, callerLoop, service));
        }
        // nothing matched by table or URL literal (a library such as yfinance hides the URL): follow the call graph
        // to the deepest functions that really make an outbound call and point at those lines
        if ((sites.isEmpty() || sites.stream().noneMatch(m -> "traced".equals(m.match()))) && !depth.isEmpty()) {
            sites.addAll(leafSites(ix, findingType, ev, depth, parent, callerLoop, route));
        }

        List<Match> out = new ArrayList<>();
        for (Match m : pickSites(sites, nPlusOne)) {
            List<String> cp = m.via() != null && depth.containsKey(m.via()) ? pathTo(ix, m.via(), parent, route) : List.of();
            String why = m.why() != null ? m.why() : whySite(ix, m, ent, tables, ev, callerLoop, nPlusOne, cp);
            out.add(new Match(m.file(), m.line(), m.score(), m.match(), m.loopLine(), m.callerInLoop(), m.via(), why, cp));
        }
        if (!handlers.isEmpty()) {
            Def h = handlers.get(0);
            out.add(new Match(h.file(), h.line() + 1, 0, "traced", 0, false, h,
                    "Entry point: the code registered for " + route + ". The request continues into the calls this function makes.", List.of()));
        }
        return out.size() > 3 ? new ArrayList<>(out.subList(0, 3)) : out;
    }

    // data access

    private static Set<String> tablesOf(Map<String, Object> ev) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : Normalizers.strings(ev.get("tables"))) addTable(out, t);
        for (String key : List.of("statement", "signature", "bottleneck", "failedCall")) {
            String sql = str(ev, key);
            if (sql.isBlank()) continue;
            for (String t : Normalizers.tables(sql)) addTable(out, t);
            Matcher m = QUALIFIER.matcher(sql);   // "assets.id AS assets_id" survives a truncated statement
            while (m.find()) addTable(out, m.group(1));
        }
        return out;
    }

    private static void addTable(Set<String> out, String raw) {
        if (raw == null) return;
        String t = raw.replace("\"", "").replace("`", "").trim();
        if (t.contains(".")) t = t.substring(t.lastIndexOf('.') + 1);
        t = t.toLowerCase(Locale.ROOT);
        if (t.length() >= 3 && t.matches("[a-z_][a-z0-9_]*") && !SQL_NOISE.contains(t)) out.add(t);
    }

    private static Entities entitiesFor(CodeIndex ix, Set<String> tables) {
        if (tables.isEmpty()) return new Entities(null, Set.of(), null);
        LinkedHashSet<String> resolved = new LinkedHashSet<>();
        LinkedHashSet<String> guessed = new LinkedHashSet<>();
        Set<Path> defFiles = new HashSet<>();
        for (String t : tables) {
            guessed.add(pascal(singular(t)));
            guessed.add(pascal(t));
            Pattern def = Pattern.compile("(?i)(?:__tablename__|db_table|tablename|@@map)\\W{1,12}[\"']" + Pattern.quote(t) + "[\"']"
                    + "|@Table\\s*\\(\\s*name\\s*=\\s*\"" + Pattern.quote(t) + "\""
                    + "|\\bTable\\s*\\(\\s*[\"']" + Pattern.quote(t) + "[\"']");
            for (Map.Entry<Path, List<String>> e : ix.lines.entrySet()) {
                List<String> ls = e.getValue();
                boolean[] c = ix.code.get(e.getKey());
                for (int i = 0; i < ls.size(); i++) {
                    String l = ls.get(i);
                    if (!c[i] || !containsIgnoreCase(l, t) || !def.matcher(l).find()) continue;
                    defFiles.add(e.getKey());
                    String cls = classNear(ls, i);
                    if (cls != null && cls.length() >= 3) resolved.add(cls);
                }
            }
        }
        LinkedHashSet<String> names = new LinkedHashSet<>(resolved);
        names.addAll(guessed);
        names.removeIf(n -> n.length() < 3);
        List<String> alts = new ArrayList<>();
        for (String n : names) {
            String q = Pattern.quote(n);
            String ql = Pattern.quote(lowerFirst(n));
            alts.add("(?<![A-Za-z0-9_])" + q + "(?![A-Za-z0-9_])");
            for (String suffix : List.of("Repository", "Repo", "Dao", "DAO", "Mapper")) {
                alts.add("(?<![A-Za-z0-9_])(?:" + q + "|" + ql + ")" + suffix + "(?![A-Za-z0-9_])");
            }
            alts.add("\\b(?:prisma|db|tx|client)\\." + ql + "\\.(?:find\\w*|create\\w*|update\\w*|delete\\w*|count|upsert|aggregate)\\b");
        }
        for (String t : tables) {
            alts.add("(?i:\\b(?:from|join|into|update)\\s+[\"`]?(?:\\w+\\.)?" + Pattern.quote(t) + "\\b)");
        }
        String label = !resolved.isEmpty() ? resolved.iterator().next() : (names.isEmpty() ? null : names.iterator().next());
        return new Entities(Pattern.compile(String.join("|", alts)), defFiles, label);
    }

    private static String classNear(List<String> ls, int i) {
        String here = ls.get(i).trim();
        boolean annotation = here.startsWith("@") && !here.startsWith("@@");
        if (annotation) {   // JPA: @Table(name="x") sits ABOVE the class
            for (int j = i + 1; j < ls.size() && j <= i + 6; j++) {
                Matcher m = CLASS.matcher(ls.get(j));
                if (m.find()) return m.group(1);
            }
        }
        for (int j = i; j >= 0 && i - j <= 40; j--) {
            Matcher m = CLASS.matcher(ls.get(j));
            if (m.find() && !"Meta".equals(m.group(1))) return m.group(1);   // Django: class Meta holds db_table
        }
        return null;
    }

    private static Pattern urlPattern(String signature) {
        Matcher m = Pattern.compile("^HTTP\\s+\\w+\\s+(\\S+)").matcher(signature);
        if (!m.find()) return null;
        List<String> segs = new ArrayList<>();
        for (String s : m.group(1).replaceFirst("\\?.*$", "").split("/")) if (!s.isBlank() && !s.startsWith("{") && !s.matches("\\d+")) segs.add(s);
        if (segs.isEmpty()) return null;
        String tail = String.join("/", segs.subList(Math.max(0, segs.size() - 2), segs.size()));
        return Pattern.compile("[\"'`][^\"'`\\r\\n]*" + Pattern.quote(tail) + "[\"'`/?{:]");
    }

    private static List<Match> scan(CodeIndex ix, Pattern pat, Set<Path> modelFiles, List<String> whereCols, boolean db,
                                    boolean nPlusOne, Map<Def, Integer> depth, Map<Def, CallLoop> callerLoop, String service) {
        List<Match> out = new ArrayList<>();
        for (Map.Entry<Path, List<String>> e : ix.lines.entrySet()) {
            Path f = e.getKey();
            List<String> ls = e.getValue();
            boolean[] c = ix.code.get(f);
            boolean test = isTest(ix.root, f);
            boolean model = modelFiles.contains(f) || isModelOrMigration(ix.root, f);
            for (int i = 0; i < ls.size(); i++) {
                if (!c[i]) continue;
                String line = ls.get(i);
                if (!pat.matcher(line).find()) continue;
                boolean skip = db ? (IMPORT.matcher(line).find() || CLASS_DECL.matcher(line).find())
                        : (HANDLER_HINT.matcher(line).find() && !CLIENT_HINT.matcher(line).find());
                if (skip) continue;
                int score = 3;
                if (db && QUERY_VERB.matcher(line).find()) score += 2;
                if (db) for (String w : whereCols) if (hasWord(line, w)) { score += 1; break; }
                int loop = enclosingLoop(ls, c, i);
                Def via = enclosingDef(ix, f, i);
                Integer d = via == null ? null : depth.get(via);
                boolean cl = d != null && via != null && callerLoop.containsKey(via);
                if (nPlusOne) score += (loop > 0 || cl) ? 5 : -2;
                if (d != null) score += Math.max(1, 4 - d);
                if (test) score -= 4;
                if (model) score -= 4;
                if (ownsService(ix.root, f, service)) score += 1;
                if (score < 5) continue;
                out.add(new Match(f, i + 1, score, d != null ? "traced" : "heuristic", loop, cl, via, null, List.of()));
            }
        }
        return out;
    }

    private static List<Match> pickSites(List<Match> sites, boolean nPlusOne) {
        List<Match> pool = sites;
        if (nPlusOne && sites.stream().anyMatch(Match::inLoop)) {
            pool = sites.stream().filter(Match::inLoop).toList();   // an N+1 is the query/call INSIDE a local or caller loop
        }
        List<Match> sorted = new ArrayList<>(pool);
        sorted.sort(Comparator.comparingInt(Match::score).reversed());
        List<Match> out = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (Match m : sorted) {
            Object key = m.via() != null ? m.via() : m.file();   // one result per function
            if (!seen.add(key)) continue;
            out.add(m);
            if (out.size() == 2) break;
        }
        return out;
    }

    private static String whySite(CodeIndex ix, Match m, Entities ent, Set<String> tables, Map<String, Object> ev,
                                  Map<Def, CallLoop> callerLoop, boolean nPlusOne, List<String> cp) {
        String target = tables.isEmpty() ? "the data source"
                : "'" + tables.iterator().next() + "'" + (ent.label() == null ? "" : " (" + ent.label() + ")");
        StringBuilder w = new StringBuilder("This line reads ").append(target);
        CallLoop cl = m.via() == null ? null : callerLoop.get(m.via());
        if (m.loopLine() > 0) {
            String header = ix.lines.get(m.file()).get(m.loopLine() - 1).trim();
            if (header.length() > 100) header = header.substring(0, 100) + "...";
            w.append(" inside the loop on line ").append(m.loopLine()).append(" (").append(header)
                    .append("), so it runs once per iteration");
            if (ev.get("repeats") instanceof Number n) {
                w.append(" - the trace shows ").append(n.intValue()).append(" identical calls in one request");
            }
        } else if (m.callerInLoop() && cl != null) {
            String header = ix.lines.get(cl.caller().file()).get(cl.line() - 1).trim();
            if (header.length() > 80) header = header.substring(0, 80) + "...";
            String callerFile = ix.root.relativize(cl.caller().file()).toString().replace('\\', '/');
            w.append(", called inside the loop at ").append(callerFile).append(':').append(cl.line()).append(" (").append(header).append(')');
            if (ev.get("repeats") instanceof Number n) {
                w.append(" - the trace shows ").append(n.intValue()).append(" identical calls in one request");
            }
        } else if (nPlusOne) {
            w.append(", but no enclosing loop was found here, so the repeats may come from a caller");
        }
        w.append('.');
        if (!cp.isEmpty()) {
            int hops = cp.size() - 2;
            w.append(hops <= 0 ? " It sits in the request handler itself."
                    : " It is reached from the request handler through " + hops + " call" + (hops == 1 ? "" : "s") + ".");
        }
        if (nPlusOne && m.inLoop()) {
            w.append(tables.isEmpty()
                    ? " Batch or deduplicate calls before the loop when possible."
                    : " Fetch all rows with one IN (...) query before the loop and look them up in memory.");
        }
        return w.toString();
    }

    // request path

    private static List<Def> handlersFor(CodeIndex ix, String route) {
        int sp = route.indexOf(' ');
        String method = sp > 0 ? route.substring(0, sp).trim() : "";
        String path = route.substring(sp + 1).trim();
        List<Def> out = new ArrayList<>();
        Map<Def, String> reg = new HashMap<>();   // the line that registered each handler: tells GET and POST of one path apart
        byPrefix(ix, path, out, reg);                      // exact: mount prefix + router prefix + decorator path (an absolute path is the empty-prefix case)
        if (out.isEmpty()) bySuffix(ix, path, out, reg);   // only the tail of the route is written in code (a proxy or a mount adds the rest)
        if (out.size() > 1 && !method.isBlank()) {
            Pattern verb = Pattern.compile("(?i)[.@]" + Pattern.quote(method) + "(?:mapping)?\\b");
            List<Def> exact = new ArrayList<>();
            for (Def d : out) if (verb.matcher(reg.getOrDefault(d, "")).find()) exact.add(d);
            if (!exact.isEmpty()) return exact;
        }
        return out;
    }

    private record Reg(String line, int start, String literal) {}

    /** The route registration on line i (or on i-1 + i when the path sits on the next line), or null. */
    private static Reg registrationAt(List<String> ls, boolean[] c, int i) {
        String line = ls.get(i);
        int start = i;
        String lit = CLIENT_HINT.matcher(line).find() ? null : registeredPath(line);
        if (lit == null && i > 0 && c[i - 1] && ls.get(i - 1).trim().endsWith("(")) {   // @router.get(\n    "/x"\n)
            String joined = ls.get(i - 1) + " " + line.trim();
            if (!CLIENT_HINT.matcher(joined).find()) {
                lit = registeredPath(joined);
                line = joined;
                start = i - 1;
            }
        }
        if (lit == null && BARE_MAPPING.matcher(ls.get(i)).find()) return new Reg(ls.get(i), i, "");
        return lit == null ? null : new Reg(line, start, lit);
    }

    /** The path literal a line registers as a route, or null. A method call needs a real path ("/..."): x.get('assets', []) is a lookup. */
    private static String registeredPath(String line) {
        Matcher m = REGISTRATION.matcher(line);
        while (m.find()) {
            boolean methodCall = m.group().stripLeading().startsWith(".");
            String lit = METHOD_PREFIX.matcher(m.group(2)).replaceFirst("");
            if (methodCall && !lit.startsWith("/")) continue;
            return lit;
        }
        return null;
    }

    /** The registered path must be the END of the full route, segment aligned, and must contain more than parameters. */
    private static boolean pathMatches(String want, String literal) {
        String n = normPath(literal.replace("^", "").replace("$", ""));
        return !n.replace("{}", "").replace("/", "").isEmpty() && want.endsWith(n);
    }

    private static void bySuffix(CodeIndex ix, String path, List<Def> out, Map<Def, String> reg) {
        String want = normPath(path);
        for (Map.Entry<Path, List<String>> e : ix.lines.entrySet()) {
            Path f = e.getKey();
            if (isTest(ix.root, f)) continue;
            List<String> ls = e.getValue();
            boolean[] c = ix.code.get(f);
            for (int i = 0; i < ls.size(); i++) {
                if (!c[i]) continue;
                Reg r = registrationAt(ls, c, i);
                if (r == null || !pathMatches(want, r.literal())) continue;
                for (Def d : handlersAt(ix, f, ls, c, r.start())) {
                    out.add(d);
                    reg.put(d, r.line());
                }
            }
        }
    }

    /** What a registration points at: the def under a decorator, an inline callback, or the named function passed as the last argument. */
    private static List<Def> handlersAt(CodeIndex ix, Path f, List<String> ls, boolean[] c, int i) {
        if (ls.get(i).trim().startsWith("@")) {   // decorator style: the def follows
            for (int j = i + 1; j < Math.min(ls.size(), i + 12); j++) {
                if (!c[j] || ls.get(j).isBlank()) continue;
                if (CLASS_DECL.matcher(ls.get(j)).find()) return List.of();   // a class-level mapping is not a handler
                String n = defName(ls.get(j));
                if (n != null) return List.of(new Def(f, j, n));
            }
            return List.of();
        }
        StringBuilder window = new StringBuilder();
        for (int j = i; j < Math.min(ls.size(), i + 6); j++) window.append(ls.get(j)).append('\n');
        if (INLINE_HANDLER.matcher(window).find()) return List.of(new Def(f, i, "<handler>"));   // router.post("/x", (req, res) => { ... })
        List<Def> named = List.of();   // router.get("/x", auth, listAssets) / path("x/", views.list): the LAST argument is the handler
        Def here = new Def(f, i, "<route>");
        Matcher m = NAMED_ARG.matcher(ls.get(i));
        while (m.find()) {
            Call call = m.group(2) == null ? new Call(null, m.group(1)) : new Call(m.group(1), m.group(2));
            if (!ix.defs.containsKey(call.name())) continue;
            List<Def> hit = resolve(ix, call, here);
            if (!hit.isEmpty()) named = hit;
        }
        return named;
    }

    private static void reach(CodeIndex ix, List<Def> starts, Map<Def, Integer> depth, Map<Def, Def> parent,
                              Map<Def, CallLoop> callerLoop) {
        Deque<Def> queue = new ArrayDeque<>();
        for (Def s : starts) if (depth.putIfAbsent(s, 0) == null) queue.add(s);
        while (!queue.isEmpty() && depth.size() < 400) {   // bounded: a huge monolith must not make one click expensive
            Def d = queue.poll();
            int dd = depth.get(d);
            if (dd >= MAX_HOPS) continue;
            List<String> ls = ix.lines.get(d.file());
            boolean[] c = ix.code.get(d.file());
            for (Call call : callsIn(ls, c, d.line() + 1, bodyEnd(ls, c, d.line()))) {
                CallLoop edgeLoop = call.loopLine() > 0 ? new CallLoop(d, call.loopLine()) : callerLoop.get(d);
                for (Def x : resolve(ix, call, d)) {
                    if (depth.putIfAbsent(x, dd + 1) == null) {
                        parent.put(x, d);
                        if (edgeLoop != null) callerLoop.putIfAbsent(x, edgeLoop);
                        queue.add(x);
                    } else if (edgeLoop != null && callerLoop.putIfAbsent(x, edgeLoop) == null) {
                        if (edgeLoop.caller().equals(d)) parent.put(x, d);
                        if (depth.get(x) < MAX_HOPS) queue.add(x);
                    }
                }
            }
        }
    }

    /** controller -> service -> utility: "marketService.fetch(x)" prefers the fetch() of class MarketService / file market_service. */
    private static List<Def> resolve(CodeIndex ix, Call call, Def from) {
        List<Def> all = ix.defs.get(call.name());
        if (all == null) return List.of();
        List<Def> cand = new ArrayList<>();
        for (Def x : all) if (!x.equals(from) && !isTest(ix.root, x.file())) cand.add(x);
        if (cand.isEmpty()) return List.of();
        String r = call.receiver() == null ? "" : squash(call.receiver());
        if (r.length() >= 3 && !r.equals("self") && !r.equals("this") && !r.equals("cls")) {
            List<Def> byReceiver = new ArrayList<>();
            for (Def x : cand) {
                String file = x.file().getFileName().toString();
                int dot = file.lastIndexOf('.');
                if (nameMatch(r, squash(classOf(ix, x))) || nameMatch(r, squash(dot > 0 ? file.substring(0, dot) : file))) byReceiver.add(x);
            }
            if (!byReceiver.isEmpty()) return byReceiver.size() > 6 ? List.of() : byReceiver;
        }
        if (NOISE.contains(call.name())) return List.of();   // get / update / add: only followed when the receiver identifies the class
        if (cand.size() > 1) {
            List<Def> sameFile = new ArrayList<>();
            for (Def x : cand) if (x.file().equals(from.file())) sameFile.add(x);
            if (!sameFile.isEmpty()) return sameFile;
        }
        return cand.size() > 6 ? List.of() : cand;
    }

    private static String classOf(CodeIndex ix, Def d) {
        List<String> ls = ix.lines.get(d.file());
        boolean[] c = ix.code.get(d.file());
        int ind = indent(ls.get(d.line()));
        for (int i = d.line() - 1; i >= 0 && d.line() - i <= 600; i--) {
            if (!c[i] || ls.get(i).isBlank() || indent(ls.get(i)) >= ind) continue;
            Matcher m = CLASS.matcher(ls.get(i));
            if (m.find()) return m.group(1);
            ind = indent(ls.get(i));
        }
        return "";
    }

    private static String squash(String s) {
        return s == null ? "" : s.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
    }

    private static boolean nameMatch(String a, String b) {
        return !a.isEmpty() && !b.isEmpty() && (a.equals(b) || (Math.min(a.length(), b.length()) >= 4 && (a.contains(b) || b.contains(a))));
    }

    private static List<String> pathTo(CodeIndex ix, Def via, Map<Def, Def> parent, String route) {
        LinkedList<String> out = new LinkedList<>();
        Def cur = via;
        for (int guard = 0; cur != null && guard < 8; guard++, cur = parent.get(cur)) out.addFirst(label(ix, cur));
        if (!route.isBlank()) out.addFirst(route);
        return out;
    }

    // leaf call sites

    private static final Pattern PREFIX_ARG = Pattern.compile("prefix\\s*=\\s*[\"']([^\"']*)[\"']");
    private static final Pattern FIRST_LITERAL = Pattern.compile("[\"'`]([^\"'`\\r\\n]*)[\"'`]");
    /** Outbound HTTP client calls in Python/JS/Java/Go/etc. (excludes redis/cache/db/dict receivers). */
    private static final Pattern HTTP_CALL = Pattern.compile(
            "(?i)\\b(?:requests|httpx|aiohttp|axios|got|superagent|urllib3?|resttemplate|webclient|httpclient|okhttp\\w*"
                    + "|(?!(?:[A-Za-z0-9]*_)?(?:redis|cache|db|sql|mongo|pg|mysql|sqlite))(?:\\w*(?:http|api|rest|web)?client|\\w*session))"
                    + "\\s*\\.\\s*(?:get|post|put|patch|delete|head|options|request|send|exchange|retrieve|fetch\\w*)\\s*\\("
                    + "|\\b(?:fetch|urlopen|urlretrieve)\\s*\\(");
    /** Outbound database / cache calls (never matches in-memory "cached" dict variables). */
    private static final Pattern DB_CACHE_CALL = Pattern.compile(
            "(?i)\\b(?:\\w*redis\\w*|memcache\\w*|(?:\\w*_)?cache(?:_?(?:client|service|store|manager|backend|layer))?\\b"
                    + "|\\w*repo(?:sitory|s)?|\\w*dao|cursor|conn\\w*|engine|db|\\w*_db"
                    + "|\\w*(?:db|sql|mongo|pg|mysql|sqlite)\\w*client|collection|\\w*session)"
                    + "\\s*\\.\\s*(?:execute\\w*|query\\w*|find\\w*|fetch\\w*|select|insert\\w*|update\\w*|save\\w*|read\\w*|write\\w*"
                    + "|hget\\w*|hset\\w*|mget|mset|get|set|delete|del|publish|commit|scan\\w*)\\s*\\(");
    /** In-memory dict/map lookup with literal scalar/collection default: cached.get("price", 0), row.get("k", None). */
    private static final Pattern DICT_GET = Pattern.compile(
            "(?i)\\.get\\s*\\(\\s*[\"'][^\"'\\r\\n]+[\"']\\s*,\\s*(?:none|null|undefined|0|false|true|\"\"|''|\\[\\]|\\{\\})\\s*\\)");
    private static final Pattern IMPORT_FROM = Pattern.compile("^from\\s+([\\w.]+)\\s+import\\s+(.+)$");
    private static final Pattern IMPORT_PLAIN = Pattern.compile("^import\\s+([^'\"]+)$");
    private static final Pattern IMPORT_JS = Pattern.compile("^import\\s+(.+?)\\s+from\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern REQUIRE_JS = Pattern.compile("^(?:const|let|var)\\s+(.+?)\\s*=\\s*(?:await\\s+)?require\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Set<String> HINT_STOP = new HashSet<>(Arrays.asList(
            "http", "https", "www", "select", "from", "where", "insert", "update", "delete", "into", "values", "exception", "exceptions",
            "error", "errors", "java", "lang", "null", "true", "false", "call", "client", "server", "request", "response",
            "timeout", "connection", "refused", "failed", "route", "none", "localhost"));
    /** Standard-library and pure-compute modules: calling them is never the slow outbound call. */
    private static final Set<String> PURE_MODULES = new HashSet<>(Arrays.asList(
            "os", "sys", "re", "json", "math", "time", "datetime", "typing", "asyncio", "logging", "collections", "itertools", "functools",
            "pathlib", "uuid", "decimal", "random", "statistics", "dataclasses", "enum", "abc", "copy", "io", "hashlib", "base64", "csv",
            "threading", "contextlib", "warnings", "traceback", "string", "operator", "heapq", "bisect", "struct", "secrets", "textwrap",
            "inspect", "types", "numbers", "fractions", "zoneinfo", "calendar", "concurrent", "queue", "signal", "platform", "gc",
            "weakref", "pickle", "shutil", "tempfile", "glob", "argparse", "unittest", "pytest", "numpy", "pandas", "scipy", "pydantic",
            "fastapi", "starlette", "typing_extensions", "dateutil", "pytz",
            "path", "util", "events", "crypto", "assert", "fs", "stream", "url", "react", "react-dom", "lodash", "dayjs", "moment", "zod", "clsx"));

    private static String routeOf(Map<String, Object> ev) {
        String r = str(ev, "route");
        return r.isBlank() ? str(ev, "rootRoute") : r;   // SILENT_FAILURE stores its route as rootRoute
    }

    private static String normPath(String p) {
        String s = p.toLowerCase(Locale.ROOT).replaceAll("\\{[^}]*\\}", "{}").replaceAll("<[^>]*>", "{}").replaceAll("/+", "/");
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.startsWith("/") ? s : "/" + s;
    }

    /** FastAPI / Flask: the full URL is never written as one literal, it is prefix + prefix + decorator path. */
    private static void byPrefix(CodeIndex ix, String path, List<Def> out, Map<Def, String> reg) {
        String want = normPath(path);
        Set<String> global = new LinkedHashSet<>(List.of(""));
        Map<Path, Set<String>> local = new HashMap<>();
        for (Map.Entry<Path, List<String>> e : ix.lines.entrySet()) {
            boolean[] c = ix.code.get(e.getKey());
            List<String> ls = e.getValue();
            String fn = e.getKey().getFileName().toString().toLowerCase(Locale.ROOT);
            boolean jvm = fn.endsWith(".java") || fn.endsWith(".kt");
            boolean seenClass = false;
            for (int i = 0; i < ls.size(); i++) {
                if (!c[i]) continue;
                if (jvm && !seenClass) {   // the class-level @RequestMapping is the prefix of THIS file only
                    if (CLASS_DECL.matcher(ls.get(i)).find()) seenClass = true;
                    else {
                        Matcher cp = CLASS_PREFIX.matcher(ls.get(i));
                        if (cp.find()) local.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).add(cp.group(1));
                    }
                }
                Matcher m = PREFIX_ARG.matcher(ls.get(i));
                while (m.find()) {
                    global.add(m.group(1));
                    local.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).add(m.group(1));
                }
            }
        }
        for (Map.Entry<Path, List<String>> e : ix.lines.entrySet()) {
            Path f = e.getKey();
            if (isTest(ix.root, f)) continue;
            List<String> ls = e.getValue();
            boolean[] c = ix.code.get(f);
            Set<String> mine = new LinkedHashSet<>(List.of(""));
            mine.addAll(local.getOrDefault(f, Set.of()));
            for (int i = 0; i < ls.size(); i++) {
                if (!c[i]) continue;
                Reg r = registrationAt(ls, c, i);
                if (r == null) continue;
                String own = r.literal();
                boolean hit = false;
                for (String g : global) {
                    for (String l : mine) {
                        if (normPath(g + "/" + l + "/" + own).equals(want)) { hit = true; break; }
                    }
                    if (hit) break;
                }
                if (!hit) continue;
                for (Def d : handlersAt(ix, f, ls, c, r.start())) {
                    out.add(d);
                    reg.put(d, r.line());
                }
            }
        }
    }

    /** Words from the trace (peer host, db system, exception package, statement) that should reappear in the guilty line. */
    private static Set<String> hintTokens(Map<String, Object> ev) {
        Set<String> out = new LinkedHashSet<>();
        for (String key : List.of("peer", "signature", "statement", "failedCall", "bottleneck", "exceptionType", "dbSystem")) {
            Object v = ev.get(key);
            if (v == null) continue;
            for (String t : String.valueOf(v).toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
                if (t.length() >= 4 && !HINT_STOP.contains(t) && !t.matches("\\d+")) out.add(t);
            }
        }
        return out;
    }

    private static Set<String> ownNames(CodeIndex ix) {
        Set<String> out = new HashSet<>();
        for (Path p : ix.lines.keySet()) {
            for (Path seg : ix.root.relativize(p)) {
                String s = seg.toString().toLowerCase(Locale.ROOT);
                int dot = s.lastIndexOf('.');
                out.add(dot > 0 ? s.substring(0, dot) : s);
            }
        }
        return out;
    }

    private static boolean isExternal(String module, Set<String> own) {
        String m = module.trim();
        if (m.isEmpty() || m.startsWith(".") || m.startsWith("/") || m.startsWith("@/") || m.startsWith("~") || m.startsWith("node:")) return false;
        String root;
        if (m.startsWith("@")) {
            String[] p = m.split("/");
            root = p.length > 1 ? p[0] + "/" + p[1] : p[0];
        } else {
            root = m.split("[./]")[0];
        }
        root = root.toLowerCase(Locale.ROOT);
        return !own.contains(root) && !PURE_MODULES.contains(root);
    }

    private static void addAliases(Set<String> out, String spec) {
        String cleaned = spec.replace("{", " ").replace("}", " ").replace("(", " ").replace(")", " ").replace("*", " ");
        for (String part : cleaned.split(",")) {
            String p = part.trim();
            if (p.startsWith("as ")) p = p.substring(3);
            if (p.isEmpty()) continue;
            String[] as = p.split("\\s+as\\s+");
            String a = as[as.length - 1].trim();
            if (a.matches("[A-Za-z_$][\\w$]*")) out.add(a);
        }
    }

    /** Names a file binds to code that is NOT part of the project (import yfinance as yf -> yf), so yf.Ticker(...) counts as an external call. */
    private static Set<String> externalAliases(Path file, List<String> ls, boolean[] c, Set<String> own) {
        Set<String> out = new HashSet<>();
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean py = name.endsWith(".py");
        boolean js = name.matches(".*\\.(?:js|mjs|cjs|jsx|ts|tsx)$");
        if (!py && !js) return out;
        for (int i = 0; i < ls.size(); i++) {
            if (!c[i]) continue;
            String t = ls.get(i).trim().replaceAll("\\s+#.*$", "");
            if (t.length() > 300 || !(t.startsWith("import") || t.startsWith("from") || t.contains("require("))) continue;
            Matcher m;
            if (py && (m = IMPORT_FROM.matcher(t)).matches()) {
                if (isExternal(m.group(1), own)) addAliases(out, m.group(2));
            } else if (py && (m = IMPORT_PLAIN.matcher(t)).matches()) {
                for (String part : m.group(1).split(",")) {
                    String mod = part.trim().split("\\s+as\\s+")[0].trim();
                    if (isExternal(mod, own)) addAliases(out, part.contains(" as ") ? part : mod.split("\\.")[0]);
                }
            } else if (js && (m = IMPORT_JS.matcher(t)).find()) {
                if (isExternal(m.group(2), own)) addAliases(out, m.group(1));
            } else if (js && (m = REQUIRE_JS.matcher(t)).find()) {
                if (isExternal(m.group(2), own)) addAliases(out, m.group(1));
            }
        }
        return out;
    }

    /**
     * The request path is known (handler -> service -> utility); now find the line inside it that calls out.
     * Signals: an I/O call by shape, a call into a third-party library, words from the trace (peer host, db system),
     * a loop around it (for N+1 / retries) and depth (the deeper function is closer to the real call).
     */
    private static List<Match> leafSites(CodeIndex ix, String findingType, Map<String, Object> ev,
                                         Map<Def, Integer> depth, Map<Def, Def> parent, Map<Def, CallLoop> callerLoop, String route) {
        Set<String> hints = hintTokens(ev);
        String kind = str(ev, "kind");
        String bKind = str(ev, "bottleneckKind");
        boolean wantHttp = "http".equals(kind) || "http".equalsIgnoreCase(bKind);
        boolean wantDb = "db".equals(kind) || "db".equalsIgnoreCase(bKind);
        boolean repeats = findingType.equals("N_PLUS_ONE") || findingType.equals("RETRY_STORM") || findingType.equals("SEQUENTIAL_CALLS");
        Set<String> own = ownNames(ix);
        Map<Path, Set<String>> aliasCache = new HashMap<>();
        List<Match> out = new ArrayList<>();
        for (Map.Entry<Def, Integer> e : depth.entrySet()) {
            Def d = e.getKey();
            List<String> ls = ix.lines.get(d.file());
            boolean[] c = ix.code.get(d.file());
            Set<String> ext = aliasCache.computeIfAbsent(d.file(), f -> externalAliases(f, ls, c, own));
            int end = bodyEnd(ls, c, d.line());
            for (int i = d.line() + 1; i < end && i < ls.size(); i++) {
                if (!c[i]) continue;
                String line = ls.get(i);
                if (line.length() > 400) line = line.substring(0, 400);
                if (IMPORT.matcher(line).find()) continue;
                String low = line.toLowerCase(Locale.ROOT);
                int hit = 0;
                String tok = null;
                for (String h : hints) {
                    if (low.contains(h)) {
                        hit++;
                        if (tok == null) tok = h;
                    }
                }
                boolean dictLookup = DICT_GET.matcher(line).find();
                boolean httpIo = !dictLookup && HTTP_CALL.matcher(line).find();
                boolean dbCacheIo = !dictLookup && DB_CACHE_CALL.matcher(line).find();
                boolean io = wantHttp ? httpIo : wantDb ? dbCacheIo : (httpIo || dbCacheIo);
                String lib = null;
                Matcher m = CALL.matcher(line);
                while (m.find()) {
                    String a = m.group(1) != null ? m.group(1) : m.group(2);
                    if (ext.contains(a)) { lib = a; break; }
                }
                if (wantHttp && dbCacheIo && !httpIo && lib == null) continue;   // cache/DB lookup is not an HTTP call
                if (!io && lib == null && hit < 2) continue;   // never guess from one common word
                int loop = enclosingLoop(ls, c, i);
                CallLoop cl = callerLoop.get(d);
                boolean inLoop = loop > 0 || cl != null;
                int score = (io ? 3 : 0) + (lib != null ? 3 : 0) + 2 * Math.min(hit, 2)
                        + (inLoop ? (repeats ? 4 : 1) : 0) + 1 + Math.min(e.getValue(), 3);
                if (isModelOrMigration(ix.root, d.file())) score -= 3;
                if (score < 4) continue;

                List<String> cp = pathTo(ix, d, parent, route);
                int hops = Math.max(0, cp.size() - 2);
                StringBuilder w = new StringBuilder("This line ");
                if (lib != null) w.append("calls the external library '").append(lib).append("'");
                else if (httpIo) w.append("makes an outbound HTTP call");
                else if (dbCacheIo) w.append("makes a database or cache call");
                else w.append("mentions '").append(tok).append("' from the trace");
                if (tok != null && (lib != null || io)) w.append(" and mentions '").append(tok).append("', which also appears in the trace");
                if (loop > 0) {
                    String header = ls.get(loop - 1).trim();
                    w.append(", inside the loop on line ").append(loop).append(" (")
                            .append(header.length() > 80 ? header.substring(0, 80) + "..." : header).append(")");
                    if (ev.get("repeats") instanceof Number rep) w.append(" - the trace shows ").append(rep.intValue()).append(" identical calls in one request");
                    if (ev.get("attempts") instanceof Number att) w.append(" - the trace shows ").append(att.intValue()).append(" attempts in one request");
                } else if (cl != null) {
                    String clFile = ix.root.relativize(cl.caller().file()).toString().replace('\\', '/');
                    String clHeader = ix.lines.get(cl.caller().file()).get(cl.line() - 1).trim();
                    w.append(", called inside the loop at ").append(clFile).append(':').append(cl.line()).append(" (")
                            .append(clHeader.length() > 80 ? clHeader.substring(0, 80) + "..." : clHeader).append(")");
                    if (ev.get("repeats") instanceof Number rep) w.append(" - the trace shows ").append(rep.intValue()).append(" identical calls in one request");
                    if (ev.get("attempts") instanceof Number att) w.append(" - the trace shows ").append(att.intValue()).append(" attempts in one request");
                }
                w.append('.');
                w.append(hops == 0 ? " It sits in the request handler itself."
                        : " It is reached from the request handler through " + hops + " call" + (hops == 1 ? "" : "s") + ".");
                out.add(new Match(d.file(), i + 1, score, "traced", loop, cl != null, d, w.toString(), cp));
            }
        }
        return out;
    }

    private static String label(CodeIndex ix, Def d) {
        String rel = ix.root.relativize(d.file()).toString().replace('\\', '/');
        return rel + ":" + (d.line() + 1) + " " + (d.name().startsWith("<") ? "inline handler" : d.name() + "()");
    }

    private static Collection<Call> callsIn(List<String> ls, boolean[] c, int from, int to) {
        Map<CallRef, Call> out = new LinkedHashMap<>();
        for (int i = from; i < to && i < ls.size(); i++) {
            if (!c[i]) continue;
            int loop = enclosingLoop(ls, c, i);
            Matcher m = CALL.matcher(ls.get(i));
            while (m.find()) {
                String r = m.group(1);
                String n = m.group(2);
                if (n.length() < 3 || CONTROL.contains(n)) continue;
                CallRef ref = new CallRef(r, n);
                Call prev = out.get(ref);
                if (prev == null || (prev.loopLine() == 0 && loop > 0)) {
                    out.put(ref, new Call(r, n, i + 1, loop));
                }
            }
        }
        return out.values();
    }

    // structure

    /** The line where the function that starts on ls[start] ends: the first code line back at (or left of) its indentation. */
    static int bodyEnd(List<String> ls, boolean[] c, int start) {
        int base = indent(ls.get(start));
        int end = Math.min(ls.size(), start + 250);
        for (int i = start + 1; i < end; i++) {
            String l = ls.get(i);
            if (l.isBlank() || !c[i] || l.trim().startsWith(")")) continue;   // ") -> dict:" closes a multi-line signature
            if (indent(l) <= base) return i;
        }
        return end;
    }

    /** 1-based line of the loop that contains ls[idx], or 0. The iterable of a loop header ("for a in query.all():") is not inside it. */
    static int enclosingLoop(List<String> ls, boolean[] c, int idx) {
        String self = ls.get(idx).trim();
        if (!LOOP_STATEMENT.matcher(self).find() && LOOP_INLINE.matcher(ls.get(idx)).find()) return idx + 1;
        int indent = indent(ls.get(idx));
        for (int i = idx - 1; i >= 0 && idx - i <= 200; i--) {
            if (!c[i] || ls.get(i).isBlank()) continue;
            int ind = indent(ls.get(i));
            if (ind >= indent) continue;
            if (LOOP_HEADER.matcher(ls.get(i).trim()).find()) return i + 1;
            if (defName(ls.get(i)) != null) break;        // function boundary
            indent = ind;                                 // keep climbing the enclosing blocks
        }
        if (!LOOP_STATEMENT.matcher(self).find()) {
            int startIndent = indent(ls.get(idx));
            for (int j = idx + 1; j < ls.size() && j - idx <= 6; j++) {
                if (!c[j] || ls.get(j).isBlank()) continue;
                String next = ls.get(j).trim();
                if (defName(next) != null) break;
                int ind = indent(ls.get(j));
                if (ind < startIndent && !next.startsWith("]") && !next.startsWith(")")) break;
                if (LOOP_COMP_TRAIL.matcher(next).find()) return j + 1;
                if (next.endsWith("]") || next.endsWith(")")) break;
            }
        }
        return 0;
    }

    private static Def enclosingDef(CodeIndex ix, Path f, int idx) {
        List<String> ls = ix.lines.get(f);
        boolean[] c = ix.code.get(f);
        int indent = indent(ls.get(idx));
        for (int i = idx - 1; i >= 0 && idx - i <= 400; i--) {
            if (!c[i] || ls.get(i).isBlank()) continue;
            int ind = indent(ls.get(i));
            if (ind >= indent) continue;
            String n = defName(ls.get(i));
            if (n != null) return new Def(f, i, n);
            indent = ind;
        }
        return null;
    }

    static String defName(String line) {
        for (Pattern p : DEFS) {
            Matcher m = p.matcher(line);
            if (m.find() && !CONTROL.contains(m.group(1))) return m.group(1);
        }
        return null;
    }

    // helpers

    static int indent(String l) {
        int n = 0;
        for (int i = 0; i < l.length(); i++) {
            char ch = l.charAt(i);
            if (ch == ' ') n++;
            else if (ch == '\t') n += 4;
            else break;
        }
        return n;
    }

    private static boolean isTest(Path root, Path f) {
        String s = ("/" + root.relativize(f).toString().replace('\\', '/')).toLowerCase(Locale.ROOT);
        return s.contains("/test/") || s.contains("/tests/") || s.contains("__tests__") || s.contains("/test_")
                || s.contains(".test.") || s.contains("_test.") || s.contains(".spec.");
    }

    private static boolean isModelOrMigration(Path root, Path f) {
        String s = ("/" + root.relativize(f).toString().replace('\\', '/')).toLowerCase(Locale.ROOT);
        return s.contains("/migrations/") || s.contains("/migration/") || s.contains("/alembic/") || s.contains("/models/")
                || s.contains("/entities/") || s.contains("/entity/") || s.contains("/seeds/") || s.contains("/fixtures/");
    }

    private static boolean ownsService(Path root, Path f, String service) {
        if (service == null || service.isBlank()) return false;
        String s = ("/" + root.relativize(f).toString().replace('\\', '/')).toLowerCase(Locale.ROOT);
        return s.contains("/" + service.toLowerCase(Locale.ROOT) + "/");
    }

    private static boolean hasWord(String line, String word) {
        return word != null && !word.isBlank()
                && Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(word) + "(?![A-Za-z0-9_])").matcher(line).find();
    }

    private static boolean containsIgnoreCase(String s, String needle) {
        for (int i = 0; i + needle.length() <= s.length(); i++) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) return true;
        }
        return false;
    }

    private static String singular(String s) {
        String l = s.toLowerCase(Locale.ROOT);
        if (l.endsWith("ies") && l.length() > 3) return l.substring(0, l.length() - 3) + "y";
        if (l.matches(".*(sses|uses|ches|shes|xes|zes)$")) return l.substring(0, l.length() - 2);
        if (l.endsWith("us") || l.endsWith("is") || l.endsWith("ss")) return l;
        if (l.endsWith("s") && l.length() > 2) return l.substring(0, l.length() - 1);
        return l;
    }

    private static String pascal(String s) {
        StringBuilder b = new StringBuilder();
        for (String part : s.split("[_\\-\\s]+")) {
            if (!part.isEmpty()) b.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return b.toString();
    }

    private static String lowerFirst(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v);
    }
}
