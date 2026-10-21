package com.orion.ingestion.remediation;

import com.orion.ingestion.remediation.service.RemediationAllowlist;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemediationAllowlistTest {

    private static RemediationAllowlist of(String raw, boolean flag, String... profiles) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        return new RemediationAllowlist(raw, flag, env);
    }

    @Test
    void emptyListPermitsNothing() {
        assertThat(of("", false).permits("web")).isFalse();
        assertThatThrownBy(() -> of("", false).require("web")).isInstanceOf(SecurityException.class);
    }

    @Test
    void allowAllIsHonouredOnlyInDev() {
        assertThat(of("", true, "dev").permits("web")).isTrue();
        assertThat(of("", true, "production").permits("web")).isFalse();
    }

    @Test
    void aConfiguredListAlwaysWins() {
        var a = of("web, api", true, "dev");
        assertThat(a.permits("web")).isTrue();
        assertThat(a.permits("db")).isFalse();
    }
}
