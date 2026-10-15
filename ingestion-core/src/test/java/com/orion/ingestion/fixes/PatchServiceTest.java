package com.orion.ingestion.fixes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PatchServiceTest {

    @Test
    @DisplayName("replaceOnce replaces a unique match")
    void replacesUniqueMatch() {
        assertThat(PatchService.replaceOnce("a\nb\nc", "b", "B", "x.java")).isEqualTo("a\nB\nc");
    }

    @Test
    @DisplayName("replaceOnce rejects ambiguous and missing text")
    void rejectsAmbiguousAndMissing() {
        assertThatThrownBy(() -> PatchService.replaceOnce("a\na", "a", "b", "x.java")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PatchService.replaceOnce("a", "zzz", "b", "x.java")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("only a single well-formed CREATE INDEX statement passes the DDL whitelist")
    void ddlWhitelist() {
        assertThat(PatchService.safeIndexName("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_orders_status ON orders (status);"))
                .contains("idx_orders_status");
        assertThat(PatchService.safeIndexName("CREATE INDEX idx ON orders (status); DROP TABLE orders;")).isEmpty();
        assertThat(PatchService.safeIndexName(null)).isEmpty();
    }

    @Test
    @DisplayName("paths cannot escape the project and secrets/VCS files are not editable")
    void pathSafety() {
        assertThatThrownBy(() -> PatchService.cleanRel("../../etc/passwd")).isInstanceOf(SecurityException.class);
        assertThat(PatchService.cleanRel("src\\main\\Foo.java")).isEqualTo("src/main/Foo.java");
        assertThat(SourceLocator.isEditable("src/Main.java")).isTrue();
        assertThat(SourceLocator.isEditable(".env")).isFalse();
        assertThat(SourceLocator.isEditable(".git/hooks/pre-commit.py")).isFalse();
        assertThat(SourceLocator.isEditable("README.md")).isFalse();
    }
}
