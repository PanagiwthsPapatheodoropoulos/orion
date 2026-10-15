package com.orion.ingestion.findings.analysis;

import java.util.List;

public interface Detector {
    List<Detection> detect(TraceView trace);
}
