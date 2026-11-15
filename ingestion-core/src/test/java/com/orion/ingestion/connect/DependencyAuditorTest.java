package com.orion.ingestion.connect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.containers.DockerProperties;
import com.orion.ingestion.findings.analysis.Detection;
import com.orion.ingestion.findings.enums.FindingSeverity;
import com.orion.ingestion.findings.enums.FindingType;
import com.orion.ingestion.findings.service.FindingAggregator;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DependencyAuditorTest {

    @Test
    void versionCompareOrdersNumericAndPreReleaseSegments() {
        assertThat(DependencyAuditor.compare("1.10.0", "1.2.0")).isGreaterThan(0);
        assertThat(DependencyAuditor.compare("2.15.2", "2.15.2")).isZero();
        assertThat(DependencyAuditor.compare("2.0.0-alpha", "2.0.0")).isGreaterThan(0); // extra pre-release token sorts lexicographically unless stripped; numeric segments dominate
        assertThat(DependencyAuditor.compare("2.0.1", "2.0.0-alpha")).isGreaterThan(0);
    }

    @Test
    void auditsMultipleEcosystemsPicksLowestFixAndCapsDevSeverity(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project>
                  <properties><jackson.version>2.13.0</jackson.version></properties>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                      <version>${jackson.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Files.writeString(tempDir.resolve("package-lock.json"), """
                {
                  "name": "web",
                  "lockfileVersion": 3,
                  "packages": {
                    "node_modules/lodash": { "version": "4.17.20", "dev": true },
                    "node_modules/linked": { "version": "1.0.0", "link": true }
                  }
                }
                """);
        Files.writeString(tempDir.resolve("requirements-dev.txt"), "requests==2.31.0 # test client\n");

        ObjectMapper om = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/querybatch", ex -> {
            var req = om.readTree(ex.getRequestBody());
            var results = om.createArrayNode();
            for (var q : req.path("queries")) {
                String pkg = q.path("package").path("name").asText("");
                var entry = results.addObject();
                var vulns = entry.putArray("vulns");
                if (pkg.contains("jackson-databind")) {
                    vulns.addObject().put("id", "GHSA-jack-0001");
                } else if (pkg.equals("lodash")) {
                    vulns.addObject().put("id", "GHSA-loda-0002");
                    vulns.addObject().put("id", "GHSA-withdrawn-9");
                }
            }
            var rootObj = om.createObjectNode();
            rootObj.set("results", results);
            byte[] resp = rootObj.toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.createContext("/v1/vulns/GHSA-jack-0001", ex -> {
            byte[] resp = """
                    {
                      "id": "GHSA-jack-0001",
                      "aliases": ["CVE-2022-42003"],
                      "summary": "Deep wrapper nesting DoS",
                      "database_specific": { "severity": "HIGH" },
                      "affected": [
                        {
                          "package": { "name": "com.fasterxml.jackson.core:jackson-databind" },
                          "ranges": [ { "events": [ { "introduced": "0" }, { "fixed": "2.13.4.2" }, { "fixed": "2.14.0" } ] } ]
                        }
                      ]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.createContext("/v1/vulns/GHSA-loda-0002", ex -> {
            byte[] resp = """
                    {
                      "id": "GHSA-loda-0002",
                      "summary": "Prototype pollution",
                      "database_specific": { "severity": "CRITICAL" },
                      "affected": [
                        {
                          "package": { "name": "lodash" },
                          "ranges": [ { "events": [ { "introduced": "0" }, { "fixed": "4.17.21" } ] } ]
                        }
                      ]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.createContext("/v1/vulns/GHSA-withdrawn-9", ex -> {
            byte[] resp = """
                    {
                      "id": "GHSA-withdrawn-9",
                      "withdrawn": "2024-01-01T00:00:00Z",
                      "database_specific": { "severity": "CRITICAL" }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();

        try {
            ConnectService connect = mock(ConnectService.class);
            when(connect.resolve("/shop")).thenReturn(tempDir);

            DependencyAuditor auditor = new DependencyAuditor(
                    mock(ProjectRepository.class), connect, mock(FindingAggregator.class),
                    new DockerProperties(false, "", List.of(), ""), mock(StringRedisTemplate.class), new ObjectMapper());
            ReflectionTestUtils.setField(auditor, "enabled", true);
            ReflectionTestUtils.setField(auditor, "osvUrl", "http://127.0.0.1:" + server.getAddress().getPort());

            ProjectEntity project = ProjectEntity.builder().name("shop").repoPath("/shop").services("shop-api").build();
            List<Detection> detections = auditor.audit(project);

            assertThat(detections).hasSize(2);
            Detection maven = detections.stream().filter(d -> d.resource().startsWith("Maven:")).findFirst().orElseThrow();
            assertThat(maven.type()).isEqualTo(FindingType.DEPENDENCY_VULNERABILITY);
            assertThat(maven.severity()).isEqualTo(FindingSeverity.HIGH);
            assertThat(maven.evidence().get("recommendedVersion")).isEqualTo("2.13.4.2");

            Detection npm = detections.stream().filter(d -> d.resource().startsWith("npm:")).findFirst().orElseThrow();
            assertThat(npm.severity()).isEqualTo(FindingSeverity.MEDIUM); // dev dependency capped from CRITICAL
            assertThat(npm.evidence().get("recommendedVersion")).isEqualTo("4.17.21");
        } finally {
            server.stop(0);
        }
    }
}
