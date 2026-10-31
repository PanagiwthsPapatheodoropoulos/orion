package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Component;

import java.util.*;

/** Span-level root cause: the deepest failing span (no failing child) is where the error originates. */
@Component
public class ErrorOriginDetector implements Detector {

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            if (!s.failed() || t.children(s).stream().anyMatch(SpanView::failed)) continue;
            // browser errors have their own detector (FrontendDetector): reporting them here too doubled every JS error
            if (s.browser() && ("js_error".equals(s.uiType()) || "asset_error".equals(s.uiType()))) continue;
            String exType = null, msg = null, stack = null;
            for (SpanView.EventView e : s.events()) {
                if ("exception".equals(e.name())) {
                    exType = Objects.toString(e.attrs().get("exception.type"), null);
                    msg = Normalizers.mask(Objects.toString(e.attrs().get("exception.message"), ""), 200);
                    stack = Objects.toString(e.attrs().get("exception.stacktrace"), null);
                    break;
                }
            }
            Integer http = s.httpStatus();
            String what = exType != null ? exType : (http != null ? "HTTP " + http : "error");
            String where = s.isClient() ? Objects.toString(SignatureAccess.of(s), s.name()) : s.routeName();
            Set<String> propagated = new LinkedHashSet<>();
            int guard = 0;
            for (SpanView a = t.parent(s); a != null && guard++ < 100; a = t.parent(a)) {
                if (a.failed() && !a.service().equals(s.service())) propagated.add(a.service());
            }
            List<String> chain = new ArrayList<>();   // root service first, failing service last
            SpanView hop = s;
            for (int i = 0; hop != null && i < 50; i++, hop = t.parent(hop)) {
                if (chain.isEmpty() || !chain.get(0).equals(hop.service())) chain.add(0, hop.service());
            }
            out.add(new Detection(FindingType.ERROR_ORIGIN, s.service(), Normalizers.shorten(where, 160) + " :: " + what,
                    s.isServer() ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "Error originates in " + s.service() + ": " + what + " at " + Normalizers.shorten(where, 70),
                    what + " in '" + Normalizers.shorten(where, 120) + "' has no failing child span, so the failure starts here"
                            + (propagated.isEmpty() ? "." : " and propagated to " + String.join(", ", propagated) + "."),
                    Normalizers.ev("exceptionType", exType, "message", msg, "httpStatus", http, "peer", s.isClient() ? s.peer() : null,
                            "spanName", s.name(), "kind", s.isClient() ? "client" : "server", "propagatedTo", new ArrayList<>(propagated),
                            "callChain", chain,
                            "codeLocation", Normalizers.appFrame(stack), "codeLocations", Normalizers.appFrames(stack, 5),
                            "route", t.route(), "language", s.language()),
                    t.traceId(), s.durationMs()));
        }
        return out;
    }
}
