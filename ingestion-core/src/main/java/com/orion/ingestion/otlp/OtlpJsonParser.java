package com.orion.ingestion.otlp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.otlp.model.ExportTraceServiceRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OtlpJsonParser {

    private final ObjectMapper mapper;

    public ExportTraceServiceRequest parse(String jsonPayload) {
        try {
            return mapper.readValue(jsonPayload, ExportTraceServiceRequest.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to deserialize OTLP JSON trace payload", e);
        }
    }
}
