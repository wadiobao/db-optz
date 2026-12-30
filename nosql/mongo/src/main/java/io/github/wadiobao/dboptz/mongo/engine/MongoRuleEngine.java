package io.github.wadiobao.dboptz.mongo.engine;

import com.mongodb.client.ClientSession;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Core evaluation engine for {@code db-optz-mongo}, built directly on {@code db-optz-kernel}.
 *
 * <p>Applies the same fail-closed {@code GUARD} vs fail-open {@code LINT} guarantees as the SQL
 * engine: unparseable or overly complex BSON payloads ({@code ParseStatus != OK}) fail closed for
 * any active {@code ENFORCE} guard rule, {@link OptzBypass} emits unconditional
 * {@code ENGINE_BYPASS} audit events, and all findings tag {@code engine = "mongodb"}.
 *
 * @since 0.5.0
 */
public final class MongoRuleEngine {

    private final MongoConfig config;
    private final MongoRuleRegistry registry;
    private final MongoRule[] rulesArray;
    private final Mode[] staticModes;
    private final ModeResolver modeResolver;
    private final RuntimeControl runtimeControl;
    private final FindingPublisher publisher;
    private final EvaluationMetrics metrics;
    private final MongoOperationTracker tracker;
    private final MongoAsyncExplainAnalyzer explainAnalyzer;

    public MongoRuleEngine(
            MongoConfig config,
            MongoRuleRegistry registry,
            ModeResolver modeResolver,
            RuntimeControl runtimeControl,
            FindingPublisher publisher,
            EvaluationMetrics metrics,
            MongoOperationTracker tracker,
            MongoAsyncExplainAnalyzer explainAnalyzer) {
        this.config = config == null ? MongoConfig.defaults() : config;
        this.registry = Objects.requireNonNull(registry, "registry");
        this.modeResolver = Objects.requireNonNull(modeResolver, "modeResolver");
        this.runtimeControl = Objects.requireNonNull(runtimeControl, "runtimeControl");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.metrics = metrics == null ? EvaluationMetrics.NOOP : metrics;
        this.tracker = tracker;
        this.explainAnalyzer = explainAnalyzer;
        List<MongoRule> rules = this.registry.mongoRules();
        this.rulesArray = rules.toArray(MongoRule[]::new);
        this.staticModes = new Mode[this.rulesArray.length];
        for (int i = 0; i < this.rulesArray.length; i++) {
            this.staticModes[i] = this.modeResolver.modeOf(this.rulesArray[i]);
        }
    }

    /** Returns the immutable configuration of this engine. */
    public MongoConfig config() {
        return config;
    }

    /** Returns the optional async {@code QUERY_PLANNER} explain analyzer, or {@code null}. */
    public MongoAsyncExplainAnalyzer explainAnalyzer() {
        return explainAnalyzer;
    }

    /** Returns the optional N+1 operation tracker, or {@code null}. */
    public MongoOperationTracker tracker() {
        return tracker;
    }

    /**
     * Evaluates an analyzed {@link MongoOperationInfo} against all registered rules, throwing
     * {@link MongoGuardViolationException} if any {@code GUARD} rule blocks in {@code ENFORCE}
     * mode (when not in dry-run or suppressed via {@link OptzBypass}).
     */
    public void evaluate(MongoOperationInfo op, ClientSession session) {
        Objects.requireNonNull(op, "op");
        if (!runtimeControl.isEnabled()) {
            metrics.recordBypass("kill_switch");
            metrics.recordEvaluation(true);
            return;
        }

        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && bypass.suppressAll()) {
            metrics.recordBypass("all");
            publisher.publish(List.of(new Finding(
                    "ENGINE_BYPASS", Severity.WARN, Mode.OBSERVE, op.shapeFingerprint(),
                    "All db-optz MongoDB rules bypassed via OptzBypass: " + bypass.reason(),
                    null, null, Instant.now(), MongoGuardViolationException.ENGINE)));
            metrics.recordEvaluation(true);
            return;
        }

        if (!op.parsed()) {
            metrics.recordParseFailure(op.parseStatus());
            handleUnparsedOperation(op, bypass);
            metrics.recordEvaluation(true);
            return;
        }

