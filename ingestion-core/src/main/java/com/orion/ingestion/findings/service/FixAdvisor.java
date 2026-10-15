package com.orion.ingestion.findings.service;

import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.dto.FixSuggestion;
import com.orion.ingestion.findings.entity.FindingEntity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

@Service
public class FixAdvisor {

    private final com.orion.ingestion.config.RuntimeSettings settings;

    public FixAdvisor(com.orion.ingestion.config.RuntimeSettings settings) {
        this.settings = settings;
    }

    public List<FixSuggestion> advise(FindingEntity f, Map<String, Object> ev) {
        String lang = "webjs".equals(str(ev, "language")) ? "nodejs" : str(ev, "language");
        FindingType type = f.getType();
        return switch (type) {
            case N_PLUS_ONE -> nPlusOne(f, ev, lang);
            case SLOW_QUERY -> slowQuery(f, ev, lang);
            case SLOW_ENDPOINT -> slowEndpoint(f, ev, lang);
            case SEQUENTIAL_CALLS -> sequentialCalls(f, ev, lang);
            case RETRY_STORM -> retryStorm(f, ev, lang);
            case SILENT_EXCEPTION -> silentException(f, ev, lang);
            case SILENT_FAILURE -> silentFailure(f, ev, lang);
            case ERROR_ORIGIN -> errorOrigin(f, ev, lang);
            case MEMORY_PRESSURE, OOM_KILLED -> memory(f, ev, lang);
            case CRASH_LOOP -> crash(f, ev);
            case UNHEALTHY_CONTAINER -> unhealthy(f, ev);
            case LOG_ERROR -> logError(f, ev, lang);
            case TIMEOUT -> timeout(f, ev, lang);
            case UNBOUNDED_QUERY -> unbounded(f, ev, lang);
        };
    }

    private List<FixSuggestion> timeout(FindingEntity f, Map<String, Object> ev, String lang) {
        String peer = str(ev, "peer");
        return List.of(
                tip("explicit-timeouts", "Set explicit connect and read timeouts",
                        "The call to " + (peer.isBlank() ? "the dependency" : peer) + " timed out. Without a bounded timeout a slow dependency holds request threads until the whole service stalls.",
                        List.of("Set a connect timeout of about 1 s and a read timeout just above the dependency's p99",
                                "Return a fast explicit error or a cached fallback when the timeout fires",
                                "Check the dependency's own findings: the timeout may only be a symptom"),
                        lang, timeoutCode(lang), "LOW"),
                tip("breaker", "Add a circuit breaker with bounded retries",
                        "Stops callers from piling onto a struggling dependency.",
                        List.of("Open the circuit after repeated timeouts",
                                "Retry only idempotent calls, with exponential backoff and jitter"),
                        lang, retryCode(lang), "LOW"));
    }

    private List<FixSuggestion> unbounded(FindingEntity f, Map<String, Object> ev, String lang) {
        List<String> tables = ev.get("tables") instanceof List<?> l
                ? l.stream().map(o -> String.valueOf((Object) o)).toList() : List.of();
        String table = tables.isEmpty() ? "the table" : tables.get(0);
        return List.of(
                tip("paginate", "Paginate or bound the query",
                        "This SELECT on " + table + " has no WHERE or LIMIT: it reads every row on every call and degrades as data grows.",
                        List.of("Add a LIMIT with keyset or page-based pagination",
                                "Select only the columns the caller needs",
                                "If the whole set is really needed, cache it with a TTL"),
                        lang, paginateCode(lang), "LOW"),
                tip("cache-bounded", "Cache the result",
                        "Reference data that rarely changes should not hit the database on every request.",
                        List.of("Cache with a TTL and evict on writes"),
                        lang, cacheCode(lang), "LOW"));
    }

