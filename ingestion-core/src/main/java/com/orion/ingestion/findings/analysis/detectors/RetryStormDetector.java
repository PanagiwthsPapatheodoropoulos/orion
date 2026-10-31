package com.orion.ingestion.findings.analysis.detectors;

import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.analysis.*;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;
import com.orion.ingestion.findings.LiveFindingProperties;

@Component
@RequiredArgsConstructor
public class RetryStormDetector implements Detector {
    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        Map<String, List<SpanView>> groups = new HashMap<>();
        for (SpanView s : t.spans()) {
            if (!s.isClient() || s.parentId() == null) continue;
            String sig = Optional.ofNullable(SignatureAccess.of(s)).orElse(s.name());
            groups.computeIfAbsent(s.parentId() + "\u0000" + sig, k -> new ArrayList<>()).add(s);
        }
        List<Detection> out = new ArrayList<>();
        for (List<SpanView> g : groups.values()) {
            if (g.size() < props.retryMinAttempts()) continue;
            long failed = g.stream().filter(SpanView::failed).count();
            if (failed < 2 || failed < g.size() - 1) continue;
            for (int i = 1; i < g.size(); i++) {   // concurrent calls are a fan-out, not retries
                if (g.get(i).startNs() < g.get(i - 1).endNs() - 1_000_000L) { g = List.of(); break; }
            }
            if (g.size() < props.retryMinAttempts()) continue;
            List<Long> gaps = new ArrayList<>();
            for (int i = 1; i < g.size(); i++) gaps.add(Math.max(0, (g.get(i).startNs() - g.get(i - 1).endNs()) / 1_000_000L));
            boolean growing = gaps.stream().allMatch(x -> x >= 100);
            for (int i = 1; i < gaps.size() && growing; i++) if (gaps.get(i) <= gaps.get(i - 1)) growing = false;
            boolean fixed = !growing && gaps.stream().allMatch(x -> x >= 500);   // [1000, 1000]: constant, but a real pause
            String mode = growing ? "exponential" : fixed ? "fixed" : "none";
            boolean backoff = !"none".equals(mode);
            SpanView first = g.get(0);
            String target = first.peer() != null ? first.peer() : first.name();
            long total = g.stream().mapToLong(SpanView::durationMs).sum();
            out.add(new Detection(FindingType.RETRY_STORM, first.service(), target + " :: " + t.route(),
                    backoff ? FindingSeverity.MEDIUM : FindingSeverity.HIGH,
                    g.size() + " rapid retries to " + target + (backoff ? "" : " without backoff"),
                    g.size() + " attempts to " + target + " in one request (" + failed + " failed, " + total + " ms). "
                            + (backoff ? "Backoff is present (" + mode + " delay)." : "Gaps between attempts are " + gaps + " ms: this hammers a struggling dependency."),
                    Normalizers.ev("peer", target, "signature", Normalizers.shorten(SignatureAccess.of(first), 140), "attempts", g.size(),
                            "failed", failed, "gapsMs", gaps, "backoff", backoff, "route", t.route(), "codeLocation", first.codeLocation(), "language", first.language()),
                    t.traceId(), total));
        }
        return out;
    }
}
