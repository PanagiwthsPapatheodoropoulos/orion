package com.orion.ingestion.incident.dto;

import com.orion.ingestion.incident.enums.IncidentStatus;

public record ResolveIncidentResponse(String incidentId, IncidentStatus status) {}
