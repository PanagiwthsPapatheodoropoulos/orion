package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.LiveFindingProperties;
import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

/** Everything that only exists in a browser: JS errors, slow user actions, request storms and Core Web Vitals. */
@Component
@RequiredArgsConstructor
public class FrontendDetector implements Detector {

    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            if (!s.browser()) continue;
            switch (Objects.toString(s.uiType(), "")) {
                case "js_error", "asset_error" -> out.add(error(t, s));
                case "request_storm" -> out.add(storm(t, s));
                case "vitals" -> vitals(t, s, out);
                case "interaction" -> interaction(t, s).ifPresent(out::add);
                case "storage_audit" -> out.add(storage(t, s));
                default -> { }
            }
        }
        return out;
    }

    // JS errors, failed assets, stale chunks

    private Detection error(TraceView t, SpanView s) {
        String exType = null, msg = null, stack = null;
        for (SpanView.EventView e : s.events()) {
            if ("exception".equals(e.name())) {
                exType = Objects.toString(e.attrs().get("exception.type"), null);
                msg = Objects.toString(e.attrs().get("exception.message"), null);
                stack = Objects.toString(e.attrs().get("exception.stacktrace"), null);
                break;
            }
        }
        boolean asset = "asset_error".equals(s.uiType());
        String kind = Objects.toString(s.str("orion.error.kind"), asset ? "asset" : "js");
        String page = Objects.toString(s.str("orion.page.route"), "/");
        String action = s.str("orion.ui.action");
        String what = exType != null ? exType : (asset ? "ResourceError" : "Error");
        String shown = Normalizers.mask(msg == null ? "" : msg, 200);
        String key = asset ? Normalizers.url(Objects.toString(s.str("url.full"), shown)) : shown.replaceAll("\\d+", "#");
        FindingSeverity sev = asset && !"chunk".equals(kind) ? FindingSeverity.MEDIUM : FindingSeverity.HIGH;
        return new Detection(FindingType.FRONTEND_ERROR, s.service(),
                what + " :: " + Normalizers.shorten(key, 120) + " @ " + page, sev,
                (asset ? "Browser asset failed in " : "Browser error in ") + s.service() + ": " + what
                        + (shown.isBlank() ? "" : " - " + Normalizers.shorten(shown, 70)),
                what + (shown.isBlank() ? "" : ": " + Normalizers.shorten(shown, 160)) + " on page " + page
                        + (action != null ? " after " + action : "")
                        + ". The user sees a broken or frozen screen and no backend alert fires.",
                Normalizers.ev("kind", kind, "exceptionType", exType, "message", shown, "stack", Normalizers.stackHead(stack, 8),
                        "codeLocation", Normalizers.appFrame(stack), "page", page, "userAction", action,
                        "browser", s.str("orion.browser"), "release", s.str("orion.release"),
                        "assetUrl", asset ? s.str("url.full") : null),
                t.traceId(), 0);
    }

    // client-side request storm (reported by the SDK, which sees every request)

    // secrets and personal data left in browser storage

    private Detection storage(TraceView t, SpanView s) {
        String kind = Objects.toString(s.str("orion.storage.kind"), "localStorage");
        String cat = Objects.toString(s.str("orion.storage.category"), "token");
        String key = Normalizers.mask(Objects.toString(s.str("orion.storage.key"), "?"), 100);
        String page = Objects.toString(s.str("orion.page.route"), "/");
        Object life = s.attrs().get("orion.storage.jwt_lifetime_s");
        FindingSeverity sev = switch (cat) {
            case "private-key", "aws-key", "password", "credit-card" -> FindingSeverity.CRITICAL;
            case "jwt", "bearer", "api-key", "token", "auth-cookie" -> FindingSeverity.HIGH;
            default -> FindingSeverity.LOW;
        };
        String what = switch (cat) {
            case "private-key" -> "a private key";
            case "aws-key" -> "an AWS access key";
            case "password" -> "a password";
            case "credit-card" -> "a card number";
            case "jwt" -> "a JWT";
            case "bearer" -> "a bearer credential";
            case "api-key" -> "an API key";
            case "auth-cookie" -> "an auth/session cookie that JavaScript can read (no HttpOnly)";
            case "pii-email" -> "an e-mail address (personal data)";
            default -> "a token-like secret";
        };
        String where = "cookie".equals(kind) ? "a cookie" : kind;
        String lifeNote = life instanceof Number n && n.longValue() > 3600
                ? " The JWT stays valid for about " + Math.round(n.longValue() / 3600.0) + " h, so a stolen copy is usable that long." : "";
        return new Detection(FindingType.STORAGE_SECRET, s.service(), kind + ":" + key + " :: " + cat, sev,
                "Sensitive data in " + where + ": " + what + " under '" + key + "'",
                s.service() + " keeps " + what + " in " + where + " under the key '" + key + "' (seen on " + page + ")."
                        + " Any script on the page (an XSS bug, a compromised dependency, a browser extension) can read it." + lifeNote,
                Normalizers.ev("storage", kind, "key", key, "category", cat, "valueLength", s.attrs().get("orion.storage.length"),
                        "jwtLifetimeSeconds", life, "page", page, "codeLocation", s.codeLocation(),
                        "browser", s.str("orion.browser"), "release", s.str("orion.release")),
                t.traceId(), 0);
    }

    private Detection storm(TraceView t, SpanView s) {
        String sig = Objects.toString(s.str("orion.storm.signature"), s.name());
        long count = Math.max(0, (long) num(s, "orion.storm.count"));
        double seconds = Math.max(1, num(s, "orion.storm.window_ms")) / 1000.0;
        String status = Objects.toString(s.str("orion.storm.status"), "");
        boolean failing = status.startsWith("4") || status.startsWith("5") || "0".equals(status);
        return new Detection(FindingType.CLIENT_STORM, s.service(), sig + " :: " + Objects.toString(s.str("orion.page.route"), "/"),
                count >= 60 || (failing && count >= 30) ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                "Request storm: " + count + "x " + Normalizers.shorten(sig, 60) + " in " + Math.round(seconds) + " s",
                "The browser sent " + count + " identical requests in " + Math.round(seconds) + " s" + (failing ? " (mostly HTTP " + status + ")" : "")
                        + ". Typical causes: a polling hook that retries without backoff after an error, an effect whose dependency changes on every render, or a token refresh loop.",
                Normalizers.ev("signature", sig, "count", count, "windowSeconds", Math.round(seconds), "status", status,
                        "page", s.str("orion.page.route"), "browser", s.str("orion.browser"), "release", s.str("orion.release")),
                t.traceId(), 0);
    }

    // Core Web Vitals

    private void vitals(TraceView t, SpanView s, List<Detection> out) {
        String page = Objects.toString(s.str("orion.page.route"), "/");
        double ttfb = num(s, "web.vitals.ttfb"), tbt = num(s, "web.vitals.tbt");
        poor(t, s, out, page, "LCP", num(s, "web.vitals.lcp"), 4000, 8000, ttfb, tbt);
        poor(t, s, out, page, "INP", num(s, "web.vitals.inp"), 500, 1000, ttfb, tbt);
        poor(t, s, out, page, "CLS", num(s, "web.vitals.cls"), 0.25, 0.5, ttfb, tbt);
    }

    private void poor(TraceView t, SpanView s, List<Detection> out, String page, String metric, double v,
                      double limit, double bad, double ttfb, double tbt) {
        if (v < 0 || v <= limit) return;
        boolean cls = "CLS".equals(metric);
        String shown = cls ? String.format(Locale.ROOT, "%.2f", v) : Math.round(v) + " ms";
        out.add(new Detection(FindingType.WEB_VITALS, s.service(), metric + " :: " + page,
                v > bad ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                "Poor " + metric + " on " + page + ": " + shown,
                metric + " is " + shown + " on " + page + " (Google's 'poor' limit: " + (cls ? String.valueOf(limit) : Math.round(limit) + " ms") + ")."
                        + ("LCP".equals(metric) && ttfb > 0 && ttfb > v * 0.5 ? " More than half of it is the server response (TTFB), so look at the backend first." : ""),
                Normalizers.ev("metric", metric, "value", Math.round(v * 100) / 100.0, "limit", limit, "page", page,
                        "lcpElement", s.str("web.vitals.lcp.element"), "ttfbMs", ttfb < 0 ? null : Math.round(ttfb),
                        "blockingMs", tbt < 0 ? null : Math.round(tbt), "browser", s.str("orion.browser"), "release", s.str("orion.release")),
                t.traceId(), cls ? 0 : v));
    }

    // slow user action: where did the user's wait go?

    private Optional<Detection> interaction(TraceView t, SpanView root) {
        long dur = root.durationMs();
        long thr = props.slowInteractionMs();
        if (dur < thr) return Optional.empty();

        List<SpanView> fetches = new ArrayList<>(), servers = new ArrayList<>(), renders = new ArrayList<>(), tasks = new ArrayList<>();
        SpanView slowest = null;
        for (SpanView c : descendants(t, root)) {
            if (c.isClient() && c.browser()) {
                fetches.add(c);
                if (slowest == null || c.durationMs() > slowest.durationMs()) slowest = c;
            } else if ("render".equals(c.uiType())) renders.add(c);
            else if ("longtask".equals(c.uiType())) tasks.add(c);
        }
        for (SpanView f : fetches) for (SpanView k : t.children(f)) if (k.isServer()) servers.add(k);

        long wait = cover(fetches), backend = cover(servers), render = cover(renders), blocked = cover(tasks);
        long network = Math.max(0, wait - backend);
        long idle = Math.max(0, dur - wait - render - blocked);
        String[] names = {"backend", "network", "render", "blocked", "idle"};
        long[] ms = {backend, network, render, blocked, idle};
        int top = 0;
        for (int i = 1; i < ms.length; i++) if (ms[i] > ms[top]) top = i;
        String bottleneck = names[top];
        String call = slowest == null ? "" : Normalizers.shorten(Objects.toString(SignatureAccess.of(slowest), slowest.name()), 60);
        String label = switch (bottleneck) {
            case "backend" -> "waiting for the backend" + (call.isBlank() ? "" : " (" + call + ")");
            case "network" -> "network transfer and queuing";
            case "render" -> "re-rendering the UI";
            case "blocked" -> "JavaScript blocking the main thread";
            default -> "client-side work and waiting";
        };
        String action = Objects.toString(root.str("orion.ui.action"), root.name());
        String page = Objects.toString(root.str("orion.page.route"), "/");
        long pct = Math.round(ms[top] * 100.0 / dur);
        FindingSeverity sev = dur >= 5 * thr ? FindingSeverity.HIGH : dur >= 2 * thr ? FindingSeverity.MEDIUM : FindingSeverity.LOW;
        return Optional.of(new Detection(FindingType.SLOW_INTERACTION, root.service(), action + " :: " + page, sev,
                "Slow user action " + Normalizers.shorten(action, 60) + ": " + dur + " ms, " + pct + "% " + label,
                "The user waited " + dur + " ms after " + action + " on " + page + ". Backend " + backend + " ms, network " + network
                        + " ms, UI render " + render + " ms, main thread blocked " + blocked + " ms.",
                Normalizers.ev("action", action, "target", root.str("orion.ui.target"), "page", page, "durationMs", dur,
                        "backendMs", backend, "networkMs", network, "renderMs", render, "blockedMs", blocked, "idleMs", idle,
                        "bottleneck", bottleneck, "slowestCall", call, "requests", fetches.size(),
                        "browser", root.str("orion.browser"), "release", root.str("orion.release")),
                t.traceId(), dur));
    }

    private static List<SpanView> descendants(TraceView t, SpanView root) {
        List<SpanView> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Deque<SpanView> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            for (SpanView c : t.children(stack.pop())) {
                if (seen.add(c.spanId())) { out.add(c); stack.push(c); }
            }
        }
        return out;
    }

    /** Wall-clock time covered by the spans (parallel spans are not counted twice). */
    private static long cover(List<SpanView> spans) {
        List<SpanView> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparingLong(SpanView::startNs));
        long total = 0, curEnd = Long.MIN_VALUE;
        for (SpanView s : sorted) {
            long st = Math.max(s.startNs(), curEnd);
            if (s.endNs() > st) { total += s.endNs() - st; curEnd = s.endNs(); }
        }
        return total / 1_000_000L;
    }

    private static double num(SpanView s, String key) {
        return s.attrs().get(key) instanceof Number n ? n.doubleValue() : -1;
    }
}
