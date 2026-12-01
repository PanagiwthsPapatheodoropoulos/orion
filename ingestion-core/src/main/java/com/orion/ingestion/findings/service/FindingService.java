package com.orion.ingestion.findings.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.findings.FindingProperties;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.dto.FindingDto;
import com.orion.ingestion.findings.dto.FixSuggestion;
import com.orion.ingestion.findings.entity.FindingEntity;
import com.orion.ingestion.findings.enums.*;
import com.orion.ingestion.findings.repository.FindingRepository;
import com.orion.ingestion.remediation.dto.ProposeRequest;
import com.orion.ingestion.remediation.enums.RemediationActionType;
import com.orion.ingestion.remediation.repository.RemediationActionRepository;
import com.orion.ingestion.remediation.service.RemediationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.orion.ingestion.findings.LiveFindingProperties;
import com.orion.ingestion.remediation.service.RemediationAllowlist;

@Slf4j
@Service
@RequiredArgsConstructor
public class FindingService {

    private final FindingRepository repo;
    private final RemediationActionRepository actionRepo;
    private final ObjectMapper mapper;
    private final FixAdvisor advisor;
    private final RemediationService remediation;
    private final StringRedisTemplate redis;
    private final LiveFindingProperties props;
    private final TransactionTemplate tx;
    private final FindingNotifier notifier;

    private final RemediationAllowlist allowlist;

    // write path

    public void upsert(FindingAggregator.Acc acc) {
        Detection notify;
        try {
            notify = tx.execute(s -> doUpsert(acc));
        } catch (DataIntegrityViolationException race) { // another replica inserted the same fingerprint
            notify = tx.execute(s -> doUpsert(acc));
        }
        if (notify != null) publish(notify);
    }

    /** Returns the detection to announce (with its effective severity), or null when nothing is news. */
    private Detection doUpsert(FindingAggregator.Acc acc) {
        Detection d = acc.worst();
        Instant now = Instant.now();
        FindingEntity e = repo.findByFingerprintForUpdate(d.fingerprint()).orElse(null);
        boolean notify = false;
        if (e == null) {
            e = new FindingEntity();
            e.setFingerprint(d.fingerprint());
            e.setSource(d.type().isInfra() ? "INFRA" : "TRACE");
            e.setType(d.type());
            e.setService(cut(d.service(), 200));
            e.setResource(d.resource());
            e.setSeverity(d.severity());
            e.setStatus(FindingStatus.OPEN);
            e.setFirstSeen(now);
            notify = true;
        } else if (e.getStatus() == FindingStatus.RESOLVED || e.getStatus() == FindingStatus.AUTO_RESOLVED) {
            e.setStatus(FindingStatus.OPEN); // regression: it came back
            e.setSeverity(d.severity());     // a new episode starts from its own severity, not the old peak
            e.setOccurrences(0);
            e.setTotalImpactMs(0);
            e.setMaxImpactMs(0);
            notify = true;
        }
        boolean escalates = d.type() != FindingType.CONFIG_ISSUE && d.type() != FindingType.DEPENDENCY_VULNERABILITY
                && d.type() != FindingType.STORAGE_SECRET;   // a static config problem does not worsen because it was re-checked
        long occurrences = escalates ? e.getOccurrences() + acc.count() : 1;   // "88x" used to be 88 audit passes, not 88 occurrences
        FindingSeverity sev = d.severity();
        if (escalates && occurrences >= props.escalateCriticalAt()) sev = FindingSeverity.max(sev, FindingSeverity.CRITICAL);
        else if (escalates && occurrences >= props.escalateHighAt()) sev = FindingSeverity.max(sev, FindingSeverity.HIGH);
        FindingSeverity before = e.getSeverity();
        FindingSeverity after = FindingSeverity.max(before, sev);
        if (after.ordinal() > before.ordinal()) notify = true;   // an escalation is news too (the notifier filters by minimum severity)
        e.setSeverity(after);
        e.setOccurrences(occurrences);
        // a new row still holds the "{}" placeholder; a static finding (impact 0) always refreshes; otherwise only a worse occurrence replaces the evidence
        boolean worstSoFar = "{}".equals(e.getEvidence()) || acc.max() >= e.getMaxImpactMs();
        e.setTotalImpactMs(e.getTotalImpactMs() + acc.total());
        e.setMaxImpactMs(Math.max(e.getMaxImpactMs(), acc.max()));
        if (worstSoFar) {
            e.setTitle(cut(d.title(), 300));
            e.setSummary(d.summary());
            e.setEvidence(json(d.evidence()));
        }
        e.setSampleTraceIds(mergeTraces(e.getSampleTraceIds(), acc.traces()));
        e.setLastSeen(now);
        repo.save(e);
        return notify ? new Detection(d.type(), d.service(), d.resource(), after, d.title(), d.summary(),
                d.evidence(), d.traceId(), d.impactMs()) : null;
    }

