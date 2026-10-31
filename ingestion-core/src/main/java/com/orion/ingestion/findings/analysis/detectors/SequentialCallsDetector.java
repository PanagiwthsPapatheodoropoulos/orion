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
public class SequentialCallsDetector implements Detector {
    private final LiveFindingProperties props;

    @Override
    public List<Detection> detect(TraceView t) {
        List<Detection> out = new ArrayList<>();
        for (SpanView p : t.spans()) {
            List<SpanView> calls = t.children(p).stream()
                    .filter(c -> c.isClient() && c.durationMs() >= props.sequentialMinCallMs() && SignatureAccess.of(c) != null).toList();
            if (calls.size() < props.sequentialMinCalls()) continue;
            boolean sequential = true;
            for (int i = 1; i < calls.size(); i++) {
                if (calls.get(i).startNs() < calls.get(i - 1).endNs() - 1_000_000L) { sequential = false; break; }
            }
            if (!sequential) continue;
            long total = calls.stream().mapToLong(SpanView::durationMs).sum();
            long max = calls.stream().mapToLong(SpanView::durationMs).max().orElse(0);
            Set<String> sigs = new TreeSet<>();
            calls.forEach(c -> sigs.add(SignatureAccess.of(c)));
            if (total < props.sequentialMinTotalMs() || sigs.size() < 2) continue;
            long savings = total - max;
            String route = t.route();
            String key = Integer.toHexString(String.join("|", sigs).hashCode());
            out.add(new Detection(FindingType.SEQUENTIAL_CALLS, p.service(), route + " :: " + p.name() + " :: " + key,
                    savings >= 1000 ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                    calls.size() + " sequential calls in '" + p.name() + "' could run in parallel (~" + savings + " ms)",
                    calls.size() + " independent-looking calls run one after another in '" + p.name() + "' (" + total
                            + " ms). Running them concurrently would take about " + max + " ms.",
                    Normalizers.ev("route", route, "parentSpan", p.name(), "totalMs", total, "savingsMs", savings,
                            "calls", calls.stream().map(c -> Normalizers.ev("name", Normalizers.shorten(SignatureAccess.of(c), 90), "ms", c.durationMs())).toList(),
                            "codeLocation", calls.get(0).codeLocation(), "language", p.language()),
                    t.traceId(), savings));
        }
        return out;
    }
}
