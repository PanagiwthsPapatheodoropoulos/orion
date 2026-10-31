package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Failed outbound calls that died on a timeout: the dependency is slow and nothing bounds the wait. */
@Component
public class TimeoutDetector implements Detector {

    private static final Pattern TIMEOUT = Pattern.compile("(?i)time(d)?[ -]?out|deadline.?exceeded|ETIMEDOUT|ESOCKETTIMEDOUT");

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView s : t.spans()) {
            if (!s.isClient() || !s.failed()) continue;
            String exType = null;
            String msg = null;
            for (SpanView.EventView e : s.events()) {
                if ("exception".equals(e.name())) {
                    exType = Objects.toString(e.attrs().get("exception.type"), null);
                    msg = Objects.toString(e.attrs().get("exception.message"), null);
                    break;
                }
            }
            Integer http = s.httpStatus();
            String text = s.errorText();
            if (ConnectionErrorDetector.poolExhaustion(text)) continue;   // "HikariPool ... timeout" is a pool problem, reported once there
            boolean timeout = TIMEOUT.matcher(text).find() || (http != null && (http == 408 || http == 504));
            if (!timeout) continue;

            String target = s.peer() != null ? s.peer() : s.name();
            String sig = Objects.toString(SignatureAccess.of(s), s.name());
            long ms = s.durationMs();
            out.add(new Detection(FindingType.TIMEOUT, s.service(), target + " :: " + t.route(),
                    ms >= 5000 ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    "Timeout calling " + target + " (" + ms + " ms)",
                    "A call to " + target + " failed with a timeout after " + ms + " ms on route " + t.route()
                            + ". Without an explicit timeout a slow dependency holds request threads and the stall cascades.",
                    Normalizers.ev("peer", target, "signature", Normalizers.shorten(sig, 160), "exceptionType", exType,
                            "message", Normalizers.mask(msg, 200), "durationMs", ms, "httpStatus", http,
                            "route", t.route(), "codeLocation", s.codeLocation(), "language", s.language()),
                    t.traceId(), ms));
        }
        return out;
    }
}
