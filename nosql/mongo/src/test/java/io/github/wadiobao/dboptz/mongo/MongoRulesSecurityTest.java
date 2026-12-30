package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Core universal MongoDB rule tests (empty-filter writes, server-side JS, read-only, lints,
 * audited {@link OptzBypass}, dry-run, and {@link MongoRulePack} SPI plugin registration).
 *
 * <p>Domain pack rules ({@code MONGO_GUARD_TENANT_*} and {@code MONGO_GUARD_AI_SANDBOX}) are
 * tested in {@code db-optz-pack-saas} and {@code db-optz-pack-ai-sandbox}.
 */
class MongoRulesSecurityTest {

    @Test
    void enforcesCoreReadOnlyEmptyFilterAndServerJsGuardsAndAllowsPing() {
        MongoConfig cfg = MongoConfig.defaults().withReadOnly(true);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(cfg, Mode.ENFORCE, recorder);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // Allowed read
        engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "products",
                Filters.eq("category", "books"), new Document("name", 1), 20, 0, false, null), null);

        // Write blocked by MONGO_GUARD_READ_ONLY
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeInsertOp(
                MongoOperationKind.INSERT_ONE, "app", "products", List.of(new Document("name", "a")), null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_READ_ONLY"));

        // Server-side $where blocked by MONGO_GUARD_NO_SERVER_JS
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "products",
                new Document("$where", "this.price > 0"), null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_NO_SERVER_JS"));

        // Infrastructure ping command allowed even under read-only
        engine.evaluate(analyzer.analyzeRunCommand("app", new Document("ping", 1), null), null);
    }

    @Test
    void supportsPluggableMongoRulePackSpiAndExposesPackKnownRuleIds() {
        MongoRulePack customPack = new MongoRulePack() {
            @Override
            public String id() {
                return "custom-demo";
            }

            @Override
            public String displayName() {
                return "Custom Demo Mongo Pack";
            }

            @Override
            public List<MongoRule> createRules(MongoConfig mongoConfig, RulePackConfig packConfig) {
                return List.of(new MongoRule() {
                    @Override
                    public String id() {
                        return "MONGO_GUARD_CUSTOM_PLUGIN";
                    }

                    @Override
                    public RuleCategory category() {
                        return RuleCategory.GUARD;
                    }

                    @Override
                    public RuleResult evaluate(MongoRuleContext context) {
                        if ("forbidden_coll".equals(context.operation().collection())) {
                            return RuleResult.block("Blocked by custom MongoRulePack plugin", null);
                        }
                        return RuleResult.PASS;
                    }
                });
            }

            @Override
            public Set<String> knownRuleIds() {
                return Set.of("MONGO_GUARD_CUSTOM_PLUGIN");
            }
        };

        MongoConfig cfg = MongoConfig.defaults();
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(
                cfg, false, List.of(customPack), Map.of(), List.of());
        assertThat(registry.knownRuleIds()).contains("MONGO_GUARD_CUSTOM_PLUGIN");
        assertThat(registry.knownRuleIds()).doesNotContain("MONGO_GUARD_TENANT_ISOLATION", "MONGO_GUARD_AI_SANDBOX");

        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoRuleEngine engine = new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()),
                new RuntimeControl(true, false), publisher, EvaluationMetrics.NOOP, null, null);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "forbidden_coll",
                Filters.eq("k", 1), null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_CUSTOM_PLUGIN"));
    }

    @Test
    void emitsLintFindingsAndSupportsAuditedOptzBypassAndDryRun() {
        MongoConfig cfg = MongoConfig.defaults();
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        RuntimeControl rc = new RuntimeControl(true, false);
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoRuleEngine engine = new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()), rc, publisher, EvaluationMetrics.NOOP, null, null);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // Lint rules emit WARN findings with engine="mongodb" and never throw
        engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                new Document("name", new Document("$regex", "abc")), null, 10, 5000, false, null), null);
        assertThat(recorder.findings())
                .extracting(f -> f.engine() + ":" + f.ruleId())
                .contains("mongodb:MONGO_LINT_UNANCHORED_REGEX", "mongodb:MONGO_LINT_LARGE_SKIP");

        // Audited OptzBypass allows intentional drop with ENGINE_BYPASS audit trail
        OptzBypass.runUnchecked("maintenance-cleanup", () ->
                engine.evaluate(analyzer.analyzeSimpleOp(MongoOperationKind.DROP_COLLECTION, "app", "temp"), null));
        assertThat(recorder.findings()).anyMatch(f -> "ENGINE_BYPASS".equals(f.ruleId()) && "mongodb".equals(f.engine()));

        // Dry-run logs violation without throwing
        rc.setDryRun(true);
        engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.DELETE_MANY, "app", "orders",
                new Document(), null, null, null, false, null), null);
        assertThat(recorder.findings()).anyMatch(f -> "MONGO_GUARD_EMPTY_FILTER_WRITE".equals(f.ruleId()));
    }

    private static MongoRuleEngine createEngine(MongoConfig cfg, Mode mode, OptzFindingRecorder recorder) {
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        return new MongoRuleEngine(
                cfg, registry, new ModeResolver(mode, Map.of()), new RuntimeControl(true, false),
                publisher, EvaluationMetrics.NOOP, null, null);
    }
}