        boolean dryRun = runtimeControl.isDryRun();
        boolean hasOverrides = runtimeControl.hasOverrides();
        MongoGuardViolationException blocking = null;

        for (int i = 0; i < rulesArray.length; i++) {
            MongoRule rule = rulesArray[i];
            Mode effectiveMode = hasOverrides
                    ? runtimeControl.effectiveMode(rule, modeResolver)
                    : staticModes[i];
            if (effectiveMode == Mode.OFF) {
                continue;
            }
            if (bypass != null && bypass.suppresses(rule.id())) {
                metrics.recordBypass("rule");
                publisher.publish(List.of(new Finding(
                        "ENGINE_BYPASS", Severity.WARN, effectiveMode, op.shapeFingerprint(),
                        "MongoDB rule " + rule.id() + " bypassed via OptzBypass: " + bypass.reason(),
                        null, null, Instant.now(), MongoGuardViolationException.ENGINE)));
                continue;
            }

            RuleResult result;
            try {
                result = rule.evaluate(new MongoRuleContext(op, effectiveMode));
            } catch (RuntimeException e) {
                if (rule.category() == RuleCategory.GUARD && effectiveMode == Mode.ENFORCE && !dryRun) {
                    metrics.recordEvaluation(false);
                    String msg = "Fail-closed guard error in " + rule.id();
                    publisher.publish(List.of(new Finding(
                            rule.id(), Severity.ERROR, effectiveMode, op.shapeFingerprint(),
                            msg, null, null, Instant.now(), MongoGuardViolationException.ENGINE)));
                    throw new MongoGuardViolationException(rule.id(), op.shapeFingerprint(), msg);
                }
                continue;
            }

            if (!(result instanceof RuleResult.Detected detected)) {
                continue;
            }

            Finding finding = new Finding(
                    rule.id(),
                    detected.severity(),
                    effectiveMode,
                    op.shapeFingerprint(),
                    detected.message(),
                    detected.suggestion(),
                    null,
                    Instant.now(),
                    MongoGuardViolationException.ENGINE);
            publisher.publish(List.of(finding));

            if (rule.category() == RuleCategory.GUARD && detected.blocking()
                    && effectiveMode == Mode.ENFORCE && !dryRun && blocking == null) {
                blocking = new MongoGuardViolationException(rule.id(), op.shapeFingerprint(), detected.message());
            }
        }

        if (blocking != null) {
            metrics.recordEvaluation(false);
            throw blocking;
        }

        if (tracker != null) {
            tracker.record(op, session);
        }
        metrics.recordEvaluation(true);
    }

    private void handleUnparsedOperation(MongoOperationInfo op, OptzBypass.Scope bypass) {
        boolean dryRun = runtimeControl.isDryRun();
        for (MongoRule rule : registry.mongoRules()) {
            if (rule.category() != RuleCategory.GUARD) {
                continue;
            }
            Mode effectiveMode = runtimeControl.effectiveMode(rule, modeResolver);
            if (effectiveMode != Mode.ENFORCE) {
                continue;
            }
            if (bypass != null && bypass.suppresses(rule.id())) {
                metrics.recordBypass("rule");
                publisher.publish(List.of(new Finding(
                        "ENGINE_BYPASS", Severity.WARN, effectiveMode, op.shapeFingerprint(),
                        "MongoDB rule " + rule.id() + " bypassed on unparsed op (" + op.parseStatus()
                                + ") via OptzBypass: " + bypass.reason(),
                        null, null, Instant.now(), MongoGuardViolationException.ENGINE)));
                continue;
            }
            String message = "Fail-closed block (" + op.parseStatus() + ") on MongoDB " + op.kind().name()
                    + (op.parseError() != null ? ": " + op.parseError() : "");
            publisher.publish(List.of(new Finding(
                    rule.id(), Severity.ERROR, effectiveMode, op.shapeFingerprint(),
                    message, "Simplify BSON nesting/structure or verify codec compatibility",
                    null, Instant.now(), MongoGuardViolationException.ENGINE)));
            if (!dryRun) {
                metrics.recordEvaluation(false);
                throw new MongoGuardViolationException(rule.id(), op.shapeFingerprint(), message);
            }
        }
    }
}
