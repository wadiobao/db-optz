package io.github.wadiobao.sqloptz.junit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AssertSqlOptzCleanTest {

    private SqlOptzFindingRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new SqlOptzFindingRecorder();
        SqlOptzFindingRecorder.setActive(recorder);
    }

    @AfterEach
    void tearDown() {
        SqlOptzFindingRecorder.setActive(null);
    }

    @Test
    @AssertSqlOptzClean
    void passesWhenNoWarnOrErrorFindingsEmitted() {
        // INFO finding is allowed by default (failAtOrAbove = WARN)
        recorder.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "abc123",
                "SELECT * detected", "Specify columns", null, Instant.now()));
    }

    @Test
    @AssertSqlOptzClean(ignoreRules = {"LINT_LARGE_OFFSET"})
    void respectsIgnoredRules() {
        recorder.onFinding(new Finding(
                "LINT_LARGE_OFFSET", Severity.WARN, Mode.SUGGEST, "def456",
                "OFFSET too large", "Use keyset", null, Instant.now()));
    }

    @Test
    void recorderFailsWithFormattedSummaryOnViolationsAndNPlusOne() {
        recorder.onFinding(new Finding(
                "LINT_N_PLUS_ONE", Severity.WARN, Mode.SUGGEST, "999aaa",
                "N+1 query pattern detected", "Use JOIN FETCH", null, Instant.now()));

        assertThatThrownBy(() -> recorder.assertClean(Severity.ERROR, Set.of(), Set.of(), false))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("LINT_N_PLUS_ONE")
                .hasMessageContaining("JOIN FETCH");

        // Explicit failOnRules catches INFO rules too
        recorder.clear();
        recorder.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "111bbb",
                "SELECT * detected", "Specify columns", null, Instant.now()));

        assertThatThrownBy(() -> recorder.assertClean(Severity.WARN, Set.of("LINT_SELECT_STAR"), Set.of(), true))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("LINT_SELECT_STAR");
    }
}
