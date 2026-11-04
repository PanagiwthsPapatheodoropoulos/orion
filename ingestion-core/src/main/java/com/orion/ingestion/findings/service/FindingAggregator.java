package com.orion.ingestion.findings.service;

import com.orion.ingestion.findings.analysis.Detection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.atomic.AtomicLong;

/** Collapses millions of detections into one row per fingerprint and writes them in periodic batches. */
@Slf4j
@Service
public class FindingAggregator {

    private final ConcurrentHashMap<String, Acc> pending = new ConcurrentHashMap<>();
    private final FindingService service;

    public FindingAggregator(FindingService service) {
        this.service = service;
    }

    private static final int MAX_PENDING = 20_000;
    private final AtomicLong shed = new AtomicLong();

    public void record(List<Detection> detections) {
        for (Detection d : detections) {
            String fp = d.fingerprint();
            if (pending.size() >= MAX_PENDING && !pending.containsKey(fp)) {   // a failing database must not turn this map into a leak
                if (shed.getAndIncrement() % 1000 == 0) log.warn("Finding buffer full ({} fingerprints): new detections are being shed", MAX_PENDING);
                continue;
            }
            pending.compute(fp, (k, acc) -> {
                Acc a = acc == null ? new Acc() : acc;
                a.add(d);
                return a;
            });
        }
    }

    @PreDestroy
    public void flushOnShutdown() {
        flush();
    }

    @Scheduled(fixedDelayString = "${orion.findings.flush-interval-ms:10000}")
    public void flush() {
        if (pending.isEmpty()) return;
        List<Acc> batch = new ArrayList<>();
        for (String key : new ArrayList<>(pending.keySet())) {
            Acc a = pending.remove(key);
            if (a != null) batch.add(a);
        }
        int stored = 0;
        for (Acc a : batch) {
            try {
                service.upsert(a);
                stored++;
            } catch (Exception e) {
                log.warn("Finding upsert failed ({}), will retry next flush: {}", a.worst().type(), e.getMessage());
                pending.merge(a.worst().fingerprint(), a, (cur, failed) -> { cur.absorb(failed); return cur; });
            }
        }
        if (stored > 0) service.announce("upsert");   // counts and last-seen changed even when nothing is "new"
    }

    public static final class Acc {
        private Detection worst;
        private long count;
        private double total;
        private double max;
        private final LinkedHashSet<String> traces = new LinkedHashSet<>();

        synchronized void add(Detection d) {
            count++;
            total += d.impactMs();
            if (worst == null || d.impactMs() >= max) { max = d.impactMs(); worst = d; }
            if (traces.size() < 5 && d.traceId() != null) traces.add(d.traceId());
        }

        synchronized void absorb(Acc o) {
            count += o.count();
            total += o.total();
            if (worst == null || o.max() >= max) { max = o.max(); worst = o.worst(); }
            for (String t : o.traces()) if (traces.size() < 5) traces.add(t);
        }

        public synchronized Detection worst() { return worst; }
        public synchronized long count() { return count; }
        public synchronized double total() { return total; }
        public synchronized double max() { return max; }
        public synchronized Set<String> traces() { return new LinkedHashSet<>(traces); }
    }
}
