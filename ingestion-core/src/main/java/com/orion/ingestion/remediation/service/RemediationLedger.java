package com.orion.ingestion.remediation.service;

import com.orion.ingestion.remediation.dto.LedgerEntry;
import com.orion.ingestion.remediation.enums.RemediationState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class RemediationLedger {

    private final JdbcTemplate jdbcTemplate;

    @Transactional
    public LedgerEntry recordTransition(String incidentId, String actionId,
                                         RemediationState fromState, RemediationState toState,
                                         String actor, String payloadJson) {
        jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, "ledger:" + incidentId);

        String fromStr = fromState != null ? fromState.name() : "NONE";
        String toStr = toState != null ? toState.name() : "NONE";
        String payloadHash = sha256(payloadJson != null ? payloadJson : "{}");

        List<Map<String, Object>> latest = jdbcTemplate.queryForList(
                "SELECT seq, entry_hash FROM remediation_ledger WHERE incident_id = ? ORDER BY seq DESC LIMIT 1",
                incidentId);

        long seq = 1L;
        String prevHash = "GENESIS";
        if (!latest.isEmpty()) {
            seq = ((Number) latest.get(0).get("seq")).longValue() + 1;
            prevHash = (String) latest.get(0).get("entry_hash");
        }

        String dataToHash = seq + "|" + incidentId + "|" + actionId + "|" + fromStr + "|" + toStr + "|" + actor + "|" + payloadHash + "|" + prevHash;
        String entryHash = sha256(dataToHash);

        jdbcTemplate.update(
                "INSERT INTO remediation_ledger (seq, action_id, incident_id, from_state, to_state, actor, payload_hash, prev_hash, entry_hash) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                seq, actionId, incidentId, fromStr, toStr, actor, payloadHash, prevHash, entryHash);

        log.info("Ledger entry appended: incident={} seq={} action={} {}->{} hash={}",
                incidentId, seq, actionId, fromStr, toStr, entryHash.substring(0, 12));

        return new LedgerEntry(seq, actionId, incidentId, fromStr, toStr, actor, payloadHash, prevHash, entryHash, "");
    }

    public List<LedgerEntry> getTimeline(String incidentId) {
        return jdbcTemplate.query(
                "SELECT seq, action_id, incident_id, from_state, to_state, actor, payload_hash, prev_hash, entry_hash, created_at " +
                "FROM remediation_ledger WHERE incident_id = ? ORDER BY seq ASC",
                (rs, rowNum) -> new LedgerEntry(
                        rs.getLong("seq"),
                        rs.getString("action_id"),
                        rs.getString("incident_id"),
                        rs.getString("from_state"),
                        rs.getString("to_state"),
                        rs.getString("actor"),
                        rs.getString("payload_hash"),
                        rs.getString("prev_hash"),
                        rs.getString("entry_hash"),
                        rs.getString("created_at")
                ),
                incidentId);
    }

    public boolean verifyChain(List<LedgerEntry> entries) {
        if (entries == null || entries.isEmpty()) return true;

        String expectedPrev = "GENESIS";
        for (LedgerEntry entry : entries) {
            if (!expectedPrev.equals(entry.prevHash())) {
                log.error("Ledger chain verification FAILED for incident {}: seq {} has prevHash {} but expected {}",
                        entry.incidentId(), entry.seq(), entry.prevHash(), expectedPrev);
                return false;
            }
            String dataToHash = entry.seq() + "|" + entry.incidentId() + "|" + entry.actionId() + "|" +
                    entry.fromState() + "|" + entry.toState() + "|" + entry.actor() + "|" + entry.payloadHash() + "|" + entry.prevHash();
            String recalculated = sha256(dataToHash);
            if (!recalculated.equalsIgnoreCase(entry.entryHash())) {
                log.error("Ledger hash tampering DETECTED for incident {}: seq {} stored hash {} != computed {}",
                        entry.incidentId(), entry.seq(), entry.entryHash(), recalculated);
                return false;
            }
            expectedPrev = entry.entryHash();
        }
        return true;
    }

    public boolean verifyChain(String incidentId) {
        return verifyChain(getTimeline(incidentId));
    }

    public static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
