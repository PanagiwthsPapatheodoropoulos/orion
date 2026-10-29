package com.orion.ingestion.findings.analysis;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NormalizersUrlTest {
    @Test
    void keepsSortedQueryNamesButNeverValues() {
        assertThat(Normalizers.url("https://x.io/api/items/42?op=B&a=1")).isEqualTo("/api/items/{id}?a&op");
        assertThat(Normalizers.url("/api?op=<v>")).isEqualTo("/api?op");
        assertThat(Normalizers.url("/api?<redacted>")).isEqualTo("/api");
    }
}