    private List<FixSuggestion> nPlusOne(FindingEntity f, Map<String, Object> ev, String lang) {
        List<FixSuggestion> list = new ArrayList<>();
        boolean db = "db".equals(str(ev, "kind"));
        if (db) {
            list.add(tip("batch-sql", "Batch database fetching",
                    "Fetch related rows in a single query using IN clauses, JOINs or ORM entity graphs.",
                    List.of("Identify the parent collection and batch child IDs", "Replace per-item query with a batch query"),
                    lang, batchSql(lang), "LOW"));
        } else {
            list.add(tip("batch-http", "Batch HTTP / client requests",
                    "Replace repeated downstream HTTP calls with a batch endpoint.",
                    List.of("Implement a bulk request endpoint in downstream service", "Call the bulk API once per request"),
                    lang, batchHttp(lang), "LOW"));
        }
        list.add(tip("cache", "Add caching layer",
                "Cache frequently requested identical queries in memory or Redis.",
                List.of("Wrap call with cache annotations", "Set appropriate TTL and invalidation"),
                lang, cacheCode(lang), "LOW"));
        return list;
    }

    private List<FixSuggestion> slowQuery(FindingEntity f, Map<String, Object> ev, String lang) {
        List<FixSuggestion> list = new ArrayList<>();
        String ddl = str(ev, "indexDdl");
        if (!ddl.isBlank()) {
            list.add(tip("add-index", "Add Database Index",
                    "Adding a covering index speeds up query filtering significantly.",
                    List.of("Run the generated DDL concurrently on the target database", "Verify EXPLAIN query plan"),
                    "sql", ddl, "LOW"));
        }
        list.add(tip("cache-query", "Cache query results",
                "Store repeated query results in cache to reduce database load.",
                List.of("Add cache lookup before querying database", "Set TTL and evict on update"),
                lang, cacheCode(lang), "LOW"));
        return list;
    }

    private List<FixSuggestion> slowEndpoint(FindingEntity f, Map<String, Object> ev, String lang) {
        List<FixSuggestion> list = new ArrayList<>();
        String kind = str(ev, "bottleneckKind");
        String bName = str(ev, "bottleneck");
        if ("db".equals(kind)) {
            String ddl = Normalizers.indexDdl(str(ev, "dbSystem"), Normalizers.tables(bName), Normalizers.whereColumns(bName));
            list.add(tip("explain-db", "Inspect the plan of the dominant query",
                    "The database query '" + Normalizers_shorten(bName) + "' accounts for most of the endpoint latency.",
                    List.of("Replace the ? placeholders with real values from a slow request",
                            "Look for sequential scans on large tables in the plan"),
                    "sql", "EXPLAIN (ANALYZE, BUFFERS) " + bName, "LOW"));
            if (ddl != null) {
                list.add(tip("add-index", "Add an index for the filtered columns",
                        "The WHERE columns of this query are not covered by an index (inferred from the statement).",
                        List.of("Ship the DDL as a migration (e.g. Flyway V__add_index.sql)", "Re-run EXPLAIN to confirm an index scan"),
                        "sql", ddl, "LOW"));
            }
        } else if ("self".equals(kind)) {
            list.add(tip("profile-code", "Profile in-process CPU / work",
                    "Most of the time is spent in application-level processing or serialization.",
                    List.of("Profile CPU and memory allocation under load", "Inspect serialization and blocking loops"),
                    "shell", profileCmd(lang), "LOW"));
        } else {
            list.add(tip("resilience", "Add timeout and circuit breaker",
                    "Prevent downstream delays from stalling the entire endpoint.",
                    List.of("Configure request timeouts", "Enable circuit breaker for downstream calls"),
                    lang, retryCode(lang), "LOW"));
        }
        return list;
    }

    private List<FixSuggestion> sequentialCalls(FindingEntity f, Map<String, Object> ev, String lang) {
        return List.of(tip("parallelize", "Execute downstream calls in parallel",
                "Independent calls can run concurrently to reduce total duration.",
                List.of("Group independent asynchronous calls", "Wait for all results concurrently"),
                lang, parallelCode(lang), "LOW"));
    }

