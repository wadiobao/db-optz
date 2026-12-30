package io.github.wadiobao.dboptz.sql.engine;

import io.github.wadiobao.dboptz.kernel.api.*;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.sql.api.*;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.Reason;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs the registered rules against a SQL text and decides whether it may proceed.
 *
 * <h2>What each {@link Mode} does</h2>
 * <ul>
 *   <li>{@link Mode#OFF}: the rule is not run.</li>
 *   <li>{@link Mode#OBSERVE}: findings are recorded, without suggestions; nothing is blocked.</li>
 *   <li>{@link Mode#SUGGEST}: findings are recorded with suggestions; nothing is blocked.</li>
 *   <li>{@link Mode#ENFORCE}: as above, and a rule that asks for blocking blocks the statement.</li>
 * </ul>
 *
 * <h2>Fail-closed policy &amp; escape hatches</h2>
 * A statement that cannot be analysed is blocked when at least one {@link RuleCategory#GUARD} rule
 * runs in {@link Mode#ENFORCE}. Operators can temporarily bypass checks via:
 * <ul>
 *   <li>{@link RuntimeControl}: live global kill-switch, {@code dryRun} toggle, or per-rule mode
 *       overrides without restarting the JVM.</li>
 *   <li>{@link OptzBypass}: thread-scoped programmatic bypass for trusted code paths (always
 *       records an {@code ENGINE_BYPASS} audit finding).</li>
 * </ul>
 *
 * <p>Instances are thread-safe if the rules are.
 */
public final class RuleEngine {

    private static final String ENGINE = "engine";
    private static final int MAX_REASON_LENGTH = 120;

    private final SqlStatementParser parser;
    private final RuleRegistry registry;
    private final SqlRule[] rulesArray;
    private final Mode[] staticModes;
    private final ModeResolver modes;
    private final Clock clock;
    private final RuntimeControl runtimeControl;
    private final SchemaMetadata schemaMetadata;
    private final EvaluationMetrics evaluationMetrics;
    private final SqlDialect dialect;

    /** Creates an engine without database schema metadata. */
    public RuleEngine(SqlStatementParser parser, RuleRegistry registry, ModeResolver modes, Clock clock, boolean dryRun) {
        this(parser, registry, modes, clock, dryRun, SchemaMetadata.EMPTY, EvaluationMetrics.NOOP);
    }

    /** Creates an engine with optional database schema metadata for metadata-aware rules. */
    public RuleEngine(
            SqlStatementParser parser,
            RuleRegistry registry,
            ModeResolver modes,
            Clock clock,
            boolean dryRun,
            SchemaMetadata schemaMetadata) {
        this(parser, registry, modes, clock, dryRun, schemaMetadata, EvaluationMetrics.NOOP);
    }

    /** Creates an engine with optional schema metadata and evaluation metrics callback. */
    public RuleEngine(
            SqlStatementParser parser,
            RuleRegistry registry,
            ModeResolver modes,
            Clock clock,
            boolean dryRun,
            SchemaMetadata schemaMetadata,
            EvaluationMetrics evaluationMetrics) {
        this(parser, registry, modes, clock, RuntimeControl.defaultControl(dryRun), schemaMetadata, evaluationMetrics);
    }

    /**
     * Creates an engine with a shared {@link RuntimeControl} for live kill-switch and mode updates.
     *
     * @param parser            parses and caches SQL texts
     * @param registry          the rules to run
     * @param modes             base static mode resolver
     * @param clock             source of timestamps for findings
     * @param runtimeControl    live runtime kill-switch and mode override controller; never {@code null}
     * @param schemaMetadata    read-only schema metadata lookup; never {@code null}
     * @param evaluationMetrics optional evaluation metrics callback; {@code null} treated as no-op
     * @since 0.2.0
     */
    public RuleEngine(
            SqlStatementParser parser,
            RuleRegistry registry,
            ModeResolver modes,
            Clock clock,
            RuntimeControl runtimeControl,
            SchemaMetadata schemaMetadata,
            EvaluationMetrics evaluationMetrics) {
        this(parser, registry, modes, clock, runtimeControl, schemaMetadata, evaluationMetrics,
                SqlDialectLoader.defaultDialect());
    }

    /**
     * Creates an engine with an explicit {@link SqlDialect}, shared {@link RuntimeControl},
     * schema metadata, and evaluation metrics callback.
     *
     * @since 0.5.0
     */
    public RuleEngine(
            SqlStatementParser parser,
            RuleRegistry registry,
            ModeResolver modes,
            Clock clock,
            RuntimeControl runtimeControl,
            SchemaMetadata schemaMetadata,
            EvaluationMetrics evaluationMetrics,
            SqlDialect dialect) {
        this.parser = Objects.requireNonNull(parser, "parser");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.modes = Objects.requireNonNull(modes, "modes");
        List<SqlRule> ruleList = this.registry.rules();
        this.rulesArray = ruleList.toArray(new SqlRule[0]);
        this.staticModes = new Mode[this.rulesArray.length];
        for (int i = 0; i < this.rulesArray.length; i++) {
            this.staticModes[i] = this.modes.modeOf(this.rulesArray[i]);
        }
        this.clock = Objects.requireNonNull(clock, "clock");
        this.runtimeControl = Objects.requireNonNull(runtimeControl, "runtimeControl");
        this.schemaMetadata = Objects.requireNonNull(schemaMetadata, "schemaMetadata");
        this.evaluationMetrics = evaluationMetrics == null ? EvaluationMetrics.NOOP : evaluationMetrics;
        this.dialect = dialect == null ? SqlDialectLoader.defaultDialect() : dialect;
    }

    /** Returns the active {@link SqlDialect} used by this engine. */
    public SqlDialect dialect() {
        return dialect;
    }

    /** Returns the {@link RuntimeControl} governing this engine. */
    public RuntimeControl runtimeControl() {
        return runtimeControl;
    }

    /**
     * Parses or retrieves the cached {@link SqlStatementInfo} (including pre-computed fingerprint)
     * for {@code sql}. Used by {@code jdbc-proxy} to avoid duplicate parsing and hashing.
     *
     * @param sql SQL text; may be {@code null}
     * @return cached or freshly parsed statement summary
     * @since 0.3.0
     */
    public SqlStatementInfo parse(String sql) {
        return parser.parse(sql);
    }

    /**
     * Resolves the effective {@link Mode} for a lifecycle or proxy-level rule ID (such as
     * {@code LINT_N_PLUS_ONE} or {@code GUARD_LONG_TRANSACTION}), respecting runtime overrides
     * first, then static {@code sql-optz.rules.<id>} overrides, then {@code fallback}.
     *
     * @param ruleId   rule identifier; never {@code null}
     * @param fallback default mode when no explicit override exists; never {@code null}
     * @return effective mode
     * @since 0.3.0
     */
    public Mode effectiveModeFor(String ruleId, Mode fallback) {
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(fallback, "fallback");
        Mode runtimeOverride = runtimeControl.overrideFor(ruleId);
        if (runtimeOverride != null) {
            return runtimeOverride;
        }
        Map<String, Mode> configured = modes.configuredOverrides();
        if (!configured.isEmpty()) {
            Mode staticOverride = configured.get(ruleId);
            if (staticOverride != null) {
                return staticOverride;
            }
            if (!isAsciiUpper(ruleId)) {
                String upper = ruleId.toUpperCase(java.util.Locale.ROOT);
                Mode runtimeUpper = runtimeControl.overrideFor(upper);
                if (runtimeUpper != null) {
                    return runtimeUpper;
                }
                Mode staticUpper = configured.get(upper);
                if (staticUpper != null) {
                    return staticUpper;
                }
            }
        } else if (runtimeControl.hasOverrides() && !isAsciiUpper(ruleId)) {
            Mode runtimeUpper = runtimeControl.overrideFor(ruleId.toUpperCase(java.util.Locale.ROOT));
            if (runtimeUpper != null) {
                return runtimeUpper;
            }
        }
        return fallback;
    }

    private static boolean isAsciiUpper(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return false;
            }
        }
        return true;
    }

    /** Analyses a SQL text without bound parameter hints. */
    public Outcome evaluate(String sql) {
        return evaluate(sql, ParamHints.EMPTY);
    }

    /**
     * Analyses a SQL text together with optional literal-free parameter hints from a
     * {@link java.sql.PreparedStatement}. Never throws; an unexpected failure is handled by the
     * same fail-closed policy.
     */
    public Outcome evaluate(String sql, ParamHints paramHints) {
        if (!runtimeControl.isEnabled()) {
            safeRecordBypass("kill_switch");
            return new Outcome(List.of(), null);
        }

        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && bypass.suppressAll()) {
            String cachedId = (parser instanceof CachingSqlParser caching)
                    ? caching.cachedFingerprintIfPresent(sql)
                    : null;
            String id = cachedId != null ? cachedId : Fingerprints.hash(sql == null ? "" : sql);
            safeRecordBypass("all");
            safeRecordEvaluation(true);
            return new Outcome(List.of(bypassNotice(id, "all", bypass.reason())), null);
        }

        ParamHints hints = paramHints == null ? ParamHints.EMPTY : paramHints;
        Outcome outcome;
        try {
            SqlStatementInfo info = parser.parse(sql);
            String id = info.fingerprint() != null
                    ? info.fingerprint()
                    : Fingerprints.hash(sql == null ? "" : sql);
            outcome = doEvaluate(info, id, hints, bypass);
        } catch (RuntimeException e) {
            String id = Fingerprints.hash(sql == null ? "" : sql);
            outcome = failure(new ArrayList<>(2), id, "internal error while analysing the statement");
        }
        safeRecordEvaluation(outcome.allowed());
        return outcome;
    }

    private Outcome doEvaluate(
            SqlStatementInfo info,
            String id,
            ParamHints paramHints,
            OptzBypass.Scope bypass) {

        if (!analysable(info)) {
            safeRecordParseFailure(info.parsed() ? ParseStatus.FAILED : info.status());
            return unanalysable(info, id, bypass, new ArrayList<>(2));
        }

        // Lazily allocated so clean queries (99%+ of traffic) allocate zero ArrayList instances.
        List<Finding> findings = null;
        SchemaMetadata evalSchema = schemaMetadata == SchemaMetadata.EMPTY
                ? SchemaMetadata.EMPTY
                : new PerQueryMemoizingSchema(schemaMetadata);
        RuleContext context = new RuleContext(info, id, evalSchema, paramHints, dialect);
        boolean hasRuntimeOverrides = runtimeControl.hasOverrides();
        for (int i = 0; i < rulesArray.length; i++) {
            SqlRule rule = rulesArray[i];
            if (bypass != null && bypass.suppresses(rule.id())) {
                safeRecordBypass("rule");
                if (findings == null) {
                    findings = new ArrayList<>(4);
                }
                findings.add(bypassNotice(id, rule.id(), bypass.reason()));
                continue;
            }
            Mode mode = resolveRuleMode(i, rule, hasRuntimeOverrides);
            if (mode == Mode.OFF) {
                continue;
            }

            RuleResult result;
            try {
                result = Objects.requireNonNull(rule.detect(context), "rule returned null");
            } catch (RuntimeException e) {
                if (findings == null) {
                    findings = new ArrayList<>(4);
                }
                if (mode == Mode.ENFORCE && rule.category() == RuleCategory.GUARD) {
                    findings.add(finding(rule.id(), Severity.ERROR, mode, id, "rule failed while analysing", null));
                    return blocked(findings, rule.id(), Reason.ANALYSIS_ERROR, id,
                            "Statement blocked: a security rule failed while analysing it", info);
                }
                findings.add(finding(rule.id(), Severity.WARN, mode, id, "rule failed to evaluate", null));
                continue;
            }

            if (result instanceof RuleResult.Detected detected) {
                if (findings == null) {
                    findings = new ArrayList<>(4);
                }
                String suggestion = mode == Mode.OBSERVE ? null : detected.suggestion();
                findings.add(finding(rule.id(), detected.severity(), mode, id, detected.message(), suggestion));

                if (detected.blocking() && mode == Mode.ENFORCE) {
                    if (runtimeControl.isDryRun()) {
                        findings.add(dryRunNotice(rule.id(), id));
                    } else {
                        return blocked(findings, rule.id(), Reason.RULE_VIOLATION, id,
                                "Statement blocked by rule " + rule.id() + ": " + detected.message(), info);
                    }
                }
            }
        }
        return new Outcome(findings == null ? List.of() : findings, null, info);
    }

    private static boolean analysable(SqlStatementInfo info) {
        if (!info.parsed()) {
            return false;
        }
        List<StatementInfo> stmts = info.statements();
        for (int i = 0; i < stmts.size(); i++) {
            if (stmts.get(i).kind() == StatementKind.UNKNOWN) {
                return false;
            }
        }
        return true;
    }

    private Outcome unanalysable(
            SqlStatementInfo info,
            String id,
            OptzBypass.Scope bypass,
            List<Finding> findings) {
        String why = info.parsed()
                ? "contains a statement that could not be interpreted"
                : "could not be parsed (" + info.status() + ")";

        SqlRule enforcingGuard = null;
        boolean suppressedGuard = false;
        for (SqlRule r : registry.rules()) {
            if (r.category() == RuleCategory.GUARD && runtimeControl.effectiveMode(r, modes) == Mode.ENFORCE) {
                if (bypass != null && bypass.suppresses(r.id())) {
                    suppressedGuard = true;
                } else {
                    enforcingGuard = r;
                    break;
                }
            }
        }

        if (enforcingGuard != null) {
            findings.add(finding(enforcingGuard.id(), Severity.ERROR, Mode.ENFORCE, id, "statement " + why, null));
            return blocked(findings, enforcingGuard.id(), Reason.UNPARSEABLE, id,
                    "Statement blocked: it could not be analysed (" + info.status() + ")", info);
        }
        if (suppressedGuard && bypass != null) {
            safeRecordBypass("rule");
            findings.add(bypassNotice(id, "unanalysable", bypass.reason()));
        }
        findings.add(finding("ENGINE_UNANALYSABLE", Severity.WARN, Mode.OBSERVE, id,
                "statement " + why + "; rules were skipped", null));
        return new Outcome(findings, null, info);
    }

    private Outcome failure(List<Finding> findings, String id, String message) {
        boolean enforcesGuard = registry.rules().stream()
                .anyMatch(r -> r.category() == RuleCategory.GUARD
                        && runtimeControl.effectiveMode(r, modes) == Mode.ENFORCE);
        if (enforcesGuard) {
            findings.add(finding(ENGINE, Severity.ERROR, Mode.ENFORCE, id, message, null));
            return blocked(findings, ENGINE, Reason.ANALYSIS_ERROR, id, "Statement blocked: " + message, null);
        }
        findings.add(finding(ENGINE, Severity.WARN, Mode.OBSERVE, id, message, null));
        return new Outcome(findings, null);
    }

    private Outcome blocked(
            List<Finding> findings,
            String ruleId,
            Reason reason,
            String id,
            String message,
            SqlStatementInfo info) {
        if (runtimeControl.isDryRun()) {
            findings.add(dryRunNotice(ruleId, id));
            return new Outcome(findings, null, info);
        }
        return new Outcome(findings, new SqlGuardViolationException(ruleId, reason, id, dialect.id(), message), info);
    }

    private Finding dryRunNotice(String ruleId, String id) {
        return finding("ENGINE_DRY_RUN", Severity.WARN, Mode.OBSERVE, id,
                "dry run: the statement would have been blocked (" + ruleId + ")", null);
    }

    private Finding bypassNotice(String id, String scope, String reason) {
        String cleaned = sanitizeControlChars(reason);
        String safeReason = cleaned.length() > MAX_REASON_LENGTH
                ? cleaned.substring(0, MAX_REASON_LENGTH) + "..."
                : cleaned;
        return finding("ENGINE_BYPASS", Severity.WARN, Mode.OBSERVE, id,
                "bypassed (" + scope + "): " + safeReason, null);
    }

    private Mode resolveRuleMode(int index, SqlRule rule, boolean hasRuntimeOverrides) {
        if (!hasRuntimeOverrides) {
            return staticModes[index];
        }
        Mode override = runtimeControl.overrideFor(rule.id());
        if (override != null) {
            return override;
        }
        return staticModes[index];
    }

    /**
     * Lightweight single-query memoizing wrapper around {@link SchemaMetadata} so multiple rules
     * evaluating the same statement resolve each table at most once without changing {@link RuleContext}.
     */
    private static final class PerQueryMemoizingSchema implements SchemaMetadata {

        private final SchemaMetadata delegate;
        private java.util.HashMap<String, java.util.Optional<io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata>> cache;

        PerQueryMemoizingSchema(SchemaMetadata delegate) {
            this.delegate = delegate;
        }

        @Override
        public java.util.Optional<io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata> findTable(
                String schema, String tableName) {
            if (tableName == null) {
                return java.util.Optional.empty();
            }
            String key = schema == null ? tableName : schema + '\u0000' + tableName;
            if (cache == null) {
                cache = new java.util.HashMap<>(4);
            } else {
                java.util.Optional<io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata> hit = cache.get(key);
                if (hit != null) {
                    return hit;
                }
            }
            java.util.Optional<io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata> loaded =
                    delegate.findTable(schema, tableName);
            cache.put(key, loaded);
            return loaded;
        }
    }

    private static String sanitizeControlChars(String text) {
        int len = text.length();
        int firstUnsafe = -1;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                firstUnsafe = i;
                break;
            }
        }
        if (firstUnsafe < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(len);
        out.append(text, 0, firstUnsafe);
        for (int i = firstUnsafe; i < len; i++) {
            char c = text.charAt(i);
            out.append((Character.isISOControl(c) || c == '\u2028' || c == '\u2029') ? ' ' : c);
        }
        return out.toString();
    }

    private Finding finding(String ruleId, Severity severity, Mode mode, String id, String message, String suggestion) {
        return new Finding(ruleId, severity, mode, id, message, suggestion, null, Instant.now(clock), dialect.id());
    }

    private void safeRecordEvaluation(boolean allowed) {
        try {
            evaluationMetrics.recordEvaluation(allowed);
        } catch (RuntimeException ignored) {
        }
    }

    private void safeRecordParseFailure(ParseStatus status) {
        try {
            evaluationMetrics.recordParseFailure(status);
        } catch (RuntimeException ignored) {
        }
    }

    private void safeRecordBypass(String scope) {
        try {
            evaluationMetrics.recordBypass(scope);
        } catch (RuntimeException ignored) {
        }
    }
}
