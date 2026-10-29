package com.orion.ingestion.findings.enums;

public enum FindingType {
    N_PLUS_ONE(false), SLOW_QUERY(false), SLOW_ENDPOINT(false), SEQUENTIAL_CALLS(false), RETRY_STORM(false),
    SILENT_EXCEPTION(false), SILENT_FAILURE(false), ERROR_ORIGIN(false),
    TIMEOUT(false), UNBOUNDED_QUERY(false), CONNECTION_ERROR(false),
    MEMORY_PRESSURE(true), CPU_THROTTLING(true), OOM_KILLED(true), CRASH_LOOP(true), UNHEALTHY_CONTAINER(true), LOG_ERROR(true),
    DEPENDENCY_DOWN(true), CONFIG_ISSUE(true), DEPENDENCY_VULNERABILITY(true),
    FRONTEND_ERROR(false), SLOW_INTERACTION(false), CLIENT_STORM(false), WEB_VITALS(false), STORAGE_SECRET(false);

    private final boolean infra;

    FindingType(boolean infra) { this.infra = infra; }

    public boolean isInfra() { return infra; }
}