    @Scheduled(fixedDelayString = "${orion.findings.auto-resolve-interval-ms:60000}")
    public void autoResolve() {
        List<FindingStatus> open = List.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED);
        Instant now = Instant.now();
        Integer closed = tx.execute(s -> {
            int n = repo.autoResolve(FindingStatus.AUTO_RESOLVED, open, "TRACE", now.minus(Duration.ofMinutes(props.autoResolveMinutes())))
                    + repo.autoResolve(FindingStatus.AUTO_RESOLVED, open, "INFRA", now.minus(Duration.ofMinutes(props.infraAutoResolveMinutes())));
            repo.purge(List.of(FindingStatus.RESOLVED, FindingStatus.AUTO_RESOLVED, FindingStatus.IGNORED),
                    now.minus(Duration.ofDays(props.retentionDays())));
            return n;
        });
        if (closed != null && closed > 0) announce("auto-resolve");   // open tabs move the finding to Resolved without a refresh
    }

    private static final List<FindingType> RUNTIME_TYPES = List.of(FindingType.CRASH_LOOP, FindingType.UNHEALTHY_CONTAINER,
            FindingType.OOM_KILLED, FindingType.LOG_ERROR, FindingType.MEMORY_PRESSURE, FindingType.CPU_THROTTLING, FindingType.DEPENDENCY_DOWN);

    /** Fresh start: closes container-level findings of an earlier session. A problem that still exists is raised again (and reopened) by the next scan. */
    public int resolveRuntime(Collection<Long> ids, String user) {
        List<FindingStatus> open = List.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED);
        Integer n = tx.execute(s -> repo.resolveRuntimeByIds(FindingStatus.AUTO_RESOLVED, user, open, RUNTIME_TYPES, ids));
        if (n != null && n > 0) announce("reset");
        return n == null ? 0 : n;
    }

    // read path

    public List<FindingDto> list(Collection<FindingStatus> statuses, String serviceName, int limit) {
        return list(statuses, serviceName, limit, false);
    }

    /** withDetail = evidence + fix suggestions (the report). The list view stays light. */
    public List<FindingDto> list(Collection<FindingStatus> statuses, String serviceName, int limit, boolean withDetail) {
        Collection<FindingStatus> st = statuses.isEmpty() ? List.of(FindingStatus.OPEN) : statuses;
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        boolean live = st.stream().anyMatch(s -> s == FindingStatus.OPEN || s == FindingStatus.ACKNOWLEDGED);
        boolean all = serviceName == null || serviceName.isBlank();
        List<FindingEntity> rows = live
                ? (all ? repo.listByStatus(st, page) : repo.listByStatusAndService(st, serviceName.trim(), page))   // urgent first
                : (all ? repo.findByStatusInOrderByLastSeenDesc(st, page)                                           // history: newest first
                       : repo.findByStatusInAndServiceOrderByLastSeenDesc(st, serviceName.trim(), page));
        // one query for all fix states instead of one per row
        Map<String, String> fixStates = actionRepo.findAllById(
                        rows.stream().map(FindingEntity::getFixActionId).filter(Objects::nonNull).toList())
                .stream().collect(Collectors.toMap(a -> a.getId(), a -> a.getState().name()));
        return rows.stream().map(f -> toDto(f, withDetail, fixStates.get(f.getFixActionId()))).toList();
    }

    /** Compact rows for IDE integrations: one per open finding that carries a code location. */
    public List<Map<String, Object>> locations(int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (FindingEntity f : repo.listByStatus(List.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED), page)) {
            Object loc = readEvidence(f.getEvidence()).get("codeLocation");
            if (loc == null || String.valueOf(loc).isBlank()) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", f.getId());
            row.put("severity", f.getSeverity().name());
            row.put("type", f.getType().name());
            row.put("service", f.getService());
            row.put("title", f.getTitle());
            row.put("occurrences", f.getOccurrences());
            row.put("maxImpactMs", Math.round(f.getMaxImpactMs()));
            row.put("codeLocation", String.valueOf(loc));
            out.add(row);
        }
        return out;
    }

    public List<FindingDto> listScoped(Collection<FindingStatus> statuses, List<String> scope, boolean prefix, int limit, boolean withDetail) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        String none = "\u0001";   // never matches
        String[] like = {none, none, none, none};
        if (prefix && !scope.isEmpty()) {
            String p = scope.get(0).replace("!", "!!").replace("%", "!%").replace("_", "!_");
            like = new String[]{p + "-%", p + "!_%", p + ".%", p + ":%"};
        }
        List<FindingEntity> rows = repo.listScoped(statuses, scope, like[0], like[1], like[2], like[3], page);
        Map<String, String> fixStates = actionRepo.findAllById(
                        rows.stream().map(FindingEntity::getFixActionId).filter(Objects::nonNull).toList())
                .stream().collect(Collectors.toMap(a -> a.getId(), a -> a.getState().name()));
        return rows.stream().map(f -> toDto(f, withDetail, fixStates.get(f.getFixActionId()))).toList();
    }

    public FindingDto get(Long id) {
        return toDto(load(id), true);
    }

    /** Cheap owner lookup for authorization checks (no evidence parsing, no suggestions). */
    public String serviceOf(Long id) {
        return load(id).getService();
    }

    /** Keeps only the ids whose service is in the (lower-cased) allowed set. */
    public List<Long> idsInServices(Collection<Long> ids, Set<String> allowedLower) {
        return repo.findAllById(ids).stream()
                .filter(f -> allowedLower.contains(f.getService().toLowerCase(Locale.ROOT)))
                .map(FindingEntity::getId).toList();
    }

    // actions

    @Transactional
    public FindingDto setStatus(Long id, FindingStatus status, String user) {
        FindingEntity e = load(id);
        e.setStatus(status);
        e.setUpdatedBy(user);
        return toDto(repo.save(e), false);
    }

    /** Sends an automatable fix through the Remediation Gate (policy check, ledger, human approval if required). */
    @Transactional
    public Map<String, Object> applyFix(Long id, String suggestionId, String user) {
        // row lock: two simultaneous clicks serialise here, so the second one sees fixActionId and reuses the first action
        FindingEntity f = repo.findByIdForUpdate(id).orElseThrow(() -> new NoSuchElementException("finding not found"));
        if (f.getFixActionId() != null) {
            var existing = actionRepo.findById(f.getFixActionId()).orElse(null);
            if (existing != null && !existing.getState().isTerminal()) {   // a fix is already in flight: do not stack another
                return Map.of("actionId", existing.getId(), "incidentId", "fnd-" + id, "state", existing.getState().name(),
                        "policyDecision", existing.getPolicyDecision(), "policyReasons", existing.getPolicyReasons(), "reused", true);
            }
        }
        FixSuggestion s = advisor.advise(f, readEvidence(f.getEvidence())).stream()
                .filter(x -> x.automatable() && x.id().equals(suggestionId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("This suggestion cannot be applied automatically"));
        allowlist.require(s.targetService());
        var action = remediation.propose(new ProposeRequest("fnd-" + id, s.targetService(),
                RemediationActionType.valueOf(s.actionType()), s.actionParams()), "FINDING:" + user);
        f.setFixActionId(action.getId());
        repo.save(f);
        return Map.of("actionId", action.getId(), "incidentId", "fnd-" + id, "state", action.getState().name(),
                "policyDecision", action.getPolicyDecision(), "policyReasons", action.getPolicyReasons(), "reused", false);
    }

    // helpers

    /** Markdown report of the most urgent open findings, ready to paste into an editor or an AI assistant. */
    public String report(int limit) {
        List<FindingDto> rows = list(List.of(FindingStatus.OPEN, FindingStatus.ACKNOWLEDGED), null, Math.max(1, Math.min(limit, 50)), true);
        StringBuilder sb = new StringBuilder("# ORION findings report\n\n")
                .append(rows.size()).append(" open finding(s), most urgent first. Generated ").append(Instant.now()).append(".\n\n");
        int n = 1;
        for (FindingDto d : rows) {
            sb.append("## ").append(n++).append(". [").append(d.severity()).append("] ").append(d.title()).append('\n')
                    .append("- Service: ").append(d.service()).append(" | Type: ").append(d.type())
                    .append(" | Seen ").append(d.occurrences()).append("x | Worst impact ")
                    .append(Math.round(d.maxImpactMs())).append(" ms\n\n")
                    .append(d.summary()).append("\n\n");
            Object loc = d.evidence().get("codeLocation");
            if (loc != null) sb.append("Code location: `").append(loc).append("`\n\n");
            for (FixSuggestion s : d.suggestions()) {
                sb.append("### Fix: ").append(s.title()).append('\n').append(s.rationale()).append('\n');
                for (String step : s.steps()) sb.append("- ").append(step).append('\n');
                if (s.code() != null) {
                    sb.append("\n```").append(s.codeLanguage() == null ? "" : s.codeLanguage()).append('\n')
                            .append(s.code()).append("\n```\n");
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private FindingEntity load(Long id) {
        return repo.findById(id).orElseThrow(() -> new NoSuchElementException("finding not found"));
    }

    private FindingDto toDto(FindingEntity f, boolean withSuggestions) {
        String fixState = f.getFixActionId() == null ? null
                : actionRepo.findById(f.getFixActionId()).map(a -> a.getState().name()).orElse(null);
        return toDto(f, withSuggestions, fixState);
    }

    private FindingDto toDto(FindingEntity f, boolean withSuggestions, String fixState) {
        Map<String, Object> ev = withSuggestions ? readEvidence(f.getEvidence()) : Map.of();   // list rows carry no evidence
        List<String> traces = f.getSampleTraceIds().isBlank() ? List.of() : List.of(f.getSampleTraceIds().split(","));
        return new FindingDto(f.getId(), f.getType(), f.getSeverity(), f.getStatus(), f.getSource(), f.getService(),
                f.getResource(), f.getTitle(), f.getSummary(), ev, f.getOccurrences(), f.getTotalImpactMs(),
                f.getMaxImpactMs(), f.getFirstSeen(), f.getLastSeen(), traces, f.getFixActionId(), fixState,
                withSuggestions ? advisor.advise(f, ev) : List.of());
    }

    private Map<String, Object> readEvidence(String json) {
        try {
            return mapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String mergeTraces(String existing, Set<String> fresh) {
        List<String> all = new ArrayList<>(existing == null || existing.isBlank() ? List.of() : List.of(existing.split(",")));
        for (String t : fresh) { all.remove(t); all.add(t); }
        return String.join(",", all.subList(Math.max(0, all.size() - 5), all.size()));
    }

    private static String cut(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }

    /** "Something changed, refetch": sent after every committed change, not only for brand-new findings. Best effort by design. */
    public void announce(String reason) {
        try {
            redis.convertAndSend("orion:events:findings",
                    mapper.writeValueAsString(Map.of("type", "FINDING_EVENT", "reason", reason)));
        } catch (Exception ignored) {
            // the browser re-syncs on reconnect and when the tab becomes visible again
        }
    }

    private void publish(Detection d) {
        notifier.onFinding(d);
        try {
            redis.convertAndSend("orion:events:findings", mapper.writeValueAsString(
                    Map.of("type", "FINDING_EVENT", "finding_type", d.type().name(), "service", d.service())));
        } catch (Exception ignored) {
            // live push is best-effort; the UI also polls
        }
    }
}
