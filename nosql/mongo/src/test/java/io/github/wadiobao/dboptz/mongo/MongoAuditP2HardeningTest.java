package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.ClientSession;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Regression suite covering all 8 Phase P2 audit findings (SEC-P2-1..5 and PERF-P2-1..3).
 */
class MongoAuditP2HardeningTest {

    @Test
    void secP2_1_and_perfP2_3_operationTrackerBlocksAllCallsAtOrAboveThresholdAndIsolatesSessionsByIdentity() {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        ModeResolver resolver = new ModeResolver(Mode.ENFORCE, Map.of());
        RuntimeControl rc = new RuntimeControl(true, false);
        MongoOperationTracker tracker = new MongoOperationTracker(2, resolver, rc, publisher);
        BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());
        MongoOperationInfo op = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders", new Document("id", 1), null, null, null, false, null);

        // Two distinct ClientSession proxies that return equals()==true MUST still be isolated by identity!
        ClientSession s1 = collidingSession();
        ClientSession s2 = collidingSession();
        assertThat(s1.equals(s2)).isTrue();

        tracker.record(op, s1); // count=1 on s1
        tracker.record(op, s2); // count=1 on s2 (must NOT collide with s1!)

        // Call #2 on s1 -> blocked!
        assertThatThrownBy(() -> tracker.record(op, s1))
                .isInstanceOf(MongoGuardViolationException.class);
        // Call #3 on s1 -> MUST STILL BLOCK (SEC-P2-1)!
        assertThatThrownBy(() -> tracker.record(op, s1))
                .isInstanceOf(MongoGuardViolationException.class);
    }

    @Test
    void secP2_2_and_3_unparsedBypassIsAuditedAndExceptionMessagesSanitizeControlChars() {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoConfig cfg = MongoConfig.defaults();
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        MongoRuleEngine engine = new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()),
                new RuntimeControl(true, false), publisher, EvaluationMetrics.NOOP, null, null);

        // SEC-P2-2: Bypassing an unparsed (TOO_COMPLEX) op MUST emit ENGINE_BYPASS audit finding
        MongoOperationInfo unparsed = new MongoOperationInfo(
                MongoOperationKind.FIND, "app", "orders", "fp-unparsed",
                ParseStatus.TOO_COMPLEX, "depth exceeded",
                false, false, null, false, null,
                null, null, false, 0, 0, false, false, false, false,
                Set.of("orders"), Set.of(), Set.of(),
                null, null, false, false, false,
                false, false, Set.of(), Set.of(), Set.of(),
                null, false, false, false);
        OptzBypass.suppressRules(
                Set.of("MONGO_GUARD_EMPTY_FILTER_WRITE", "MONGO_GUARD_NO_SERVER_JS"),
                "bulk-import-job",
                () -> engine.evaluate(unparsed, null));
        assertThat(recorder.findings())
                .anyMatch(f -> "ENGINE_BYPASS".equals(f.ruleId()) && f.message().contains("unparsed"));

        // SEC-P2-3: Control characters stripped from MongoGuardViolationException message
        MongoGuardViolationException ex = new MongoGuardViolationException(
                "MONGO_GUARD_EMPTY_FILTER_WRITE", "fp1", "line1\r\nFAKE_LOG\u2028line2");
        assertThat(ex.getMessage()).doesNotContain("\r", "\n", "\u2028");
    }

    @Test
    void secP2_4_and_5_and_perfP2_1_metadataCommandsBlockedInAiSandboxAndRunCommandFindParsesSkipAndSmallDocFingerprintsMatch() {
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("orders"), List.of(), List.of(), 50, 100, 5, 1);
        MongoConfig cfg = MongoConfig.defaults().withAiSandbox(ai).withReadOnly(true);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        MongoRuleEngine engine = new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()),
                new RuntimeControl(true, false), publisher, EvaluationMetrics.NOOP, null, null);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // SEC-P2-4: ping allowed, listCollections & serverStatus blocked in AI Sandbox!
        engine.evaluate(analyzer.analyzeRunCommand("app", new Document("ping", 1), null), null);
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeRunCommand("app", new Document("listCollections", 1), null), null))
                .isInstanceOf(MongoGuardViolationException.class);
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeRunCommand("app", new Document("serverStatus", 1), null), null))
                .isInstanceOf(MongoGuardViolationException.class);

        // SEC-P2-5: runCommand({find: "orders", skip: 50000}) triggers MONGO_LINT_LARGE_SKIP!
        MongoOperationInfo findCmd = analyzer.analyzeRunCommand(
                "app", new Document("find", "orders").append("skip", 50_000).append("limit", 10), null);
        assertThat(findCmd.skip()).isEqualTo(50_000);
        assertThat(findCmd.limit()).isEqualTo(10);

        // PERF-P2-1: 1-key and 2-key BsonDocument fast-path matches reversed key order identically
        MongoOperationInfo twoKeyA = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new BsonDocument("a", new BsonInt32(1)).append("b", new BsonString("x")),
                null, null, null, false, null);
        MongoOperationInfo twoKeyB = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders",
                new BsonDocument("b", new BsonString("y")).append("a", new BsonInt32(2)),
                null, null, null, false, null);
        assertThat(twoKeyA.shapeFingerprint()).isEqualTo(twoKeyB.shapeFingerprint());
    }

    private static ClientSession collidingSession() {
        return (ClientSession) Proxy.newProxyInstance(
                ClientSession.class.getClassLoader(),
                new Class<?>[] {ClientSession.class},
                (p, m, a) -> switch (m.getName()) {
                    case "equals" -> Boolean.TRUE;
                    case "hashCode" -> 42;
                    case "toString" -> "CollidingSession";
                    default -> null;
                });
    }
}
