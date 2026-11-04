package com.orion.ingestion.findings.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.findings.dto.FindingDto;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingStatus;
import com.orion.ingestion.findings.enums.FindingType;
import com.orion.ingestion.project.repository.ProjectRepository;
import com.orion.ingestion.threshold.service.ThresholdConfigService;
import com.orion.ingestion.topology.service.TopologyGraphService;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FullReportServiceTest {

    @Test
    void scopesInDatabaseRedactsSecretsAndRespectsSizeBudget() {
        FindingService findingService = mock(FindingService.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        ThresholdConfigService thresholdSvc = mock(ThresholdConfigService.class);
        TopologyGraphService topologySvc = mock(TopologyGraphService.class);
        DynamoDbClient dynamo = mock(DynamoDbClient.class);

        when(projectRepo.findAll()).thenReturn(List.of());
        when(topologySvc.getLiveTopology()).thenReturn(Map.of("edges", List.of(), "serviceStats", Map.of()));
        when(thresholdSvc.all()).thenReturn(Map.of("shop-api", new ServiceThresholds(0.05, 1000, 300)));
        when(dynamo.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().items(List.of()).build());

        FindingDto dto = new FindingDto(
                42L, FindingType.SILENT_EXCEPTION, FindingSeverity.HIGH, FindingStatus.OPEN, "TRACE",
                "shop-api", "NPE", "Swallowed NPE", "Header token Authorization: Bearer supersecrettoken123",
                Map.of("codeLocation", "src/Order.java:42", "dsn", "postgres://admin:topsecretpw@db/prod"),
                3L, 0.0, 0.0, Instant.now(), Instant.now(), List.of("tr-1"), null, null, List.of());
        when(findingService.listScoped(any(), eq(List.of("shop", "shop-api")), eq(true), eq(500), eq(true)))
                .thenReturn(List.of(dto));

        FullReportService svc = new FullReportService(
                findingService, projectRepo, thresholdSvc, topologySvc, dynamo, new ObjectMapper());

        Map<String, Object> report = svc.build(false, 200_000, List.of("shop", "shop-api"), true);
        String md = String.valueOf(report.get("markdown"));

        verify(findingService).listScoped(any(), eq(List.of("shop", "shop-api")), eq(true), eq(500), eq(true));
        assertThat(report.get("findings")).isEqualTo(1);
        assertThat(report.get("truncated")).isEqualTo(false);
        assertThat(md).contains("# ORION full report").contains("src/Order.java:42")
                .doesNotContain("supersecrettoken123").doesNotContain("topsecretpw");

        // Enforce 10k floor and truncation marker when findings exceed budget
        FindingDto big = new FindingDto(
                43L, FindingType.SLOW_ENDPOINT, FindingSeverity.CRITICAL, FindingStatus.OPEN, "TRACE",
                "shop-api", "r", "Slow", "X".repeat(2500), Map.of("payload", "Y".repeat(3000)),
                10L, 5000.0, 1500.0, Instant.now(), Instant.now(), List.of(), null, null, List.of());
        when(findingService.list(any(), eq(null), anyInt(), anyBoolean()))
                .thenReturn(List.of(big, big, big, big));

        Map<String, Object> capped = svc.build(false, 10_000, List.of(), false);
        assertThat(capped.get("truncated")).isEqualTo(true);
        assertThat(String.valueOf(capped.get("markdown"))).contains("Report cut at the size limit");
    }
}