    private List<FixSuggestion> retryStorm(FindingEntity f, Map<String, Object> ev, String lang) {
        return List.of(tip("backoff", "Add Exponential Backoff & Circuit Breaker",
                "Prevent cascading failures by backing off on errors.",
                List.of("Configure exponential backoff multiplier", "Set sliding window circuit breaker"),
                lang, retryCode(lang), "LOW"));
    }

    private List<FixSuggestion> silentException(FindingEntity f, Map<String, Object> ev, String lang) {
        return List.of(tip("record-exception", "Propagate or record exception status in OTel span",
                "Mark the span as failed or propagate the exception so telemetry captures it.",
                List.of("Set span status to ERROR on catch", "Avoid swallowing unexpected exceptions"),
                lang, swallowCode(lang), "LOW"));
    }

    private List<FixSuggestion> silentFailure(FindingEntity f, Map<String, Object> ev, String lang) {
        return List.of(tip("outbox-pattern", "Transactional Outbox / Fallback handling",
                "Ensure state consistency when downstream writes fail.",
                List.of("Save intent to transactional outbox", "Asynchronously retry via relay worker"),
                lang, fallbackCode(lang), "MEDIUM"));
    }

    private List<FixSuggestion> errorOrigin(FindingEntity f, Map<String, Object> ev, String lang) {
        String loc = str(ev, "codeLocation");
        String chain = ev.get("callChain") instanceof List<?> l && l.size() > 1
                ? " Request path: " + l.stream().map(o -> String.valueOf((Object) o)).collect(java.util.stream.Collectors.joining(" -> ")) + "."
                : "";
        return List.of(tip("fix-bug", "Fix exception origin in code",
                "Failure starts here: " + (loc.isBlank() ? f.getService() : loc) + "." + chain,
                List.of("Inspect stack trace and code location", "Add defensive checks / validation"),
                lang, null, "LOW"));
    }

    private List<FixSuggestion> memory(FindingEntity f, Map<String, Object> ev, String lang) {
        int curr = (int) num(ev, "memLimitMb");
        List<FixSuggestion> out = new ArrayList<>();
        if ("kubernetes".equals(str(ev, "platform"))) {
            int next = curr > 0 ? Math.max(curr + 1, (int) Math.floor(curr * (1 + settings.policy().maxMemoryIncreasePercent() / 100.0))) : 0;
            String yaml = next > 0
                    ? "resources:\n  requests:\n    memory: " + Math.max(64, curr / 2) + "Mi\n  limits:\n    memory: " + next + "Mi"
                    : "resources:\n  limits:\n    memory: <set a limit sized from observed usage>";
            out.add(tip("k8s-memory-limit", "Raise the memory limit in your Helm values / manifest",
                    "The pod was OOMKilled (current limit: " + (curr > 0 ? curr + " MiB" : "none") + "). ORION does not patch live Deployments; change it in Git so it survives the next deploy.",
                    List.of("Apply the snippet to the chart values or Deployment spec", "Roll out and watch restartCount for 24h",
                            "If usage climbs back to the limit, profile for a leak instead of raising it again"),
                    "yaml", yaml, "LOW"));
        } else if (curr > 0) {
            var pol = settings.policy();
            int pct = pol.maxMemoryIncreasePercent();
            int next = Math.min(Math.max(curr + 1, (int) Math.floor(curr * (1 + pct / 100.0))), pol.maxMemoryLimitMb());
            if (next <= curr) {
                out.add(tip("mem-ceiling", "Already at the memory policy ceiling",
                        "The limit (" + curr + " MB) cannot be raised automatically: the policy allows at most " + pol.maxMemoryLimitMb() + " MB.",
                        List.of("Profile heap allocations (below) before asking an admin to raise the ceiling in Settings"),
                        null, null, "LOW"));
            } else {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("current_limit_mb", curr);
                params.put("new_limit_mb", next);
                params.putAll(pin(ev));
                out.add(action("increase-mem", "Raise memory limit " + curr + " -> " + next + " MB (+" + Math.round((next - curr) * 100.0 / curr) + "%)",
                        "Raises the container limit by at most " + pct + "% through the Remediation Gate. This buys time; it does not fix a leak.",
                        List.of("Send through the Remediation Gate (policy check, ledger, approval)",
                                "Watch memory for 24h; if usage climbs back to the limit, profile for a leak"),
                        "LOW", "INCREASE_MEMORY_LIMIT", f.getService(), params));
            }
        } else {
            out.add(tip("host-memory", "No container memory limit is set",
                    "The container has no limit, so the kill came from host memory pressure. Raising a limit does not apply.",
                    List.of("Set an explicit memory limit (deploy.resources.limits.memory) so one service cannot starve the host",
                            "Find the leak or oversized cache with the profiling step below"),
                    null, null, "LOW"));
        }
        out.add(tip("profile-mem", "Profile heap allocations",
                "Analyze memory footprint and check for leaks.",
                List.of("Capture a heap dump or memory profile under load", "Look for unbounded caches, static collections and unclosed resources"),
                "shell", profileCmd(lang), "LOW"));
        return out;
    }

