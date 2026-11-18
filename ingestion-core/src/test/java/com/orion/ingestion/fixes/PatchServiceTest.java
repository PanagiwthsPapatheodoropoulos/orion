package com.orion.ingestion.fixes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
        assertThat(SourceLocator.isEditable("pom.xml")).isTrue();
        assertThat(SourceLocator.isEditable("package.json")).isTrue();
        assertThat(SourceLocator.isEditable("services/api/requirements-dev.txt")).isTrue();
        assertThat(SourceLocator.isEditable("package-lock.json")).isFalse();
        assertThat(SourceLocator.isEditable(".env")).isFalse();
        assertThat(SourceLocator.isEditable(".git/hooks/pre-commit.py")).isFalse();
        assertThat(SourceLocator.isEditable("README.md")).isFalse();
    }

    @Test
    @DisplayName("inline credentials are redacted instead of blocking whole files, and deterministic check mirrors index DDL")
    void redactsInlineCredentialsAndChecksDeterministicSupport() {
        String raw = "api_key = \"super_secret_token_123\"\nrouter.get('/daily-briefing')\n";
        String redacted = PatchService.redactInlineSecrets(raw);
        assertThat(redacted).isEqualTo("api_key = \"<REDACTED>\"\nrouter.get('/daily-briefing')\n");
        assertThat(PatchService.redactInlineSecrets("return {'ok': True}")).isEqualTo("return {'ok': True}");

        assertThat(PatchService.hasDeterministicPatch(Map.of("indexDdl", "CREATE INDEX idx_a_b ON a (b);"))).isTrue();
        assertThat(PatchService.hasDeterministicPatch(Map.of("kind", "http", "repeats", 6))).isFalse();
    }
}
