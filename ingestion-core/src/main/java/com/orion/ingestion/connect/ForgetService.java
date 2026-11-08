package com.orion.ingestion.connect;

import com.orion.ingestion.config.AnomalyProperties;
import com.orion.ingestion.findings.repository.FindingRepository;
import com.orion.ingestion.incident.enums.IncidentStatus;
import com.orion.ingestion.metrics.MetricsKeys;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import com.orion.ingestion.metrics.PeerAliases;

/** Wipes everything ORION knows about a project: registration, findings, open incidents, topology nodes and live counters. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ForgetService {

    public record Result(String project, List<String> services, int findingsRemoved,
                         List<String> incidentsResolved, int topologyRemoved) {}

    private final ProjectRepository projects;
    private final FindingRepository findings;
    private final StringRedisTemplate redis;
    private final DynamoDbClient dynamo;
    private final AnomalyProperties anomaly;
    private final TransactionTemplate tx;

    @Value("${orion.aws.incidents-table-name:ActiveIncidents}")
    private String incidentsTable;

    public Result forget(Long projectId) {
        ProjectEntity p = projects.findById(projectId)
                .orElseThrow(() -> new NoSuchElementException("Project not found"));

        Set<String> names = new LinkedHashSet<>();
        names.add(p.getName());
        if (p.getServices() != null) {
            for (String s : p.getServices().split(",")) if (!s.isBlank()) names.add(s.trim());
        }
        Set<String> lower = names.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());

        Integer removed = tx.execute(s -> {
            int n = findings.purgeServices(lower);
            projects.deleteById(projectId);
            return n;
        });

        int topology = cleanTopology(lower);
        List<String> resolved = resolveIncidents(lower);
        announce(resolved);
        log.info("Forgot project '{}': findings={} incidents={} topology={}", p.getName(), removed, resolved.size(), topology);
        return new Result(p.getName(), new ArrayList<>(names), removed == null ? 0 : removed, resolved, topology);
    }

    /** Every open browser drops the forgotten project's findings, incidents, graph nodes and project card without a refresh. */
    private void announce(List<String> resolvedIncidents) {
        try {
            redis.convertAndSend("orion:events:findings", "{\"type\":\"FINDING_EVENT\",\"reason\":\"forget\"}");
            redis.convertAndSend("orion:events:topology", "{\"type\":\"TOPOLOGY_EVENT\"}");
            redis.convertAndSend("orion:events:projects", "{\"type\":\"PROJECTS_EVENT\"}");
            for (String id : resolvedIncidents) {
                redis.convertAndSend("orion:events:findings", "{\"type\":\"INCIDENT_RESOLVED\",\"incident_id\":\"" + id + "\"}");
            }
        } catch (Exception e) {
            log.debug("Live update after forget not sent: {}", e.getMessage());
        }
    }

    // topology + live counters (best effort: a Redis hiccup must not undo the DB cleanup)

    private int cleanTopology(Set<String> lower) {
        int removed = 0;
        try {
            Set<String> nodes = redis.opsForZSet().range(MetricsKeys.SERVICES_ZSET, 0, -1);
            List<String> gone = nodes == null ? List.of()
                    : nodes.stream().filter(n -> lower.contains(n.toLowerCase(Locale.ROOT))).toList();
            if (!gone.isEmpty()) {
                redis.opsForZSet().remove(MetricsKeys.SERVICES_ZSET, gone.toArray());
                removed += gone.size();
            }

            Set<String> edgeIds = redis.opsForZSet().range(MetricsKeys.EDGES_ZSET, 0, -1);
            List<String> dead = new ArrayList<>();
            Set<String> peers = new HashSet<>();
            Set<String> stillUsed = new HashSet<>();
            if (edgeIds != null) {
                for (String id : edgeIds) {
                    int a = id.indexOf(MetricsKeys.EDGE_SEP);
                    if (a < 0) continue;
                    String src = id.substring(0, a);
                    String dst = id.substring(a + MetricsKeys.EDGE_SEP.length());
                    boolean s = lower.contains(src.toLowerCase(Locale.ROOT));
                    boolean d = lower.contains(dst.toLowerCase(Locale.ROOT));
                    if (s || d) {
                        dead.add(id);
                        if (!s) peers.add(src);
                        if (!d) peers.add(dst);
                    } else {
                        stillUsed.add(src);
                        stillUsed.add(dst);
                    }
                }
            }
            if (!dead.isEmpty()) {
                redis.opsForZSet().remove(MetricsKeys.EDGES_ZSET, dead.toArray());
                removed += dead.size();
            }
            // databases / brokers that only the forgotten project talked to
            List<String> orphans = peers.stream().filter(p -> !stillUsed.contains(p)).toList();
            if (!orphans.isEmpty()) redis.opsForZSet().remove(MetricsKeys.SERVICES_ZSET, orphans.toArray());

            for (var a : redis.opsForHash().entries(PeerAliases.KEY).entrySet()) {
                if (lower.contains(String.valueOf(a.getValue()).toLowerCase(Locale.ROOT))) {
                    redis.opsForHash().delete(PeerAliases.KEY, a.getKey());
                }
            }
            // stale per-minute counters would otherwise keep firing anomalies for a few minutes
            long minute = System.currentTimeMillis() / 60_000;
            for (int i = 0; i <= anomaly.maxWindowBuckets() + 1; i++) {
                hdel(MetricsKeys.svcBucket(minute - i), field -> lower.contains(namePart(field).toLowerCase(Locale.ROOT)));
                hdel(MetricsKeys.originBucket(minute - i), field -> lower.contains(field.toLowerCase(Locale.ROOT)));
                hdel(MetricsKeys.edgeBucket(minute - i), field -> {
                    String edge = namePart(field);
                    int a = edge.indexOf(MetricsKeys.EDGE_SEP);
                    if (a < 0) return false;
                    return lower.contains(edge.substring(0, a).toLowerCase(Locale.ROOT))
                            || lower.contains(edge.substring(a + MetricsKeys.EDGE_SEP.length()).toLowerCase(Locale.ROOT));
                });
            }
        } catch (Exception e) {
            log.warn("Topology cleanup incomplete: {}", e.getMessage());
        }
        return removed;
    }

    private static String namePart(String field) {
        int p = field.lastIndexOf('|');
        return p < 0 ? field : field.substring(0, p);
    }

    private void hdel(String key, Predicate<String> match) {
        Set<Object> fields = redis.opsForHash().keys(key);
        Object[] del = fields.stream().map(String::valueOf).filter(match).toArray();
        if (del.length > 0) redis.opsForHash().delete(key, del);
    }

    // incidents (DynamoDB)

    private List<String> resolveIncidents(Set<String> lower) {
        List<String> resolved = new ArrayList<>();
        try {
            for (IncidentStatus st : List.of(IncidentStatus.OPEN, IncidentStatus.INVESTIGATING)) {
                Map<String, AttributeValue> start = null;
                int pages = 0;
                do {
                    QueryResponse res = dynamo.query(QueryRequest.builder()
                            .tableName(incidentsTable)
                            .indexName("status-created_at-index")
                            .keyConditionExpression("#s = :s")
                            .expressionAttributeNames(Map.of("#s", "status"))
                            .expressionAttributeValues(Map.of(":s", AttributeValue.fromS(st.name())))
                            .exclusiveStartKey(start)
                            .build());
                    for (Map<String, AttributeValue> item : res.items()) {
                        AttributeValue root = item.get("root_cause_service");
                        AttributeValue id = item.get("incident_id");
                        if (root == null || root.s() == null || id == null || id.s() == null) continue;
                        if (!lower.contains(root.s().toLowerCase(Locale.ROOT))) continue;
                        try {
                            dynamo.updateItem(b -> b.tableName(incidentsTable)
                                    .key(Map.of("incident_id", AttributeValue.fromS(id.s())))
                                    .updateExpression("SET #s = :r, resolved_at = :t")
                                    .conditionExpression("attribute_exists(incident_id)")
                                    .expressionAttributeNames(Map.of("#s", "status"))
                                    .expressionAttributeValues(Map.of(
                                            ":r", AttributeValue.fromS(IncidentStatus.RESOLVED.name()),
                                            ":t", AttributeValue.fromS(Instant.now().toString()))));
                            resolved.add(id.s());
                        } catch (ConditionalCheckFailedException ignored) {
                            // already gone
                        }
                    }
                    start = res.hasLastEvaluatedKey() ? res.lastEvaluatedKey() : null;
                } while (start != null && ++pages < 50);
            }
        } catch (Exception e) {
            log.warn("Incident cleanup incomplete: {}", e.getMessage());
        }
        return resolved;
    }
}