    private List<FixSuggestion> logError(FindingEntity f, Map<String, Object> ev, String lang) {
        List<FixSuggestion> out = new ArrayList<>(fromLogs(ev));
        String exc = str(ev, "exceptionType");
        String loc = str(ev, "codeLocation");
        out.add(tip("fix-log-error", "Fix the error at its source",
                "The container logged " + (exc.isBlank() ? "an error" : exc) + (loc.isBlank() ? "." : " at " + loc + "."),
                List.of("Open the located code under 'Code and one-click fix', or copy the fix brief into your editor",
                        "Reproduce it with the stack trace in Evidence",
                        "Add a regression test"),
                null, null, "LOW"));
        return out;
    }

    private List<FixSuggestion> crash(FindingEntity f, Map<String, Object> ev) {
        List<FixSuggestion> out = new ArrayList<>(fromLogs(ev));
        out.add(action("restart-container", "Restart container",
                "A restart only helps if the cause was transient; the diagnosis above tells you if it is.",
                List.of("Trigger container restart", "Verify startup logs and health status"),
                "LOW", "RESTART_CONTAINER", f.getService(), pin(ev)));
        return out;
    }

    private List<FixSuggestion> unhealthy(FindingEntity f, Map<String, Object> ev) {
        List<FixSuggestion> out = new ArrayList<>(fromLogs(ev));
        out.add(action("restart-unhealthy", "Restart container",
                "Restart the container failing health checks.",
                List.of("Trigger container restart", "Verify health check endpoint returns 200"),
                "LOW", "RESTART_CONTAINER", f.getService(), pin(ev)));
        return out;
    }

    // ---- diagnosis from the actual crash logs ---------------------------------------------------------------

    private record Sig(Pattern pattern, String id, String title, String why, List<String> steps) {}

    private static Sig sig(String regex, String id, String title, String why, String... steps) {
        return new Sig(Pattern.compile(regex, Pattern.CASE_INSENSITIVE), id, title, why, List.of(steps));
    }

