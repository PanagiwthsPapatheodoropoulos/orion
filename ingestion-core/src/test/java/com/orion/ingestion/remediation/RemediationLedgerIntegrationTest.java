package com.orion.ingestion.remediation;

import com.orion.ingestion.remediation.enums.RemediationState;
import com.orion.ingestion.remediation.service.RemediationLedger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@Transactional
class RemediationLedgerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void pgProperties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
        r.add("spring.flyway.url", pg::getJdbcUrl);
        r.add("spring.flyway.user", pg::getUsername);
        r.add("spring.flyway.password", pg::getPassword);
        // the ledger table and its triggers exist only in the migrations: run them, and validate like production does
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired
    private RemediationLedger ledger;

    @Test
    @DisplayName("Ledger appends entries with strictly sequential numbering and valid SHA-256 chain")
    void hashChainIntegrity() {
        String incidentId = "inc-test-ledger-01";

        var e1 = ledger.recordTransition(incidentId, "act-1", null, RemediationState.PROPOSED, "rca", "{}");
        assertThat(e1.seq()).isEqualTo(1L);
        assertThat(e1.prevHash()).isEqualTo("GENESIS");

        var e2 = ledger.recordTransition(incidentId, "act-1", RemediationState.PROPOSED, RemediationState.APPROVED, "operator", "{}");
        assertThat(e2.seq()).isEqualTo(2L);
        assertThat(e2.prevHash()).isEqualTo(e1.entryHash());

        boolean valid = ledger.verifyChain(ledger.getTimeline(incidentId));
        assertThat(valid).isTrue();
    }
}
