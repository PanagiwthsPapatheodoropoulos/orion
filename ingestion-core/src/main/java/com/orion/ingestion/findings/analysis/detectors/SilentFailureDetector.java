package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Silent bugs: (a) exceptions recorded on spans that were never marked as failed,
 * (b) failed dependency calls whose error is swallowed so the request still "succeeds".
 */
@Component
public class SilentFailureDetector implements Detector {

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        SpanView root = t.rootServer();
        for (SpanView s : t.spans()) {
            exceptionNotMarkedAsError(t, s).ifPresent(out::add);
            swallowedDependencyError(t, s, root).ifPresent(out::add);
        }
        return out;
    }

    private Optional<Detection> exceptionNotMarkedAsError(TraceView t, SpanView s) {
        if (s.failed()) return Optional.empty();
        Integer http = s.httpStatus();
        if (s.isServer() && http != null && http >= 400) return Optional.empty(); // handled, mapped to a 4xx
        for (SpanView.EventView e : s.events()) {
            if (!"exception".equals(e.name())) continue;
            String type = Objects.toString(e.attrs().get("exception.type"), "UnknownException");
            String stack = Objects.toString(e.attrs().get("exception.stacktrace"), null);
            boolean visibleSuccess = s.isServer() && (http == null || http < 400);
            return Optional.of(new Detection(FindingType.SILENT_EXCEPTION, s.service(), type + " @ " + s.name(),
                    visibleSuccess ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "Swallowed " + type + " in " + s.name(),
                    type + " is raised inside '" + s.name() + "' but the span is not marked as failed"
                            + (visibleSuccess ? " and the caller received a success response" : "")
                            + ". The error is invisible to error-rate alerts.",
                    Normalizers.ev("exceptionType", type, "message", Normalizers.mask(Objects.toString(e.attrs().get("exception.message"), ""), 200),
                            "stack", Normalizers.stackHead(stack, 8), "codeLocation", Normalizers.appFrame(stack),
                            "codeLocations", Normalizers.appFrames(stack, 5),
                            "spanName", s.name(), "httpStatus", http, "route", t.route(), "language", s.language()),
                    t.traceId(), 0));
        }
        return Optional.empty();
    }

    private static final Set<String> CACHE_READS = Set.of("GET", "MGET", "HGET", "HGETALL", "HMGET", "EXISTS", "TTL", "LRANGE", "SMEMBERS", "ZRANGE");

    private static boolean isRead(SpanView s) {
        String stmt = s.dbStatement();
        if (stmt != null) {
            String first = stmt.stripLeading().split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
            return s.cacheCall() ? CACHE_READS.contains(first) : (first.equals("SELECT") || first.equals("WITH"));
        }
        return "GET".equalsIgnoreCase(s.httpMethod());
    }

    private Optional<Detection> swallowedDependencyError(TraceView t, SpanView c, SpanView root) {
        if (!c.isClient() || !c.failed() || c.browser()) return Optional.empty();   // a browser showing a toast / retry button is handling the error
        SpanView p = t.parent(c);
        if (p == null || p.failed() || (root != null && root.failed())) return Optional.empty();
        String sig = SignatureAccess.of(c);
        boolean retriedOk = t.children(p).stream().anyMatch(x -> x != c && x.startNs() > c.startNs() && !x.failed()
                && (Objects.equals(SignatureAccess.of(x), sig)
                    || (isRead(c) && isRead(x))));   // cache miss -> DB, primary -> secondary: a fallback, not a swallowed error. Failed WRITES stay strict.
        if (retriedOk) return Optional.empty();
        boolean cache = c.cacheCall();
        boolean db = c.dbStatement() != null && !cache;
        String what = sig != null ? sig : c.name();
        String exType = c.events().stream().filter(e -> "exception".equals(e.name()))
                .map(e -> Objects.toString(e.attrs().get("exception.type"), null)).filter(Objects::nonNull).findFirst().orElse(null);
        return Optional.of(new Detection(FindingType.SILENT_FAILURE, c.service(),
                Normalizers.shorten(what, 160) + " swallowed in " + p.name(),
                db ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                "Failed " + (cache ? "cache read/write" : db ? "database write/read" : "dependency call") + " is swallowed in " + p.name(),
                "A call to " + (c.peer() != null ? c.peer() : c.name()) + " failed but '" + p.name()
                        + "' caught it and the request still succeeded"
                        + (db ? " - data may not have been saved."
                        : cache ? " - the cache is silently bypassed, so every request pays the full cost of the slow path." : "."),
                Normalizers.ev("failedCall", Normalizers.shorten(what, 200), "peer", c.peer(), "db", db, "cache", cache,
                        "tables", db ? Normalizers.tables(c.dbStatement()) : List.of(), "exceptionType", exType,
                        "httpStatus", c.httpStatus(), "caughtIn", p.name(), "rootRoute", t.route(),
                        "rootHttpStatus", root == null ? null : root.httpStatus(), "language", c.language()),
                t.traceId(), c.durationMs()));
    }
}