    private static final List<Sig> SIGNATURES = List.of(
            sig("LazyInitializationException|could not initialize proxy|no Session", "lazy-init",
                    "Lazy Hibernate relation read outside a transaction",
                    "A lazy JPA association was touched after the session closed (typical in @Scheduled jobs and async code).",
                    "Annotate the service method with @Transactional(readOnly = true) so the session stays open",
                    "Or fetch what you need up front: JOIN FETCH / @EntityGraph, or map to a DTO inside the transaction"),
            sig("address already in use|EADDRINUSE|bind: address", "port-in-use", "Port already in use",
                    "The process cannot bind its port because something else, often a stale instance, holds it.",
                    "Look for a second copy of the service or another container publishing the same port",
                    "Change the listen port or remove the conflicting mapping"),
            sig("connection refused|ECONNREFUSED|could not connect to server|UnknownHostException|no such host|name or service not known",
                    "dependency-unreachable", "A dependency is unreachable",
                    "The service stops because a database, broker or API it needs is down or its address is wrong.",
                    "Verify host name and port in the service configuration",
                    "Confirm the dependency is healthy and on the same network",
                    "Add startup retries with backoff, or a depends_on health condition"),
            sig("password authentication failed|access denied for user|authentication failed|invalid credentials|invalid password",
                    "credentials", "Credentials were rejected",
                    "A dependency refused the configured username/password or token.",
                    "Compare the configured secret with the one the dependency expects",
                    "Check whether the secret was rotated without restarting this service"),
            sig("ModuleNotFoundError|ImportError|Cannot find module|ClassNotFoundException|NoClassDefFoundError|no module named",
                    "missing-dependency", "A code dependency is missing from the image",
                    "The runtime could not load a module/class at startup.",
                    "Rebuild the image so the dependency is installed (lockfile in sync?)",
                    "Check multi-stage builds copy node_modules / site-packages / the fat jar"),
            sig("OutOfMemoryError|heap out of memory|java heap space", "heap-oom", "Application heap exhausted",
                    "The language runtime ran out of heap, which is separate from the container limit.",
                    "Raise -Xmx / --max-old-space-size to fit inside the container limit",
                    "Profile heap allocations for unbounded caches or collections"),
            sig("permission denied|EACCES|read-only file system", "permission", "Permission problem",
                    "The process cannot read or write a path it needs.",
                    "Check the image USER and the ownership of mounted volumes",
                    "Do not write outside a writable volume or /tmp"),
            sig("no such file or directory|ENOENT|FileNotFoundException|environment variable .{0,60}(not set|required|missing)|missing required",
                    "missing-config", "Missing file or configuration",
                    "A required file or environment variable is absent.",
                    "Compare the container environment with the variables the application requires",
                    "Check volume mounts and relative paths"),
            sig("relation \".+\" does not exist|table .+ doesn't exist|flyway.{0,80}(fail|error|exception|checksum)|liquibase.{0,80}(fail|error|exception)|migration (failed|checksum)|schema.validation",
                    "schema", "Database schema problem",
                    "The schema does not match what the code expects, or a migration failed.",
                    "Run or repair the pending migration", "Check the migration history table for a failed entry"),
            sig("too many open files|EMFILE|too many connections|HikariPool.{0,40}(timeout|unable)|pool .{0,20}exhaust",
                    "resource-exhaustion", "A resource pool or limit was exhausted",
                    "File descriptors or connections ran out.",
                    "Find the leak (unclosed streams/connections)", "Raise the limit only after confirming it is not a leak"),
            sig("segmentation fault|SIGSEGV|exec format error|illegal instruction", "native-crash", "Native crash or wrong platform binary",
                    "A native library crashed, or the image was built for another CPU architecture.",
                    "Rebuild for the host architecture (linux/amd64 vs arm64)", "Check native dependencies for known crashes"));

    private List<FixSuggestion> fromLogs(Map<String, Object> ev) {
        List<FixSuggestion> out = new ArrayList<>();
        String hay = str(ev, "logTail") + "\n" + str(ev, "healthOutput");
        for (Sig s : SIGNATURES) {
            if (out.size() >= 3) break;
            String hit = firstMatchingLine(s.pattern(), hay);
            if (hit != null) {
                out.add(tip(s.id(), s.title(), s.why() + " Matched log line: \"" + Normalizers.shorten(hit.trim(), 160) + "\"",
                        s.steps(), null, null, "LOW"));
            }
        }
        String exit = exitCodeHint(ev);
        if (exit != null) out.add(tip("exit-code", "What the exit code means", exit,
                List.of("Read the last log lines in Evidence", "Reproduce locally with the same image and environment"), null, null, "LOW"));
        return out;
    }

