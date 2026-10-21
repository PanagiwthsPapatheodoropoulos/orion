package com.orion.ingestion.remediation.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orion.ingestion.remediation.dto.ActionDispatchedEvent;
import com.orion.ingestion.remediation.dto.ActionStatusEvent;
import com.orion.ingestion.remediation.service.TopicArnResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import com.orion.ingestion.remediation.service.RemediationLedger;
import com.orion.ingestion.remediation.service.RemediationService;
import java.util.HashMap;

@Slf4j
@Component
@RequiredArgsConstructor
public class RemediationEvents {

    private final SnsClient snsClient;
    private final TopicArnResolver topicArnResolver;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final RemediationService remediationService;

    @Value("${orion.remediation.signing-key:${orion.jwt.secret}}")
    private String signingKey;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onActionDispatched(ActionDispatchedEvent event) {
        try {
            Map<String, Object> params = event.parameters() != null ? event.parameters() : Map.of();
            String paramsJson = mapper.writeValueAsString(params);
            String signature = sign(canonical(event, paramsJson), signingKey);

            Map<String, Object> snsMessage = Map.of(
                    "action_id", event.actionId(),
                    "incident_id", event.incidentId(),
                    "service_name", event.serviceName(),
                    "action_type", event.actionType().name(),
                    "parameters", params,
                    "parameters_json", paramsJson,          // the signature covers THIS exact string
                    "issued_at", event.issuedAtEpochSec(),
                    "expires_at", event.expiresAtEpochSec(),
                    "signature", signature
            );

            String topicArn = topicArnResolver.resolve();
            snsClient.publish(PublishRequest.builder()
                    .topicArn(topicArn)
                    .message(mapper.writeValueAsString(snsMessage))
                    .subject("ORION Gate Dispatched: " + event.actionType().name() + " for " + event.serviceName())
                    .build());

            log.info("Dispatched HMAC-signed remediation action {} to SNS topic {}", event.actionId(), topicArn);
            broadcastWs("DISPATCHED", event.actionId(), event.incidentId(), event.serviceName(), event.actionType().name(), event.diff());
        } catch (Exception e) {
            log.error("Failed to publish dispatched remediation action {} to SNS: {}", event.actionId(), e.getMessage(), e);
            try {
                remediationService.failDispatch(event.actionId(), "dispatch_failed: " + e.getMessage());
            } catch (Exception ex) {
                log.warn("Could not close action {} after the failed dispatch (the reaper will): {}", event.actionId(), ex.getMessage());
            }
        }
    }

    static String canonical(ActionDispatchedEvent e, String paramsJson) {
        return String.join("|", e.actionId(), e.incidentId(), e.serviceName(), e.actionType().name(),
                String.valueOf(e.issuedAtEpochSec()), String.valueOf(e.expiresAtEpochSec()),
                RemediationLedger.sha256(paramsJson));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStatusChanged(ActionStatusEvent event) {
        broadcastWs(event.state().name(), event.actionId(), event.incidentId(), event.serviceName(), event.actionType().name(), event.diff());
    }

    private void broadcastWs(String status, String actionId, String incidentId, String service, String action, String diff) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "REMEDIATION_EVENT");
            payload.put("status", status);
            payload.put("action_id", actionId);
            payload.put("incident_id", incidentId);
            payload.put("service_name", service);
            payload.put("action_type", action);
            payload.put("diff", diff != null ? diff : "[]");
            payload.put("timestamp", System.currentTimeMillis());
            redis.convertAndSend("orion:events:remediation", mapper.writeValueAsString(payload));
        } catch (Exception e) {
            log.warn("Failed to broadcast remediation event to Redis pub/sub: {}", e.getMessage());
        }
    }

    public static String sign(String data, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException("HMAC signing failed", e);
        }
    }

    public static boolean verifySignature(String data, String signature, String key) {
        String expected = sign(data, key);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
    }
}
