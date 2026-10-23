package com.orion.ingestion.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecretScrubberTest {
    @Test
    void redactsTokensBearerUrlCredsAndJsonSecrets() {
        String s = SecretScrubber.redact("Authorization: Bearer abcdefgh12345678 postgres://u:pw123456@db/x "
                + "\"api_key\": \"sk-ant-abcdefghijklmnopqrstuvwx\" ghp_abcdefghijklmnopqrstuvwxyz0123456789");
        assertThat(s).doesNotContain("abcdefgh12345678", "pw123456", "sk-ant-abcdef", "ghp_abcdef");
        assertThat(SecretScrubber.redact("jane@example.com")).isEqualTo("jane@example.com");
    }
}