    private static String firstMatchingLine(Pattern p, String text) {
        for (String line : text.split("\\R")) if (p.matcher(line).find()) return line;
        return null;
    }

    private static String exitCodeHint(Map<String, Object> ev) {
        if (!(ev.get("exitCode") instanceof Number n)) return null;
        int c = n.intValue();
        return switch (c) {
            case 1, 2 -> "Exit code " + c + ": the application stopped itself with an error; the log lines hold the cause.";
            case 126 -> "Exit code 126: the entrypoint exists but is not executable (permissions or wrong architecture).";
            case 127 -> "Exit code 127: the command in ENTRYPOINT/CMD was not found in the image.";
            case 137 -> "Exit code 137: SIGKILL, usually the kernel OOM killer or a kill after failed health checks.";
            case 139 -> "Exit code 139: segmentation fault in native code, or a binary for another platform.";
            case 143 -> "Exit code 143: SIGTERM, a normal stop request. Check what keeps stopping it.";
            default -> null;
        };
    }

    private static String batchSql(String lang) {
        return switch (lang) {
            case "java" -> "// Spring Data JPA: use @EntityGraph or IN query\n@Query(\"SELECT o FROM OrderItem o WHERE o.order.id IN :orderIds\")\nList<OrderItem> findByOrderIds(@Param(\"orderIds\") List<Long> orderIds);";
            case "python" -> "# SQLAlchemy: select inload\nstmt = select(Order).options(selectinload(Order.items)).where(Order.id.in_(order_ids))";
            case "nodejs" -> "// Prisma: include relations\nconst orders = await prisma.order.findMany({ where: { id: { in: orderIds } }, include: { items: true } });";
            default -> "SELECT * FROM order_items WHERE order_id IN (?, ?, ?);";
        };
    }

    private static String batchHttp(String lang) {
        return switch (lang) {
            case "java" -> "List<User> users = client.getUsersBulk(userIds);";
            case "python" -> "users = await client.post('/users/bulk', json={'ids': user_ids})";
            case "nodejs" -> "const users = await client.post('/users/bulk', { ids: userIds });";
            default -> "POST /bulk { ids: [...] }";
        };
    }

    private static String cacheCode(String lang) {
        return switch (lang) {
            case "java" -> "@Cacheable(value = \"orders\", key = \"#id\")\npublic Order getOrder(Long id) { return repo.findById(id).orElse(null); }";
            case "python" -> "@cache(expire=300)\nasync def get_order(id: int): ...";
            case "nodejs" -> "const cached = await redis.get(`order:${id}`);\nif (cached) return JSON.parse(cached);";
            default -> null;
        };
    }

    private static String retryCode(String lang) {
        return switch (lang) {
            case "java" -> "# application.yml (Resilience4j)\nresilience4j:\n  retry.instances.upstream:\n    max-attempts: 3\n    wait-duration: 300ms\n    enable-exponential-backoff: true\n    exponential-backoff-multiplier: 2\n    enable-randomized-wait: true\n    randomized-wait-factor: 0.5\n  circuitbreaker.instances.upstream:\n    sliding-window-size: 20\n    failure-rate-threshold: 50\n    wait-duration-in-open-state: 10s\n# then annotate the call: @Retry(name = \"upstream\") @CircuitBreaker(name = \"upstream\")";
            case "python" -> "from tenacity import retry, stop_after_attempt, wait_random_exponential, retry_if_exception_type\n\n@retry(stop=stop_after_attempt(3), wait=wait_random_exponential(multiplier=0.3, max=5),\n       retry=retry_if_exception_type((httpx.TimeoutException, httpx.ConnectError)))\nasync def call_upstream(): ...";
            case "nodejs" -> "import pRetry from 'p-retry';\nconst data = await pRetry(() => fetchUpstream(), { retries: 2, factor: 2, minTimeout: 300, randomize: true });";
            case "go" -> "// github.com/cenkalti/backoff/v4: bounded retries, jittered exponential backoff\nop := func() error { return callUpstream(ctx) }\nb := backoff.WithContext(backoff.WithMaxRetries(backoff.NewExponentialBackOff(), 2), ctx)\nerr := backoff.Retry(op, b)";
            case "rust" -> "// tokio-retry: bounded retries, jittered exponential backoff\nuse tokio_retry::{strategy::{jitter, ExponentialBackoff}, Retry};\nlet strategy = ExponentialBackoff::from_millis(300).map(jitter).take(2);\nlet res = Retry::spawn(strategy, || call_upstream()).await;";
            default -> null;
        };
    }

