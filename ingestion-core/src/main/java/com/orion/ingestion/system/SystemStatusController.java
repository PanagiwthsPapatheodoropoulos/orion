package com.orion.ingestion.system;

import com.orion.ingestion.metrics.MetricsKeys;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;
import com.orion.ingestion.ws.IncidentWebSocketHandler;
import jakarta.annotation.PostConstruct;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import java.util.LinkedHashMap;
import java.util.Properties;

@Tag(name = "System", description = "Pipeline freshness")
@RestController
@RequestMapping("/api/system")
@RequiredArgsConstructor
public class SystemStatusController {

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final DynamoDbClient dynamo;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final IncidentWebSocketHandler ws;

    @Value("${orion.aws.incidents-table-name:ActiveIncidents}")
    private String incidentsTable;

    private volatile Map<String, Boolean> dependencies = Map.of();
    private final AtomicLong evictedKeys = new AtomicLong();

    @PostConstruct
    void registerGauges() {
        io.micrometer.core.instrument.Gauge.builder("orion_redis_evicted_keys", evictedKeys,
                AtomicLong::get).register(meters);
    }
    private final ConcurrentHashMap<String, AtomicInteger> gauges =
            new ConcurrentHashMap<>();

    /** Probed in the background so a dead dependency can never stall the status endpoint. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 3_000)
    public void probe() {
        Map<String, Boolean> next = new LinkedHashMap<>();
        next.put("redis", ok(() -> redis.opsForValue().get(MetricsKeys.LAST_SPAN_KEY)));
        next.put("postgres", ok(() -> jdbc.queryForObject("SELECT 1", Integer.class)));
        next.put("dynamodb", ok(() -> dynamo.describeTable(b -> b.tableName(incidentsTable))));
        next.forEach((name, up) -> gauges.computeIfAbsent(name, n -> {
            var v = new AtomicInteger(1);
            io.micrometer.core.instrument.Gauge.builder("orion_dependency_up", v, AtomicInteger::get)
                    .tag("dependency", n).register(meters);
            return v;
        }).set(up ? 1 : 0));
        Map<String, Boolean> before = dependencies;
        dependencies = Map.copyOf(next);
        if (!before.equals(dependencies)) ws.broadcastIncident("{\"type\":\"SYSTEM_EVENT\"}");   // a dependency went down or came back
        try {
            Properties st = redis.execute((RedisCallback<Properties>)
                    c -> c.serverCommands().info("stats"));
            String v = st == null ? null : st.getProperty("evicted_keys");
            if (v != null) evictedKeys.set(Long.parseLong(v.trim()));
        } catch (Exception ignored) {
            // Redis down: the dependency gauge already says so
        }
    }

    private static boolean ok(Runnable check) {
        try {
            check.run();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Long last = null;
        try {
            String v = redis.opsForValue().get(MetricsKeys.LAST_SPAN_KEY);
            if (v != null) last = Long.parseLong(v);
        } catch (Exception ignored) {
            // Redis down: report "unknown" rather than failing the header badge
        }
        Map<String, Object> out = new HashMap<>();
        out.put("lastSpanAt", last);
        out.put("now", System.currentTimeMillis());   // server clock, so the UI never compares against its own
        out.put("dependencies", dependencies);
        return out;
    }
}
