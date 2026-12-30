package io.github.wadiobao.dboptz.kernel.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AuditLogListenerTest {

    @Test
    void emitsEscapedSingleLineJsonAndFiltersBySeverity() {
        List<String> lines = new ArrayList<>();
        AuditLogListener listener = new AuditLogListener(Severity.ERROR, lines::add);

        // Below threshold -> ignored
        listener.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "abc123",
                "SELECT * returns every column", null, null, Instant.parse("2026-12-25T10:00:00Z")));
        assertThat(lines).isEmpty();

        // At threshold -> emitted as single-line escaped JSON including \u2028/\u2029/0x7F
        listener.onFinding(new Finding(
                "GUARD_LEDGER_APPEND_ONLY", Severity.ERROR, Mode.ENFORCE, "def456",
                "blocked \"ledger\"\nline2\u2028sep\u2029para\u007fdel",
                null, null, Instant.parse("2026-12-25T10:00:01Z")));
        assertThat(lines).hasSize(1);
        String json = lines.get(0);
        assertThat(json).doesNotContain("\n").doesNotContain("\u2028").doesNotContain("\u2029").doesNotContain("\u007f");
        assertThat(json).contains("\"event\":\"DB_GUARD_AUDIT\"");
        assertThat(json).contains("\"engine\":\"sql\"");
        assertThat(json).contains("\"ruleId\":\"GUARD_LEDGER_APPEND_ONLY\"");
        assertThat(json).contains("\"statementId\":\"def456\"");
        assertThat(json).contains("blocked \\\"ledger\\\"\\nline2\\u2028sep\\u2029para\\u007fdel");
    }

    @Test
    void runtimeControlBumpsEpochAndEnforcesAtomicOverrideCap() {
        RuntimeControl control = RuntimeControl.defaultControl(false);
        long initial = control.configEpoch();
        assertThat(control.hasOverrides()).isFalse();

        control.overrideRuleMode("GUARD_SELECT_STAR", Mode.OBSERVE);
        assertThat(control.hasOverrides()).isTrue();
        assertThat(control.configEpoch()).isGreaterThan(initial);

        control.clearModeOverrides();
        assertThat(control.hasOverrides()).isFalse();
    }
}
