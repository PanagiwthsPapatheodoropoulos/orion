package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Failed outbound calls whose error says WHY (DNS, refused, TLS, reset, pool, unreachable, 429). Language-agnostic. */
@Component
public class ConnectionErrorDetector implements Detector {

    private record Cause(String id, String label, FindingSeverity severity, Pattern pattern) {}

    private static Cause cause(String id, String label, FindingSeverity sev, String regex) {
        return new Cause(id, label, sev, Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
    }

    private static final String POOL_REGEX =
            "too many connections|pool exhausted|PoolTimeout|HikariPool.{0,80}(?:timed?[ -]?out|unable|not available)|remaining connection slots|max_connections|cannot acquire connection|QueuePool limit";
    private static final Pattern POOL = Pattern.compile(POOL_REGEX, Pattern.CASE_INSENSITIVE);

    /** Pool exhaustion belongs to this detector only: TimeoutDetector skips it. */
    static boolean poolExhaustion(String text) {
        return text != null && POOL.matcher(text).find();
    }

    private static final List<Cause> CAUSES = List.of(
            cause("DNS", "DNS lookup failed", FindingSeverity.HIGH,
                    "UnknownHostException|ENOTFOUND|EAI_AGAIN|no such host|name or service not known|nodename nor servname|getaddrinfo|could not resolve host|temporary failure in name resolution"),
            cause("REFUSED", "Connection refused", FindingSeverity.HIGH,
                    "ECONNREFUSED|connection refused|actively refused"),
            cause("NOROUTE", "Network unreachable", FindingSeverity.HIGH,
                    "no route to host|network is unreachable|ENETUNREACH|EHOSTUNREACH|host is unreachable"),
            cause("TLS", "TLS / certificate error", FindingSeverity.HIGH,
                    "SSLHandshakeException|PKIX|x509|CERT_HAS_EXPIRED|certificate (verify failed|has expired|is not valid)|unable to verify the first certificate|self[- ]signed|CERTIFICATE_VERIFY_FAILED"),
            cause("RESET", "Connection reset by the peer", FindingSeverity.MEDIUM,
                    "ECONNRESET|connection reset|broken pipe|EPIPE|socket hang up|unexpected end of stream|premature (close|eof)|RemoteDisconnected"),
            cause("POOL", "Connection pool exhausted", FindingSeverity.HIGH,
                    POOL_REGEX),
            cause("NETWORK", "Request blocked or backend unreachable (network / CORS)", FindingSeverity.MEDIUM,
                    "Failed to fetch|NetworkError when attempting to fetch|Load failed|net::ERR_|Network request failed"));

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
            String hay = Objects.toString(s.str("error.type"), "") + "\n" + s.errorText();   // every exception event + the status message

            Cause hit = null;
            for (Cause c : CAUSES) {
                if (c.pattern().matcher(hay).find()) { hit = c; break; }
            }
            Integer http = s.httpStatus();
            String id = hit != null ? hit.id() : (http != null && http == 429 ? "RATE_LIMIT" : null);
            if (id == null) continue;
            String label = hit != null ? hit.label() : "Rate limited by the dependency (HTTP 429)";
            FindingSeverity sev = hit != null ? hit.severity() : FindingSeverity.MEDIUM;
            String target = s.peer() != null ? s.peer() : s.name();

            out.add(new Detection(FindingType.CONNECTION_ERROR, s.service(), id + " :: " + target, sev,
                    label + " calling " + Normalizers.shorten(target, 80),
                    s.service() + " could not reach " + target + ": " + label.toLowerCase(Locale.ROOT)
                            + " (seen on route " + t.route() + ").",
                    Normalizers.ev("cause", id, "peer", target, "exceptionType", exType,
                            "message", Normalizers.mask(msg, 200), "httpStatus", http, "route", t.route(),
                            "codeLocation", s.codeLocation(), "language", s.language()),
                    t.traceId(), s.durationMs()));
        }
        return out;
    }
}
