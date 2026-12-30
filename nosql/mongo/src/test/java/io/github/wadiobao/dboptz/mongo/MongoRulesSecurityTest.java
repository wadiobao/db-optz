package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;

class MongoRulesSecurityTest {

    @Test
    void enforcesTenantIsolationAntiIdorAndInsertChecks() {
        TenantConfig tenantCfg = new TenantConfig(
                true, "tenantId", List.of("orders", "invoices"), List.of("public_*"),
                false, true, false, true, true, true);
        MongoConfig cfg = MongoConfig.defaults().withTenant(tenantCfg);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(cfg, Mode.ENFORCE, recorder);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // 1. Missing OptzTenantContext -> blocked fail-closed (requireTenantContext=true)
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                        Filters.eq("tenantId", "t1"), null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(ex -> {
                    MongoGuardViolationException m = (MongoGuardViolationException) ex;
                    assertThat(m.getEngine()).isEqualTo("mongodb");
                    assertThat(m.getRuleId()).isEqualTo("MONGO_GUARD_TENANT_ISOLATION");
                });

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // 2. Matching tenant -> allowed
            engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                    Filters.eq("tenantId", "t1"), null, 10, null, false, null), null);

            // 3. IDOR wrong tenant -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                            Filters.eq("tenantId", "t2"), null, 10, null, false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("IDOR");

            // 4. estimatedDocumentCount() -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeSimpleOp(MongoOperationKind.ESTIMATED_COUNT, "app", "orders"), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("estimatedDocumentCount");

            // 5. Cross-tenant unscoped $lookup into protected 'invoices' -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeAggregateOp("app", "orders", List.of(
                            Aggregates.match(Filters.eq("tenantId", "t1")),
                            new Document("$lookup", new Document("from", "invoices")
                                    .append("localField", "invoiceId")
                                    .append("foreignField", "_id")
                                    .append("as", "inv"))), false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("invoices");

            // 6. Scoped pipeline $lookup with leading tenant $match -> allowed
            engine.evaluate(analyzer.analyzeAggregateOp("app", "orders", List.of(
                    Aggregates.match(Filters.eq("tenantId", "t1")),
                    new Document("$lookup", new Document("from", "invoices")
                            .append("pipeline", List.of(Aggregates.match(Filters.eq("tenantId", "t1"))))
                            .append("as", "inv"))), false, null), null);

            // 7. Insert missing tenantId or mismatched tenantId -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeInsertOp(MongoOperationKind.INSERT_ONE, "app", "orders",
                            List.of(new Document("amount", 50)), null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                            .isEqualTo("MONGO_GUARD_TENANT_INSERT_REQUIRED"));

            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeInsertOp(MongoOperationKind.INSERT_MANY, "app", "orders",
                            List.of(new Document("tenantId", "t1"), new Document("tenantId", "t2")), null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("IDOR");

            // 8. Matching insert -> allowed
            engine.evaluate(analyzer.analyzeInsertOp(MongoOperationKind.INSERT_ONE, "app", "orders",
                    List.of(new Document("tenantId", "t1").append("amount", 50)), null), null);
        }
    }

    @Test
    void enforcesAiSandboxBoundsCollectionsDeniedFieldsAndReadOnly() {
        AiSandboxConfig aiCfg = new AiSandboxConfig(
                true, List.of("products", "orders"), List.of("audit_*"),
                List.of("passwordHash", "*_secret"), 50, 200, 4, 1);
        MongoConfig cfg = MongoConfig.defaults().withAiSandbox(aiCfg).withReadOnly(true);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(cfg, Mode.ENFORCE, recorder);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // Allowed bounded read on allowlisted collection
        engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "products",
                Filters.eq("category", "books"), new Document("name", 1), 20, 0, false, null), null);

        // Missing limit -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "products", Filters.eq("category", "books"),
                null, null, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("limit");

        // Non-allowlisted collection -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users", Filters.eq("id", 1),
                null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("non-allowlisted");

        // Denied field projection -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "products", Filters.eq("id", 1),
                new Document("api_secret", 1), 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("api_secret");

        // $documents fabrication -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "products", List.of(new Document("$documents", List.of(new Document("x", 1))), Aggregates.limit(5)),
                false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("$documents");

        // Write blocked by MONGO_GUARD_READ_ONLY
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeInsertOp(
                MongoOperationKind.INSERT_ONE, "app", "products", List.of(new Document("name", "a")), null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_READ_ONLY"));

        // Infrastructure ping command allowed even under read-only + AI sandbox
        engine.evaluate(analyzer.analyzeRunCommand("app", new Document("ping", 1), null), null);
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