    private static String timeoutCode(String lang) {
        return switch (lang) {
            case "java" -> "HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();\nHttpRequest request = HttpRequest.newBuilder(uri)\n        .timeout(Duration.ofSeconds(2))   // response timeout per request\n        .GET().build();";
            case "python" -> "import httpx\n\nclient = httpx.AsyncClient(timeout=httpx.Timeout(2.0, connect=1.0))";
            case "nodejs" -> "const res = await fetch(url, { signal: AbortSignal.timeout(2000) });";
            case "go" -> "client := &http.Client{Timeout: 2 * time.Second}";
            case "rust" -> "let client = reqwest::Client::builder()\n    .connect_timeout(std::time::Duration::from_secs(1))\n    .timeout(std::time::Duration::from_secs(2))\n    .build()?;";
            default -> null;
        };
    }

    private static String paginateCode(String lang) {
        return switch (lang) {
            case "java" -> "Page<Order> page = orderRepository.findAll(PageRequest.of(0, 50, Sort.by(\"id\")));";
            case "python" -> "rows = session.scalars(select(Order).order_by(Order.id).limit(50).offset(page * 50)).all()";
            case "nodejs" -> "const rows = await prisma.order.findMany({ take: 50, skip: page * 50, orderBy: { id: 'asc' } });";
            default -> "SELECT ... FROM t ORDER BY id LIMIT 50 OFFSET 0;";
        };
    }

    private static String swallowCode(String lang) {
        return switch (lang) {
            case "java" -> "Span span = Span.current();\ntry {\n    doWork();\n} catch (Exception e) {\n    span.recordException(e);\n    span.setStatus(StatusCode.ERROR, String.valueOf(e.getMessage())); // stays visible to error-rate alerts\n    throw e; // or return an explicit error result\n}";
            case "python" -> "from opentelemetry import trace\n\nspan = trace.get_current_span()\ntry:\n    do_work()\nexcept Exception as exc:\n    span.record_exception(exc)\n    span.set_status(trace.Status(trace.StatusCode.ERROR, str(exc)))\n    raise";
            case "nodejs" -> "import { trace, SpanStatusCode } from '@opentelemetry/api';\n\ntry {\n  await doWork();\n} catch (err) {\n  const span = trace.getActiveSpan();\n  span?.recordException(err);\n  span?.setStatus({ code: SpanStatusCode.ERROR, message: err.message });\n  throw err;\n}";
            default -> null;
        };
    }

    private static String fallbackCode(String lang) {
        return switch (lang) {
            case "java" -> "// Outbox pattern: the intent is committed with the business data and retried by a relay job\n@Transactional\npublic void placeOrder(Order o) {\n    orderRepo.save(o);\n    outboxRepo.save(new OutboxEvent(\"payment.requested\", o.getId()));\n}";
            case "python" -> "async with session.begin():\n    session.add(order)\n    session.add(OutboxEvent(topic=\"payment.requested\", key=order.id))  # relayed + retried by a worker";
            case "nodejs" -> "await db.transaction(async (trx) => {\n  await trx('orders').insert(order);\n  await trx('outbox').insert({ topic: 'payment.requested', key: order.id });\n});";
            default -> null;
        };
    }

