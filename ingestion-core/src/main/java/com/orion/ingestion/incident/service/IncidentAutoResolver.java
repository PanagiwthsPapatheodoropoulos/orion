package com.orion.ingestion.incident.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.anomaly.SlidingWindowAnomalyDetector;
import com.orion.ingestion.anomaly.enums.AnomalyType;
import com.orion.ingestion.incident.enums.IncidentStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import com.orion.ingestion.config.RuntimeSettings;
import org.springframework.beans.factory.annotation.Autowired;

/** Closes OPEN incidents whose services have stopped firing anomalies, so the incident list does not rot. */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentAutoResolver {

    private static final String LOCK = "orion:lock:incident-autoresolve";

    private final DynamoDbClient dynamo;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    @Value("${orion.aws.incidents-table-name:ActiveIncidents}") private String table;
    @Value("${orion.incidents.auto-resolve-enabled:true}") private boolean enabled;
    @Value("${orion.incidents.auto-resolve-quiet-seconds:600}") private long quietSeconds;
    @Value("${orion.incidents.auto-resolve-interval-ms:60000}") private long intervalMs;

    @Scheduled(fixedDelayString = "${orion.incidents.auto-resolve-interval-ms:60000}")
    public void run() {
        if (!enabled) return;
        try {
            long lockMs = Math.max(1000, (long) (intervalMs * 0.8));   // not released: exactly one replica per tick
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK, "1", Duration.ofMillis(lockMs)))) return;
            Instant now = Instant.now();
            Map<String, AttributeValue> start = null;
            int pages = 0;
            do {
                QueryResponse res = dynamo.query(QueryRequest.builder()
                        .tableName(table)
                        .indexName("status-created_at-index")
                        .keyConditionExpression("#s = :s")
                        .expressionAttributeNames(Map.of("#s", "status"))
                        .expressionAttributeValues(Map.of(":s", AttributeValue.fromS(IncidentStatus.OPEN.name())))
                        .exclusiveStartKey(start)
                        .build());
                for (Map<String, AttributeValue> item : res.items()) resolveIfQuiet(item, now);
                start = res.hasLastEvaluatedKey() ? res.lastEvaluatedKey() : null;
            } while (start != null && ++pages < 20);
        } catch (Exception e) {
            log.warn("Incident auto-resolve pass failed: {}", e.getMessage());
        }
    }

    @Autowired(required = false)
    private RuntimeSettings settings;

    private long quiet() {
        return settings != null ? settings.integer("incidents.quietSeconds", (int) quietSeconds) : quietSeconds;
    }

    private void resolveIfQuiet(Map<String, AttributeValue> item, Instant now) {
        AttributeValue id = item.get("incident_id");
        AttributeValue root = item.get("root_cause_service");
        AttributeValue trigger = item.get("trigger_service");
        AttributeValue created = item.get("created_at");
        if (id == null || id.s() == null || root == null || root.s() == null) return;
        try {
            if (created != null && created.s() != null
                    && OffsetDateTime.parse(created.s()).toInstant().isAfter(now.minusSeconds(quiet()))) return;   // too young
        } catch (Exception e) {
            return;   // unparsable timestamp: leave it for a human
        }
        // anomalies are keyed by the alerting service, which can differ from the root cause: check both
        for (String svc : trigger != null && trigger.s() != null ? new String[]{root.s(), trigger.s()} : new String[]{root.s()}) {
            if (Boolean.TRUE.equals(redis.hasKey(SlidingWindowAnomalyDetector.ACTIVE_PREFIX + svc))) return;   // breach seen recently
            for (AnomalyType t : AnomalyType.values()) {
                if (Boolean.TRUE.equals(redis.hasKey(SlidingWindowAnomalyDetector.COOLDOWN_PREFIX + svc + ":" + t.name()))) return;   // still firing
            }
        }
        try {
            dynamo.updateItem(b -> b.tableName(table)
                    .key(Map.of("incident_id", AttributeValue.fromS(id.s())))
                    .updateExpression("SET #s = :r, resolved_at = :t, resolved_by = :by")
                    .conditionExpression("#s = :open")
                    .expressionAttributeNames(Map.of("#s", "status"))
                    .expressionAttributeValues(Map.of(
                            ":r", AttributeValue.fromS(IncidentStatus.RESOLVED.name()),
                            ":t", AttributeValue.fromS(now.toString()),
                            ":by", AttributeValue.fromS("SYSTEM"),
                            ":open", AttributeValue.fromS(IncidentStatus.OPEN.name()))));
            redis.convertAndSend("orion:events:findings",
                    mapper.writeValueAsString(Map.of("type", "INCIDENT_RESOLVED", "incident_id", id.s())));
            log.info("Incident {} auto-resolved: {} quiet for {}s", id.s(), root.s(), quiet());
        } catch (ConditionalCheckFailedException ignored) {
            // resolved by someone else in the meantime
        } catch (Exception e) {
            log.warn("Could not auto-resolve {}: {}", id.s(), e.getMessage());
        }
    }
}
