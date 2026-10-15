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

@Tag(name = "System", description = "Pipeline freshness")
@RestController
@RequestMapping("/api/system")
@RequiredArgsConstructor
public class SystemStatusController {

    private final StringRedisTemplate redis;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final software.amazon.awssdk.services.dynamodb.DynamoDbClient dynamo;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    @org.springframework.beans.factory.annotation.Value("${orion.aws.incidents-table-name:ActiveIncidents}")
    private String incidentsTable;

    private volatile Map<String, Boolean> dependencies = Map.of();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> gauges =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Probed in the background so a dead dependency can never stall the status endpoint. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 15_000, initialDelay = 3_000)
    public void probe() {
        Map<String, Boolean> next = new java.util.LinkedHashMap<>();
        next.put("redis", ok(() -> redis.opsForValue().get(MetricsKeys.LAST_SPAN_KEY)));
        next.put("postgres", ok(() -> jdbc.queryForObject("SELECT 1", Integer.class)));
        next.put("dynamodb", ok(() -> dynamo.describeTable(b -> b.tableName(incidentsTable))));
        next.forEach((name, up) -> gauges.computeIfAbsent(name, n -> {
            var v = new java.util.concurrent.atomic.AtomicInteger(1);
            io.micrometer.core.instrument.Gauge.builder("orion_dependency_up", v, java.util.concurrent.atomic.AtomicInteger::get)
                    .tag("dependency", n).register(meters);
            return v;
        }).set(up ? 1 : 0));
        dependencies = Map.copyOf(next);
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
