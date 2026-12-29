package io.github.wadiobao.dboptz.sql.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.rule.guard.MultiStatementRule;
import io.github.wadiobao.dboptz.sql.rule.guard.WriteWithoutWhereRule;
import java.time.Clock;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EscapeHatchAndRuntimeControlTest {

    private static final class RecordingMetrics implements EvaluationMetrics {
        final Map<String, Integer> bypasses = new HashMap<>();
        final Map<ParseStatus, Integer> parseFailures = new EnumMap<>(ParseStatus.class);

        @Override
        public void recordEvaluation(boolean allowed) {
        }

        @Override
        public void recordParseFailure(ParseStatus status) {
            parseFailures.merge(status, 1, Integer::sum);
        }

        @Override
        public void recordBypass(String scope) {
            bypasses.merge(scope, 1, Integer::sum);
        }
    }

    @Test
    void runtimeKillSwitchAndDryRunToggleTakeEffectImmediately() {
        RuntimeControl control = new RuntimeControl(true, false);
        RecordingMetrics metrics = new RecordingMetrics();

        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new WriteWithoutWhereRule(), new MultiStatementRule(false))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                control,
                SchemaMetadata.EMPTY,
                metrics);

        // Initially enforced
        assertThat(engine.evaluate("DELETE FROM users").allowed()).isFalse();

        // Live toggle to dryRun -> allowed with ENGINE_DRY_RUN finding
        control.setDryRun(true);
        Outcome dry = engine.evaluate("DELETE FROM users");
        assertThat(dry.allowed()).isTrue();
        assertThat(dry.findings()).extracting(Finding::ruleId).contains("ENGINE_DRY_RUN");
        control.setDryRun(false);

        // Live per-rule override -> downgrade GUARD_WRITE_WITHOUT_WHERE to OBSERVE
        control.overrideRuleMode("GUARD_WRITE_WITHOUT_WHERE", Mode.OBSERVE);
        assertThat(engine.evaluate("DELETE FROM users").allowed()).isTrue();
        assertThat(engine.evaluate("SELECT 1; DROP TABLE users").allowed()).isFalse();
        control.clearModeOverrides();

        // Emergency global kill-switch -> bypasses everything immediately
        control.setEnabled(false);
        assertThat(engine.evaluate("SELECT 1; DROP TABLE users").allowed()).isTrue();
        assertThat(metrics.bypasses.getOrDefault("kill_switch", 0)).isEqualTo(1);
    }

    @Test
    void scopedProgrammaticBypassSupportsAllAndPerRuleSuppressionAndAudits() {
        RecordingMetrics metrics = new RecordingMetrics();
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new WriteWithoutWhereRule(), new MultiStatementRule(false))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                RuntimeControl.defaultControl(false),
                SchemaMetadata.EMPTY,
                metrics);

        // Suppress only GUARD_WRITE_WITHOUT_WHERE -> DELETE without WHERE allowed, multi-statement still blocked
        Outcome partial = OptzBypass.suppressRules(
                Set.of("GUARD_WRITE_WITHOUT_WHERE"),
                "TICKET-42: nightly temp table purge",
                () -> {
                    assertThat(engine.evaluate("SELECT 1; DROP TABLE t").allowed()).isFalse();
                    return engine.evaluate("DELETE FROM temp_cache");
                });
        assertThat(partial.allowed()).isTrue();
        assertThat(partial.findings())
                .extracting(Finding::ruleId)
                .contains("ENGINE_BYPASS");

        // Outside scope, guard is active again
        assertThat(engine.evaluate("DELETE FROM temp_cache").allowed()).isFalse();

        // Full unchecked bypass lets even unparseable PG syntax through and records ENGINE_BYPASS
        Outcome unchecked = OptzBypass.runUnchecked(
                "TICKET-99: PG exotic syntax",
                () -> engine.evaluate("SELEC ??? NOT PARSEABLE"));
        assertThat(unchecked.allowed()).isTrue();
        assertThat(unchecked.findings()).extracting(Finding::ruleId).containsExactly("ENGINE_BYPASS");
        assertThat(OptzBypass.current()).isNull();

        // Outside scope, unparseable SQL fails closed and increments parse failure metric
        assertThat(engine.evaluate("SELEC ??? NOT PARSEABLE").allowed()).isFalse();
        assertThat(metrics.parseFailures.getOrDefault(ParseStatus.FAILED, 0)).isEqualTo(1);
    }

    @Test
    void bypassRequiresNonBlankReason() {
        assertThatThrownBy(() -> OptzBypass.runUnchecked("   ", () -> {
        })).isInstanceOf(IllegalArgumentException.class);
    }
}
