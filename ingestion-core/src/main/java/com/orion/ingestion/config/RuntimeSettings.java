package com.orion.ingestion.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** DB-backed overrides on top of the env defaults. Every replica re-reads them every few seconds. */
@Slf4j
@Service
public class RuntimeSettings {

    private final JdbcTemplate jdbc;
    private final PolicyProperties base;
    private volatile Map<String, String> snapshot = Map.of();

    public RuntimeSettings(JdbcTemplate jdbc, PolicyProperties base) {
        this.jdbc = jdbc;
        this.base = base;
    }

    @PostConstruct
    void init() {
        refresh();
    }

    @Scheduled(fixedDelayString = "${orion.settings.refresh-ms:5000}")
    public void refresh() {
        try {
            Map<String, String> next = new HashMap<>();
            jdbc.query("SELECT setting_key, setting_value FROM app_settings",
                    (RowCallbackHandler) rs -> next.put(rs.getString(1), rs.getString(2)));
            snapshot = Map.copyOf(next);
        } catch (Exception e) {
            log.warn("Runtime settings refresh failed, keeping the previous snapshot: {}", e.getMessage());
        }
    }

    public Optional<String> get(String key) { return Optional.ofNullable(snapshot.get(key)); }

    public String string(String key, String fallback) { return get(key).orElse(fallback); }

    public boolean bool(String key, boolean fallback) { return get(key).map(Boolean::parseBoolean).orElse(fallback); }

    public int integer(String key, int fallback) {
        try {
            return get(key).map(Integer::parseInt).orElse(fallback);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public List<String> list(String key, List<String> fallback) {
        return get(key).map(v -> Arrays.stream(v.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList())
                .orElse(fallback);
    }

    public void put(String key, String value, String user) {
        jdbc.update("INSERT INTO app_settings (setting_key, setting_value, updated_by, updated_at) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT (setting_key) DO UPDATE SET setting_value = EXCLUDED.setting_value, "
                + "updated_by = EXCLUDED.updated_by, updated_at = now()", key, value, user);
        Map<String, String> next = new HashMap<>(snapshot);
        next.put(key, value);
        snapshot = Map.copyOf(next);
    }

    public void remove(String key) {
        jdbc.update("DELETE FROM app_settings WHERE setting_key = ?", key);
        Map<String, String> next = new HashMap<>(snapshot);
        next.remove(key);
        snapshot = Map.copyOf(next);
    }

    /** Env defaults with the runtime overrides applied. Hard blocks and action lists stay env-only on purpose. */
    public PolicyProperties policy() {
        return new PolicyProperties(
                bool("policy.enabled", base.enabled()),
                base.autoApprovedActions(), base.requireApprovalActions(), base.blockedActions(),
                list("policy.protectedServices", base.protectedServices()),
                integer("policy.maxMemoryLimitMb", base.maxMemoryLimitMb()),
                integer("policy.maxMemoryIncreasePercent", base.maxMemoryIncreasePercent()));
    }
}
