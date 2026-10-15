package com.orion.ingestion.findings.enums;

public enum FindingType {
    N_PLUS_ONE(false), SLOW_QUERY(false), SLOW_ENDPOINT(false), SEQUENTIAL_CALLS(false), RETRY_STORM(false),
    SILENT_EXCEPTION(false), SILENT_FAILURE(false), ERROR_ORIGIN(false),
    TIMEOUT(false), UNBOUNDED_QUERY(false),
    MEMORY_PRESSURE(true), OOM_KILLED(true), CRASH_LOOP(true), UNHEALTHY_CONTAINER(true), LOG_ERROR(true);

    private final boolean infra;

    FindingType(boolean infra) { this.infra = infra; }

    public boolean isInfra() { return infra; }
}