    private static String parallelCode(String lang) {
        return switch (lang) {
            case "java" -> "var a = CompletableFuture.supplyAsync(() -> clientA.fetch(id), executor).orTimeout(2, TimeUnit.SECONDS);\nvar b = CompletableFuture.supplyAsync(() -> clientB.fetch(id), executor).orTimeout(2, TimeUnit.SECONDS);\nCompletableFuture.allOf(a, b).join();\nvar result = combine(a.join(), b.join());";
            case "python" -> "a, b = await asyncio.gather(\n    asyncio.wait_for(client_a.get(url_a), timeout=2),\n    asyncio.wait_for(client_b.get(url_b), timeout=2),\n)";
            case "nodejs" -> "const withTimeout = (p, ms = 2000) => Promise.race([p, new Promise((_, rej) => setTimeout(() => rej(new Error('timeout')), ms))]);\nconst [a, b] = await Promise.all([withTimeout(fetchA()), withTimeout(fetchB())]);";
            case "go" -> "g, ctx := errgroup.WithContext(ctx)\nvar a A\nvar b B\ng.Go(func() (err error) { a, err = clientA.Fetch(ctx, id); return })\ng.Go(func() (err error) { b, err = clientB.Fetch(ctx, id); return })\nif err := g.Wait(); err != nil { return err }";
            case "rust" -> "let (a, b) = tokio::join!(client_a.fetch(id), client_b.fetch(id));\nlet (a, b) = (a?, b?);";
            default -> null;
        };
    }

    private static String profileCmd(String lang) {
        return switch (lang) {
            case "java" -> "# async-profiler: 60 s CPU flame graph of the running JVM\nasprof -d 60 -e cpu -f /tmp/cpu.html <pid>\n# or built-in JFR\njcmd <pid> JFR.start duration=60s filename=/tmp/rec.jfr";
            case "python" -> "pip install py-spy\npy-spy record -d 60 -o profile.svg --pid <pid>";
            case "nodejs" -> "node --cpu-prof --cpu-prof-dir=./prof server.js\n# or: npx clinic flame -- node server.js";
            case "go" -> "go tool pprof -http=:0 \"http://localhost:6060/debug/pprof/profile?seconds=60\"";
            case "rust" -> "cargo install flamegraph\ncargo flamegraph --bin <name>   # or: perf record -g -p <pid>";
            default -> "# use your runtime's sampling profiler for 60 s under real load";
        };
    }

    // ---- small helpers ----------------------------------------------------------------------------------------

    private static FixSuggestion tip(String id, String title, String why, List<String> steps, String lang, String code, String risk) {
        boolean hasCode = code != null && !code.isBlank();
        return new FixSuggestion(id, title, why, steps, hasCode ? lang : null, hasCode ? code : null, risk,
                false, null, null, Map.of());
    }

    private static FixSuggestion action(String id, String title, String why, List<String> steps, String risk,
                                        String actionType, String target, Map<String, Object> params) {
        return new FixSuggestion(id, title, why, steps, null, null, risk, true, actionType, target, params);
    }

    /** Pins an action to the exact container the finding was raised for. */
    private static Map<String, Object> pin(Map<String, Object> ev) {
        Map<String, Object> p = new LinkedHashMap<>();
        if (!str(ev, "containerId").isBlank()) p.put("container_id", str(ev, "containerId"));
        if (!str(ev, "composeProject").isBlank()) p.put("compose_project", str(ev, "composeProject"));
        return p;
    }

    private static String str(Map<String, Object> ev, String key) {
        Object v = ev.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static double num(Map<String, Object> ev, String key) {
        return ev.get(key) instanceof Number n ? n.doubleValue() : 0;
    }

    private static String Normalizers_shorten(String s) {
        return Normalizers.shorten(s, 160);
    }
}
