package com.orion.ingestion.config.controller;

import com.orion.ingestion.audit.Auditable;
import com.orion.ingestion.config.RuntimeSettings;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.service.FindingNotifier;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.security.Principal;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import com.orion.ingestion.common.NetGuard;
import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.findings.FindingProperties;
import org.springframework.beans.factory.annotation.Value;
import java.net.UnknownHostException;

@Tag(name = "Runtime Settings", description = "Admin-editable settings stored in the database (no restart needed)")
@RestController
@RequestMapping("/api/admin/settings")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class SettingsController {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.:-]{1,100}");

    private final RuntimeSettings settings;
    private final FindingNotifier notifier;
    private final FindingProperties findingProps;
    private final AnomalyProperties anomalyProps;

    @Value("${orion.incidents.auto-resolve-quiet-seconds:600}")
    private long quietSeconds;

    @Value("${orion.remediation.max-auto-per-hour:3}")
    private int maxAutoDefault;

    private record Tunable(String field, String key, String label, long min, long max, String help) {}

    /** Every threshold an admin may change at runtime. LiveFindingProperties, the anomaly detector, the incident resolver and the notifier read the same keys. */
    private static final List<Tunable> TUNABLES = List.of(
            new Tunable("slowQueryMs", "findings.slowQueryMs", "Slow query threshold (ms)", 10, 600_000,
                    "A database call slower than this becomes a Slow query finding."),
            new Tunable("slowEndpointMs", "findings.slowEndpointMs", "Slow endpoint threshold (ms)", 50, 600_000,
                    "A server request slower than this is analysed for where its time goes (Slow endpoint finding)."),
            new Tunable("unboundedQueryMs", "findings.unboundedQueryMs", "Unbounded query threshold (ms)", 10, 600_000,
                    "A SELECT without WHERE/LIMIT is only flagged when it also takes longer than this."),
            new Tunable("nPlusOneMinRepeats", "findings.nPlusOneMinRepeats", "N+1: minimum repeats per request", 2, 1_000,
                    "The same query or HTTP call repeated at least this many times inside ONE request counts as N+1."),
            new Tunable("autoResolveMinutes", "findings.autoResolveMinutes", "Auto-ignore trace findings after (min)", 1, 10_080,
                    "A trace finding that has not been seen for this long moves to Findings > Ignored (auto-ignored). It returns to Open if the problem comes back."),
            new Tunable("infraAutoResolveMinutes", "findings.infraAutoResolveMinutes", "Auto-ignore infra findings after (min)", 1, 10_080,
                    "Container, log and config findings that have not been seen for this long move to Findings > Ignored (auto-ignored). They return to Open if the problem comes back."),
            new Tunable("escalateHighAt", "findings.escalateHighAt", "Escalate to HIGH after N occurrences", 1, 1_000_000,
                    "Occurrence count at which a finding is raised to HIGH. Must stay below the CRITICAL value."),
            new Tunable("escalateCriticalAt", "findings.escalateCriticalAt", "Escalate to CRITICAL after N occurrences", 1, 1_000_000,
                    "Occurrence count at which a finding is raised to CRITICAL."),
            new Tunable("anomalyCooldownSeconds", "anomaly.cooldownSeconds", "Anomaly alert cooldown (s)", 10, 86_400,
                    "After an anomaly alert fires for a service, the same alert is muted for this long (prevents alert floods)."),
            new Tunable("anomalyMinSamples", "anomaly.minSamples", "Minimum requests before an anomaly can fire", 1, 100_000,
                    "Minimum requests inside the window before error rate / p99 are trusted. Avoids alerts on 1 failure out of 2 calls."),
            new Tunable("incidentQuietSeconds", "incidents.quietSeconds", "Auto-resolve an incident after quiet for (s)", 30, 86_400,
                    "An OPEN incident closes itself when its services have not breached a threshold for this long. It stays under Incidents > Auto-closed."),
            new Tunable("notifyMaxPerMinute", "notify.maxPerMinute", "Webhook notifications per minute (max)", 1, 600,
                    "Webhook (Slack/Teams/Discord) messages per minute. Extra ones are skipped so a noisy app cannot flood the channel."),
            new Tunable("slowInteractionMs", "findings.slowInteractionMs", "Slow user action threshold (ms)", 100, 600_000,
                    "A click or form submit in the browser that takes longer than this (until the UI has settled) becomes a Slow user action finding."));

    @GetMapping
    public Map<String, Object> get() {
        var p = settings.policy();
        String hook = notifier.webhookUrl();
        String host = "";
        try {
            host = hook.isBlank() ? "" : Objects.toString(URI.create(hook).getHost(), "");
        } catch (Exception ignored) {
            // malformed value: show nothing rather than leak it
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("enabled", p.enabled());
        policy.put("protectedServices", p.protectedServices());
        policy.put("maxMemoryLimitMb", p.maxMemoryLimitMb());
        policy.put("maxMemoryIncreasePercent", p.maxMemoryIncreasePercent());
        policy.put("maxAutoPerHour", settings.integer("policy.maxAutoPerHour", maxAutoDefault));
        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("webhookConfigured", !hook.isBlank());
        notify.put("webhookHost", host);   // the URL itself usually contains a secret token: never echoed back
        notify.put("minSeverity", notifier.minSeverity().name());
        List<Map<String, Object>> detection = new ArrayList<>();
        for (Tunable t : TUNABLES) {
            long fallback = defaultOf(t.key());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("field", t.field());
            row.put("label", t.label());
            row.put("help", t.help());
            row.put("value", settings.integer(t.key(), (int) fallback));
            row.put("default", fallback);
            row.put("min", t.min());
            row.put("max", t.max());
            row.put("overridden", settings.get(t.key()).isPresent());
            detection.add(row);
        }
        return Map.of("policy", policy, "notify", notify, "detection", detection);
    }

    /** Body: {"policy": {...}, "notify": {...}}. A key set to null resets it to the env default. */
    @PutMapping
    @Auditable
    public Map<String, Object> update(@RequestBody Map<String, Object> body, Principal principal) {
        String who = principal != null ? principal.getName() : "admin";
        Map<String, String> sets = new LinkedHashMap<>();
        List<String> resets = new ArrayList<>();
        // 1) validate EVERYTHING first: one bad field must not leave half the request applied
        if (body.get("policy") instanceof Map<?, ?> pol) {
            stage(sets, resets, pol, "enabled", "policy.enabled", SettingsController::asBool);
            stage(sets, resets, pol, "protectedServices", "policy.protectedServices", SettingsController::asNames);
            stage(sets, resets, pol, "maxMemoryLimitMb", "policy.maxMemoryLimitMb", v -> asInt(v, 64, 65536));
            stage(sets, resets, pol, "maxMemoryIncreasePercent", "policy.maxMemoryIncreasePercent", v -> asInt(v, 1, 100));
            stage(sets, resets, pol, "maxAutoPerHour", "policy.maxAutoPerHour", v -> asInt(v, 0, 1000));
        }
        if (body.get("notify") instanceof Map<?, ?> nt) {
            stage(sets, resets, nt, "webhookUrl", "notify.webhookUrl", SettingsController::asUrl);
            stage(sets, resets, nt, "minSeverity", "notify.minSeverity", SettingsController::asSeverity);
        }
        if (body.get("detection") instanceof Map<?, ?> det) {
            for (Tunable t : TUNABLES) {
                stage(sets, resets, det, t.field(), t.key(), v -> asInt(v, (int) t.min(), (int) t.max()));
            }
        }
        int high = effective(sets, resets, "findings.escalateHighAt", (int) defaultOf("findings.escalateHighAt"));
        int crit = effective(sets, resets, "findings.escalateCriticalAt", (int) defaultOf("findings.escalateCriticalAt"));
        if (high >= crit) {
            throw new IllegalArgumentException("escalateHighAt (" + high + ") must be lower than escalateCriticalAt (" + crit + ")");
        }
        // 2) only now touch the database
        resets.forEach(settings::remove);
        sets.forEach((k, v) -> settings.put(k, v, who));
        log.info("Runtime settings changed by {}: set={} reset={}", who, sets.keySet(), resets);   // keys only: values may be secrets
        return get();
    }

    private void stage(Map<String, String> sets, List<String> resets, Map<?, ?> section, String field, String key,
                       Function<Object, String> check) {
        if (!section.containsKey(field)) return;
        Object v = section.get(field);
        if (v == null) resets.add(key);
        else sets.put(key, check.apply(v));
    }

    private int effective(Map<String, String> sets, List<String> resets, String key, int fallback) {
        if (sets.containsKey(key)) return Integer.parseInt(sets.get(key));
        if (resets.contains(key)) return fallback;
        return settings.integer(key, fallback);
    }

    @PostMapping("/notify/test")
    @Auditable
    public Map<String, Object> testNotify() {
        String hook = notifier.webhookUrl();
        if (hook.isBlank()) throw new IllegalArgumentException("No webhook is configured");
        try {   // the send itself is asynchronous: report an unreachable or blocked target here instead of silently
            NetGuard.requirePublic(URI.create(hook).getHost());
        } catch (Exception e) {
            throw new IllegalArgumentException("ORION cannot send to this webhook: " + e.getMessage());
        }
        notifier.notifyText("[ORION] Test notification: the webhook works.");
        return Map.of("sent", true);
    }

    private long defaultOf(String key) {
        return switch (key) {
            case "findings.slowQueryMs" -> findingProps.slowQueryMs();
            case "findings.slowEndpointMs" -> findingProps.slowEndpointMs();
            case "findings.unboundedQueryMs" -> findingProps.unboundedQueryMs();
            case "findings.nPlusOneMinRepeats" -> findingProps.nPlusOneMinRepeats();
            case "findings.autoResolveMinutes" -> findingProps.autoResolveMinutes();
            case "findings.infraAutoResolveMinutes" -> findingProps.infraAutoResolveMinutes();
            case "findings.escalateHighAt" -> findingProps.escalateHighAt();
            case "findings.escalateCriticalAt" -> findingProps.escalateCriticalAt();
            case "findings.slowInteractionMs" -> findingProps.slowInteractionMs();
            case "anomaly.cooldownSeconds" -> anomalyProps.cooldownSeconds();
            case "anomaly.minSamples" -> anomalyProps.minSamples();
            case "incidents.quietSeconds" -> quietSeconds;
            default -> FindingNotifier.DEFAULT_MAX_PER_MINUTE;
        };
    }

    private static String asBool(Object v) {
        if (v instanceof Boolean b) return b.toString();
        throw new IllegalArgumentException("expected true or false");
    }

    private static String asInt(Object v, int min, int max) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            long l = n.longValue();   // never intValue(): 4294967297 would wrap to 1 and pass the range check
            if (!Double.isNaN(d) && d == (double) l && l >= min && l <= max) return String.valueOf(l);
        }
        throw new IllegalArgumentException("expected a whole number between " + min + " and " + max);
    }

    private static String asNames(Object v) {
        if (!(v instanceof List<?> l) || l.size() > 100) throw new IllegalArgumentException("expected a list of at most 100 service names");
        List<String> out = new ArrayList<>();
        for (Object o : l) {
            String s = String.valueOf(o).trim();
            if (!NAME.matcher(s).matches()) throw new IllegalArgumentException("invalid service name: " + s);
            out.add(s);
        }
        return String.join(",", out);
    }

    private static String asUrl(Object v) {
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return "";   // explicitly disabled, even if the env var is set
        URI u = URI.create(s);        // IllegalArgumentException -> HTTP 400
        if (s.length() > 500 || u.getHost() == null || !("http".equals(u.getScheme()) || "https".equals(u.getScheme()))) {
            throw new IllegalArgumentException("expected an http(s) URL (max 500 chars)");
        }
        if (u.getUserInfo() != null) throw new IllegalArgumentException("credentials inside the URL are not allowed");
        try {   // early feedback only: the send-time connection is checked again against the addresses it really uses
            NetGuard.requirePublic(u.getHost());
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("webhook host does not resolve to a public address");
        }
        return s;
    }

    private static String asSeverity(Object v) {
        return FindingSeverity.valueOf(String.valueOf(v).trim().toUpperCase(Locale.ROOT)).name();
    }
}
