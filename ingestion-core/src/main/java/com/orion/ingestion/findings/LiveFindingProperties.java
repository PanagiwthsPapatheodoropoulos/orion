package com.orion.ingestion.findings;

import com.orion.ingestion.config.RuntimeSettings;
import org.springframework.stereotype.Component;

/**
 * FindingProperties with the admin overrides from Settings applied on every read.
 * Same accessor names, so call sites only change their field type. Keys must match SettingsController.TUNABLES.
 */
@Component
public class LiveFindingProperties {

    private final FindingProperties base;
    private final RuntimeSettings settings;

    public LiveFindingProperties(FindingProperties base, RuntimeSettings settings) {
        this.base = base;
        this.settings = settings;
    }

    private int num(String name, long fallback) {
        return settings.integer("findings." + name, (int) Math.min(fallback, Integer.MAX_VALUE));
    }

    // tunable at runtime
    public long slowQueryMs() { return num("slowQueryMs", base.slowQueryMs()); }
    public long slowEndpointMs() { return num("slowEndpointMs", base.slowEndpointMs()); }
    public long unboundedQueryMs() { return num("unboundedQueryMs", base.unboundedQueryMs()); }
    public int nPlusOneMinRepeats() { return num("nPlusOneMinRepeats", base.nPlusOneMinRepeats()); }
    public int autoResolveMinutes() { return num("autoResolveMinutes", base.autoResolveMinutes()); }
    public int escalateHighAt() { return num("escalateHighAt", base.escalateHighAt()); }
    public int escalateCriticalAt() { return num("escalateCriticalAt", base.escalateCriticalAt()); }
    public long slowInteractionMs() { return num("slowInteractionMs", base.slowInteractionMs()); }

    // env-only
    public int infraAutoResolveMinutes() { return num("infraAutoResolveMinutes", base.infraAutoResolveMinutes()); }   // tunable in Settings
    public double dominantChildRatio() { return base.dominantChildRatio(); }
    public int sequentialMinCalls() { return base.sequentialMinCalls(); }
    public long sequentialMinTotalMs() { return base.sequentialMinTotalMs(); }
    public long sequentialMinCallMs() { return base.sequentialMinCallMs(); }
    public int retryMinAttempts() { return base.retryMinAttempts(); }
    public int retentionDays() { return base.retentionDays(); }
}
