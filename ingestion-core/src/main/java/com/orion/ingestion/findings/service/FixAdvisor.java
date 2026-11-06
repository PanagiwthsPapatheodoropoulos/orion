package com.orion.ingestion.findings.service;

import com.orion.ingestion.findings.analysis.Normalizers;
import com.orion.ingestion.findings.dto.FixSuggestion;
import com.orion.ingestion.findings.entity.FindingEntity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;
import com.orion.ingestion.config.RuntimeSettings;
import java.util.stream.Collectors;

@Service
public class FixAdvisor {

    private final RuntimeSettings settings;

    public FixAdvisor(RuntimeSettings settings) {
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
            case CPU_THROTTLING -> cpuThrottling(f, ev, lang);
            case CRASH_LOOP -> crash(f, ev);
            case UNHEALTHY_CONTAINER -> unhealthy(f, ev);
            case LOG_ERROR -> logError(f, ev, lang);
            case TIMEOUT -> timeout(f, ev, lang);
            case UNBOUNDED_QUERY -> unbounded(f, ev, lang);
            case CONNECTION_ERROR -> connection(f, ev, lang);
            case DEPENDENCY_DOWN -> dependencyDown(f, ev);
            case CONFIG_ISSUE -> configIssue(f, ev);
            case DEPENDENCY_VULNERABILITY -> dependencyVulnerability(f, ev);
            case FRONTEND_ERROR -> frontendError(f, ev);
            case SLOW_INTERACTION -> slowInteraction(f, ev);
            case CLIENT_STORM -> clientStorm(f, ev);
            case WEB_VITALS -> webVitals(f, ev);
            case STORAGE_SECRET -> storageSecret(f, ev);
        };
    }

    private List<FixSuggestion> storageSecret(FindingEntity f, Map<String, Object> ev) {
        String key = str(ev, "key");
        String cat = str(ev, "category");
        if ("cookie".equals(str(ev, "storage"))) {
            return List.of(tip("cookie-httponly", "Make the auth cookie HttpOnly",
                    "The cookie '" + key + "' is readable by JavaScript, so an XSS bug or a malicious dependency can steal the session.",
                    List.of("Set it from the server with HttpOnly; Secure; SameSite=Lax (or Strict). Never create it with document.cookie",
                            "Invalidate existing sessions: the old values were readable by scripts",
                            "Keep CSRF protection (double-submit token or SameSite) now that the page cannot read the cookie"),
                    "http", "Set-Cookie: " + (key.isBlank() ? "session" : key) + "=<value>; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=900", "LOW"));
        }
        if ("pii-email".equals(cat) || "credit-card".equals(cat)) {
            return List.of(tip("minimise-browser-data", "Do not persist personal data in the browser",
                    "'" + key + "' holds personal or payment data that stays on disk until it is cleared, and any script on the page can read it.",
                    List.of("Store only an opaque id; fetch the details from the API when needed",
                            "Never store card numbers: use the payment provider's hosted fields / tokens",
                            "Clear the key on logout and when the session expires"), null, null, "LOW"));
        }
        return List.of(tip("no-secrets-in-web-storage", "Keep secrets out of localStorage / sessionStorage",
                "'" + key + "' (" + cat + ") lives in web storage, which every script on the page can read. One XSS bug or one compromised npm package leaks it.",
                List.of("Let the server set the session as an HttpOnly cookie; the page never sees the token",
                        "If an access token must exist in the page, keep it in memory only (short-lived, 5-15 min) and renew it through an HttpOnly refresh cookie",
                        "Remove the key on logout and rotate every token that was stored: it should be treated as exposed",
                        "Add a strict Content-Security-Policy (no inline scripts) to reduce the XSS risk"),
                "javascript", """
                        // before: localStorage.setItem('token', jwt)
                        // after: the server answers login with  Set-Cookie: session=...; HttpOnly; Secure; SameSite=Lax
                        await fetch('/api/auth/login', { method: 'POST', credentials: 'include',
                          headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(credentials) });
                        // later calls: fetch(url, { credentials: 'include' }) sends the cookie, JavaScript never touches it
                        """, "LOW"));
    }

    private List<FixSuggestion> connection(FindingEntity f, Map<String, Object> ev, String lang) {
        String peer = str(ev, "peer");
        String target = peer.isBlank() ? "the dependency" : peer;
        String cause = str(ev, "cause");
        FixSuggestion main = switch (cause) {
            case "DNS" -> tip("dns", "The host name does not resolve", f.getService() + " cannot resolve " + target + ".",
                    List.of("Check the host name in the configuration for typos",
                            "Make sure both containers share a Docker network (or that the Kubernetes Service exists in that namespace)",
                            "Inside Compose use the service name, never localhost"), null, null, "LOW");
            case "REFUSED" -> tip("refused", "Nothing accepts connections at that address",
                    target + " refused the connection: it is down, still starting, or listening on another port or interface.",
                    List.of("Check that the dependency is running and healthy (look for crash / dependency findings on it)",
                            "Check the port, and that it listens on 0.0.0.0 inside its container, not 127.0.0.1",
                            "Make the caller wait: depends_on with condition service_healthy, or retry at startup"), null, null, "LOW");
            case "NOROUTE" -> tip("noroute", "The network path is broken",
                    "There is no route from " + f.getService() + " to " + target + ".",
                    List.of("Check that both are on the same network and that no firewall or NetworkPolicy blocks the port",
                            "In Kubernetes check the NetworkPolicy of both namespaces"), null, null, "LOW");
            case "TLS" -> tip("tls", "The TLS handshake fails",
                    "The certificate of " + target + " is expired, self-signed, for another host name, or not trusted by " + f.getService() + ".",
                    List.of("Check the certificate dates and that its name matches the host you call",
                            "Add the CA to the caller's trust store instead of disabling verification",
                            "Check that the system clock is correct in both containers"), null, null, "MEDIUM");
            case "RESET" -> tip("reset", "The peer closes connections mid-request",
                    target + " dropped an established connection: restart, idle timeout of a proxy, or a crash while handling the request.",
                    List.of("Compare the idle timeout of load balancers / proxies with the keep-alive of your HTTP client",
                            "Look for restarts or OOM kills of the dependency around the same time",
                            "Retry only idempotent calls"), null, null, "LOW");
            case "POOL" -> tip("pool", "A connection pool or server limit is exhausted",
                    "No free connection to " + target + ": connections are leaked, held too long, or the limit is too low for the traffic.",
                    List.of("Find code paths that do not close connections (try-with-resources / finally)",
                            "Look for slow queries holding connections (see the slow-query findings)",
                            "Raise the pool size only after confirming the server's own max_connections allows it"), null, null, "LOW");
            case "RATE_LIMIT" -> tip("ratelimit", "The dependency is rate limiting this service",
                    target + " answers HTTP 429.",
                    List.of("Honour Retry-After and back off", "Cache or batch calls", "Ask for a higher quota if the traffic is legitimate"),
                    null, null, "LOW");
            case "NETWORK" -> tip("net-cors", "The browser could not complete the request",
                    "'Failed to fetch' means DNS, offline, a blocked mixed-content call or (most often in development) a CORS rejection. The browser hides the real reason.",
                    List.of("Open DevTools > Network: a request without a status code was blocked, not answered",
                            "Allow the page's Origin and the traceparent / tracestate headers in the backend CORS configuration",
                            "From an https page only call https APIs"), null, null, "LOW");
            default -> tip("connectivity", "Connectivity problem", f.getService() + " cannot talk to " + target + ".",
                    List.of("Read the exception in Evidence"), null, null, "LOW");
        };
        List<FixSuggestion> out = new ArrayList<>();
        out.add(main);
        if (Set.of("REFUSED", "RESET", "RATE_LIMIT").contains(cause)) {
            out.add(tip("backoff", "Retry with backoff and a circuit breaker",
                    "Transient failures should not fail the whole request, and must not hammer a recovering dependency.",
                    List.of("Bounded retries with exponential backoff and jitter", "Open a circuit after repeated failures"),
                    lang, retryCode(lang), "LOW"));
        }
        return out;
    }

    private List<FixSuggestion> dependencyDown(FindingEntity f, Map<String, Object> ev) {
        String dep = str(ev, "dependency");
        String yaml = "services:\n  " + dep + ":\n    healthcheck:\n      test: [\"CMD-SHELL\", \"<command that exits 0 when " + dep
                + " is ready>\"]\n      interval: 5s\n      retries: 12\n  " + f.getService() + ":\n    depends_on:\n      " + dep
                + ":\n        condition: service_healthy\n";
        return List.of(
                tip("dep-down", "Bring the dependency back first",
                        f.getService() + " is running but its dependency " + dep + " is " + str(ev, "dependencyState") + ".",
                        List.of("Read the logs of " + dep + " (Container Logs tab)", "Fix its crash or health check, then restart it",
                                "Expect errors in " + f.getService() + " until it is back"), null, null, "LOW"),
                tip("dep-order", "Make the start order real",
                        "depends_on alone only orders container start; it does not wait for readiness.",
                        List.of("Add a health check to the dependency", "Make the dependent wait for service_healthy"),
                        "yaml", yaml, "LOW"));
    }

    private List<FixSuggestion> dependencyVulnerability(FindingEntity f, Map<String, Object> ev) {
        String pkg = str(ev, "package"), cur = str(ev, "version"), rec = str(ev, "recommendedVersion"), file = str(ev, "file");
        String cmd = str(ev, "fixCommand");
        if (!rec.isBlank()) {
            return List.of(tip("upgrade-dependency", "Upgrade " + pkg + " " + cur + " -> " + rec,
                    pkg + " " + cur + " has known vulnerabilities (see the advisories in Evidence). " + rec
                            + " is the lowest release that fixes all of them.",
                    List.of("Change the version in " + (file.isBlank() ? "the manifest" : file) + " (the code location points at the line)",
                            "If it is a transitive dependency, upgrade the library that pulls it in, or force the version (npm overrides, Maven dependencyManagement, pip constraints)",
                            "Rebuild, run the tests, redeploy. This finding closes itself a few minutes after the vulnerable version is gone"),
                    "shell", cmd.isBlank() ? null : cmd, "LOW"));
        }
        return List.of(tip("no-fix-dependency", "No fixed release of " + pkg + " is published yet",
                "OSV lists no fixed version for " + pkg + " " + cur + ". Read the advisories in Evidence before deciding.",
                List.of("Check whether the vulnerable code path is reachable in your usage",
                        "Look for a maintained fork or an alternative library",
                        "Add a mitigation (input validation, disabling the affected feature, a WAF rule) and re-check weekly"),
                null, null, "MEDIUM"));
    }

    private List<FixSuggestion> configIssue(FindingEntity f, Map<String, Object> ev) {
        String snippet = str(ev, "fixSnippet");
        String file = str(ev, "file");
        return List.of(tip("config-fix", "Fix the configuration", str(ev, "advice"),
                List.of("Edit " + (file.isBlank() ? "the compose file" : file),
                        "Recreate the stack. This finding closes itself a few minutes after the problem is gone"),
                "yaml", snippet.isBlank() ? null : snippet, "LOW"));
    }

    private List<FixSuggestion> frontendError(FindingEntity f, Map<String, Object> ev) {
        String kind = str(ev, "kind");
        if ("chunk".equals(kind)) {
            return List.of(tip("stale-chunk", "Survive a deploy: reload when a lazy chunk is gone",
                    "A script or dynamic import failed to load. Usually a new release replaced the hashed files that a tab opened before the deploy still asks for.",
                    List.of("Keep the previous release's hashed assets available for a few days",
                            "Serve index.html with Cache-Control: no-cache and hashed assets as immutable",
                            "Reload once when a chunk fails, guarded against reload loops"),
                    "javascript", """
                            window.addEventListener('vite:preloadError', () => {
                              if (!sessionStorage.getItem('chunk-reload')) {
                                sessionStorage.setItem('chunk-reload', '1');
                                location.reload();
                              }
                            });
                            """, "LOW"));
        }
        if ("asset".equals(kind)) {
            return List.of(tip("asset-missing", "A file the page references does not load",
                    "The URL in Evidence returned an error or was blocked. Broken images and styles are invisible to every backend alert.",
                    List.of("Open the asset URL from Evidence directly: 404 means the build and the deployed files disagree",
                            "Check the base path / CDN prefix of the build and any ad blocker or CSP rule"), null, null, "LOW"));
        }
        return List.of(tip("boundary", "Fix the failing line and contain the blast radius",
                "An uncaught exception in a component or event handler leaves the user with a blank or frozen screen.",
                List.of("Fix the failing line (Evidence shows the code location and the user action that triggered it)",
                        "Wrap the UI in an error boundary so one broken component cannot blank the whole page",
                        "Vue: app.config.errorHandler. Angular: a custom ErrorHandler. Svelte: handleError. Each one calls window.orionWeb.captureError(err)"),
                "javascript", """
                        class Boundary extends React.Component {
                          state = { failed: false };
                          static getDerivedStateFromError() { return { failed: true }; }
                          componentDidCatch(error, info) { window.orionWeb?.captureError(error, info); }
                          render() { return this.state.failed ? <p>Something went wrong.</p> : this.props.children; }
                        }
                        """, "LOW"));
    }

    private List<FixSuggestion> slowInteraction(FindingEntity f, Map<String, Object> ev) {
        return switch (str(ev, "bottleneck")) {
            case "backend" -> List.of(
                    tip("backend-wait", "The user is waiting for the backend",
                            "Most of the wait is the server (" + str(ev, "slowestCall") + "). Open the waterfall: the slowest backend span names the query or call to fix.",
                            List.of("Fix the backend findings of the called service first (slow query, N+1, sequential calls)",
                                    "Give instant feedback: spinner or skeleton, optimistic update",
                                    "Cancel the superseded request when the user clicks again"),
                            "javascript", """
                                    let ctrl;
                                    async function run() {
                                      ctrl?.abort();
                                      ctrl = new AbortController();
                                      setLoading(true);
                                      const res = await fetch(url, { signal: ctrl.signal });
                                      setData(await res.json());
                                    }
                                    """, "LOW"));
            case "network" -> List.of(tip("network-wait", "The response is slow to arrive, not slow to compute",
                    "Backend time is small compared with the time the request spent on the wire or queued in the browser.",
                    List.of("Enable gzip or brotli and paginate large responses",
                            "Return only the fields the screen needs",
                            "Cache with ETag / Cache-Control, and avoid more than 6 parallel requests to one host on HTTP/1.1"), null, null, "LOW"));
            case "render" -> List.of(tip("render-cost", "Re-rendering after the response is expensive",
                    "The data arrived quickly but the UI took long to update.",
                    List.of("Memoize expensive derived data and rows", "Virtualize long lists", "Mark non-urgent updates as transitions"),
                    "javascript", """
                            const rows = useMemo(() => expensive(data), [data]);
                            const Row = React.memo(function Row({ item }) { return <li>{item.name}</li>; });
                            const [isPending, startTransition] = useTransition();
                            startTransition(() => setFilter(value));
                            """, "LOW"));
            case "blocked" -> List.of(tip("main-thread", "JavaScript blocks the main thread",
                    "Long tasks froze the page: clicks and typing wait until they finish.",
                    List.of("Move heavy computation into a Web Worker", "Split loops and yield between chunks", "Profile in DevTools > Performance and look for the widest frames"),
                    "javascript", """
                            const worker = new Worker(new URL('./heavy.js', import.meta.url));
                            worker.postMessage(data);
                            worker.onmessage = (e) => setResult(e.data);
                            """, "LOW"));
            default -> List.of(tip("client-time", "Time is spent in the client itself",
                    "No single request or render dominates: the rest is client-side waiting or work between requests.",
                    List.of("Look for requests that start only after the previous one finished (waterfall) and run independent ones together",
                            "Check timers, debounces and animations that delay the visible result"), null, null, "LOW"));
        };
    }

    private List<FixSuggestion> clientStorm(FindingEntity f, Map<String, Object> ev) {
        return List.of(tip("storm-backoff", "Stop the request loop",
                str(ev, "count") + " identical requests in a few seconds: " + str(ev, "signature") + ".",
                List.of("Check effect dependency arrays: an object or function created on every render re-triggers the effect",
                        "Do not retry 401 / 403 / 404, back off exponentially on everything else",
                        "Pause polling while the request is failing or the tab is hidden"),
                "javascript", """
                        new QueryClient({ defaultOptions: { queries: {
                          retry: (count, err) => count < 2 && ![401, 403, 404].includes(err?.status),
                          retryDelay: (n) => Math.min(1000 * 2 ** n, 30000),
                          refetchOnWindowFocus: false,
                        } } });
                        """, "LOW"));
    }

    private List<FixSuggestion> webVitals(FindingEntity f, Map<String, Object> ev) {
        return switch (str(ev, "metric")) {
            case "LCP" -> List.of(tip("lcp", "Make the largest element appear sooner",
                    "LCP element: " + str(ev, "lcpElement") + ". If TTFB is high the server is the problem, otherwise the asset or the render path is.",
                    List.of("Preload the hero image and give it high priority", "Do not lazy-load the LCP element", "Remove render-blocking CSS and scripts above the fold"),
                    "html", "<link rel=\"preload\" as=\"image\" href=\"/hero.webp\" fetchpriority=\"high\">", "LOW"));
            case "INP" -> List.of(tip("inp", "Make clicks respond within 200 ms",
                    "Event handlers or the re-render that follows them keep the main thread busy.",
                    List.of("Do the minimum in the handler and defer the rest", "Break long work into chunks that yield to the browser"),
                    "javascript", """
                            button.addEventListener('click', async () => {
                              showPressedState();
                              await (globalThis.scheduler?.yield?.() ?? new Promise((r) => setTimeout(r)));
                              doTheHeavyPart();
                            });
                            """, "LOW"));
            default -> List.of(tip("cls", "Reserve space so the layout stops jumping",
                    "Content shifted after it was first painted: late images, ads, fonts or injected banners.",
                    List.of("Set width and height (or aspect-ratio) on images and embeds", "Reserve space for async content", "Use font-display: optional or preload the font"),
                    "css", "img, video { aspect-ratio: 16 / 9; width: 100%; height: auto; }", "LOW"));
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
                    "Replace repeated downstream HTTP calls with a batch endpoint, or run independent calls concurrently with caching.",
                    List.of("Implement or call a bulk request endpoint when the upstream API supports one",
                            "If no bulk endpoint exists, run independent requests concurrently (within pool/rate limits) and cache results"),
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
        if (Boolean.TRUE.equals(ev.get("cache"))) {   // an index or "cache the query" makes no sense for a cache server
            list.addAll(cacheOutage(f, lang));
            return list;
        }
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
            List<String> tbl = Normalizers.strings(ev.get("tables"));
            List<String> col = Normalizers.strings(ev.get("whereColumns"));
            String ddl = Normalizers.indexDdl(str(ev, "dbSystem"),
                    tbl.isEmpty() ? Normalizers.tables(bName) : tbl, col.isEmpty() ? Normalizers.whereColumns(bName) : col);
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
        } else if ("cache".equals(kind)) {
            list.addAll(cacheOutage(f, lang));
        } else if ("distributed".equals(kind)) {
            list.add(tip("trim-steps", "Shorten the chain: no single step dominates",
                    "The time is spread over several steps (see the breakdown in Evidence). Fixing one of them will not be enough.",
                    List.of("Run independent steps concurrently", "Cache or batch the two largest steps", "Remove steps the response does not need"),
                    lang, parallelCode(lang), "LOW"));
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

    /** A cache that is down or slow must cost milliseconds, not seconds. Retrying only multiplies the wait. */
    private List<FixSuggestion> cacheOutage(FindingEntity f, String lang) {
        return List.of(tip("cache-timeouts", "Bound the cache timeouts and fall back to the source",
                "Most of the time is a cache command. A dead or unreachable cache makes every request wait for a connect/read timeout; retrying makes it worse.",
                List.of("Check host, port and password of the cache (a 'Connection refused' finding on the same service usually names it)",
                        "Set a short connect and socket timeout (hundreds of milliseconds)",
                        "Wrap cache reads and writes so a failure is a cache miss, never an error or a wait",
                        "Start the service only after the cache is healthy (depends_on: condition: service_healthy)"),
                lang, cacheTimeoutCode(lang), "LOW"));
    }

    private static String cacheTimeoutCode(String lang) {
        return switch (lang) {
            case "python" -> "import redis\n\npool = redis.ConnectionPool.from_url(REDIS_URL, socket_connect_timeout=0.5, socket_timeout=0.5, health_check_interval=30)\ncache = redis.Redis(connection_pool=pool)\n\ndef cache_get(key):\n    try:\n        return cache.get(key)\n    except redis.RedisError:\n        return None   # a cache failure is a cache miss: go to the source\n\ndef cache_set(key, value, ttl=300):\n    try:\n        cache.set(key, value, ex=ttl)\n    except redis.RedisError:\n        pass          # never block or fail the request because the cache is down";
            case "nodejs" -> "import Redis from 'ioredis';\n\nconst redis = new Redis(process.env.REDIS_URL, { connectTimeout: 500, commandTimeout: 500, maxRetriesPerRequest: 1, enableOfflineQueue: false });\n\nasync function cacheGet(key) {\n  try { return await redis.get(key); } catch { return null; }   // a cache failure is a cache miss\n}\nasync function cacheSet(key, value, ttl = 300) {\n  try { await redis.set(key, value, 'EX', ttl); } catch { /* never block the request */ }\n}";
            case "java" -> "# application.yml\nspring:\n  data:\n    redis:\n      connect-timeout: 500ms\n      timeout: 500ms\n\n// a cache failure is a cache miss (return it from CachingConfigurer.errorHandler())\n@Bean\nCacheErrorHandler cacheErrorHandler() {\n    return new SimpleCacheErrorHandler() {\n        @Override public void handleCacheGetError(RuntimeException e, Cache cache, Object key) { /* miss */ }\n        @Override public void handleCachePutError(RuntimeException e, Cache cache, Object key, Object value) { }\n    };\n}";
            case "go" -> "rdb := redis.NewClient(&redis.Options{\n    Addr:         addr,\n    DialTimeout:  500 * time.Millisecond,\n    ReadTimeout:  500 * time.Millisecond,\n    WriteTimeout: 500 * time.Millisecond,\n    MaxRetries:   1,\n})\n// on error: treat it as a cache miss and read from the source";
            default -> null;
        };
    }

    private List<FixSuggestion> silentFailure(FindingEntity f, Map<String, Object> ev, String lang) {
        if (Boolean.TRUE.equals(ev.get("cache"))) return cacheOutage(f, lang);   // a swallowed cache error needs timeouts, not an outbox
        return List.of(tip("outbox-pattern", "Transactional Outbox / Fallback handling",
                "Ensure state consistency when downstream writes fail.",
                List.of("Save intent to transactional outbox", "Asynchronously retry via relay worker"),
                lang, fallbackCode(lang), "MEDIUM"));
    }

    private List<FixSuggestion> errorOrigin(FindingEntity f, Map<String, Object> ev, String lang) {
        String loc = str(ev, "codeLocation");
        String chain = ev.get("callChain") instanceof List<?> l && l.size() > 1
                ? " Request path: " + l.stream().map(o -> String.valueOf((Object) o)).collect(Collectors.joining(" -> ")) + "."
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

    private List<FixSuggestion> cpuThrottling(FindingEntity f, Map<String, Object> ev, String lang) {
        double limit = num(ev, "cpuLimit");
        String next = limit > 0 ? String.format(Locale.ROOT, "%.1f", Math.max(limit + 0.5, limit * 1.5)) : "2.0";
        String yaml = "services:\n  " + f.getService() + ":\n    cpus: " + next + "\n";
        return List.of(
                tip("cpu-limit", "Raise the CPU limit (or drop it on a dev machine)",
                        "The container used its whole CPU quota (" + (limit > 0 ? limit + " core(s)" : "limit") + ") in "
                                + str(ev, "throttledPercent") + "% of the CPU periods, so the kernel pauses it even though the host may be idle.",
                        List.of("Confirm the load is real (a traffic spike) and not a busy loop",
                                "Raise cpus in compose (resources.limits.cpu in Kubernetes), then watch this finding close itself"),
                        "yaml", yaml, "LOW"),
                tip("cpu-profile", "Find what burns the CPU",
                        "A bigger limit only helps when the work is legitimate.",
                        List.of("Profile the service under load and look at the hottest frames"),
                        "shell", profileCmd(lang), "LOW"));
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

    // diagnosis from the actual crash logs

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
                    "Rebuild for the host architecture (linux/amd64 vs arm64)", "Check native dependencies for known crashes"),
            sig("no space left on device|ENOSPC|disk quota exceeded", "disk-full", "The disk is full",
                    "A write failed because the volume or the host disk has no free space.",
                    "Free space (old images, volumes, logs) with docker system df and docker system prune",
                    "Cap log growth with logging.options max-size / max-file"),
            sig("x509|PKIX|SSLHandshakeException|certificate (verify failed|has expired|is not valid)|unable to verify the first certificate|CERTIFICATE_VERIFY_FAILED",
                    "tls", "TLS / certificate problem",
                    "A certificate is expired, untrusted, or for a different host name.",
                    "Check the certificate dates and host name", "Add the CA to the trust store instead of disabling verification"),
            sig("ECONNRESET|connection reset by peer|broken pipe|socket hang up", "conn-reset", "The peer resets connections",
                    "A dependency or proxy closes connections that the caller still considers open.",
                    "Compare proxy idle timeouts with the client's keep-alive", "Look for restarts of the dependency at the same time"),
            sig("could not resolve placeholder|APPLICATION FAILED TO START|BeanCreationException|ConfigurationPropertiesBindException|invalid (configuration|config)|failed to (load|parse) config",
                    "startup-config", "The application refuses to start because of its configuration",
                    "A required property is missing or invalid.",
                    "Read the first 'Caused by' line for the exact property", "Compare the container environment with the variables the app expects"),
            sig("\\b(401|403)\\b.{0,40}(unauthorized|forbidden)|invalid (api[ _-]?key|token)|permission denied for (table|schema|relation)|not authorized to perform",
                    "authz", "A dependency rejects this service's credentials or permissions",
                    "The call reaches the dependency but is not allowed.",
                    "Check the token / key and its scopes", "Check the database grants or IAM policy of this service"),
            sig("node already exists|NodeExistsException|Error while creating ephemeral|does not match current session",
                    "zk-ephemeral", "The broker restarted before ZooKeeper expired its previous session",
                    "ZooKeeper still holds the ephemeral registration of the previous broker process and refuses the new one until that session times out, so the broker crashes and restarts in a loop (and everything that needs Kafka fails with it).",
                    "Do not restart it again for one session timeout (zookeeper.session.timeout.ms, 18 s by default): it recovers by itself",
                    "Give the broker a graceful stop (stop_grace_period: 60s) so it deregisters instead of being killed",
                    "Start Kafka only after ZooKeeper is healthy (depends_on: condition: service_healthy) and avoid restarting Kafka alone while ZooKeeper keeps running"));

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

    // small helpers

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
