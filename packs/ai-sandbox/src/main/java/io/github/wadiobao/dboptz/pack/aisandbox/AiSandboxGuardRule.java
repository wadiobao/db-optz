package io.github.wadiobao.dboptz.pack.aisandbox;

import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;

/**
 * Fail-closed sandbox guard for LLM-generated (Text-to-SQL) and untrusted BI queries.
 *
 * <p>Enforces four hard boundaries in one rule:
 * <ol>
 *   <li><b>Strict read-only:</b> blocks all mutations, DDL, session/transaction changes, row locks,
 *       opaque statements, and any function outside {@code ParserConfig.pureFunctions()} (such as
 *       {@code pg_sleep}, {@code pg_read_file}, {@code dblink}, {@code lo_import}).</li>
 *   <li><b>DoS function blocking:</b> blocks set-returning / memory-amplifying functions
 *       ({@code generate_series}, {@code unnest}, {@code repeat}, {@code lpad}, {@code rpad}) by
 *       default so LLMs cannot spin CPU or exhaust heap under {@code LIMIT 1}.</li>
 *   <li><b>System catalog protection:</b> blocks reads from {@code pg_catalog.*},
 *       {@code information_schema.*}, {@code pg_temp.*}, {@code pg_toast.*}, 3-part
 *       {@code <db>.information_schema.*}, and {@code pg_*} tables.</li>
 *   <li><b>Mandatory outer bounded row cap:</b> requires the <em>outermost</em> {@code SELECT} to
 *       have a static literal {@code LIMIT <= maxRows} (rejecting {@code LIMIT ALL},
 *       {@code LIMIT NULL}, {@code FETCH ... WITH TIES}, {@code FETCH ... PERCENT}, dynamic
 *       expressions, and subquery-only limits).</li>
 * </ol>
 *
 * @since 0.4.0
 */
public final class AiSandboxGuardRule implements SqlRule {

    public static final long DEFAULT_MAX_ROWS = 1_000L;

    private final long maxRows;
    private final boolean requireLimit;
    private final boolean allowParameterizedLimit;
    private final boolean forbidSystemCatalogs;
    private final boolean forbidAmplifyingFunctions;

    public AiSandboxGuardRule(
            long maxRows,
            boolean requireLimit,
            boolean allowParameterizedLimit,
            boolean forbidSystemCatalogs) {
        this(maxRows, requireLimit, allowParameterizedLimit, forbidSystemCatalogs, true);
    }

    public AiSandboxGuardRule(
            long maxRows,
            boolean requireLimit,
            boolean allowParameterizedLimit,
            boolean forbidSystemCatalogs,
            boolean forbidAmplifyingFunctions) {
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive");
        }
        this.maxRows = maxRows;
        this.requireLimit = requireLimit;
        this.allowParameterizedLimit = allowParameterizedLimit;
        this.forbidSystemCatalogs = forbidSystemCatalogs;
        this.forbidAmplifyingFunctions = forbidAmplifyingFunctions;
    }

    public static AiSandboxGuardRule defaults() {
        return new AiSandboxGuardRule(DEFAULT_MAX_ROWS, true, false, true, true);
    }

    @Override
    public String id() {
        return "GUARD_AI_SANDBOX";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 25;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        if (context.info().statements().size() != 1) {
            return RuleResult.block(
                    "AI sandbox allows exactly one statement per execution",
                    "Submit a single read-only SELECT statement");
        }
        StatementInfo stmt = context.info().statements().get(0);
        if (stmt.kind() != StatementKind.SELECT || !stmt.effects().readOnly()) {
            String unresolved = stmt.effects().unresolved().isEmpty()
                    ? ""
                    : " (disallowed/unverified function: " + stmt.effects().unresolved().iterator().next() + ")";
            return RuleResult.block(
                    "AI sandbox permits only pure read-only SELECT statements" + unresolved,
                    "Remove writes, DDL, session commands, and non-pure functions");
        }

        if (forbidSystemCatalogs) {
            for (String rawTable : stmt.tables()) {
                if (isSystemCatalog(rawTable, context.dialect())) {
                    return RuleResult.block(
                            "AI sandbox forbids querying system catalog table",
                            "Query only approved application tables");
                }
            }
        }

        QueryComplexity complexity = stmt.complexity();
        if (complexity.hasRowLock()) {
            return RuleResult.block(
                    "AI sandbox forbids row-locking clauses (FOR UPDATE / FOR SHARE)",
                    "Remove row locks from read-only AI queries");
        }
        if (forbidAmplifyingFunctions && complexity.hasAmplifyingFunction()) {
            return RuleResult.block(
                    "AI sandbox forbids set-returning or memory-amplifying functions (generate_series, repeat, lpad, rpad, unnest)",
                    "Query bounded application tables directly without row/memory amplification functions");
        }
        if (requireLimit) {
            if (!stmt.hasLimit()) {
                return RuleResult.block(
                        "AI sandbox requires an explicit outer LIMIT <= " + maxRows,
                        "Append LIMIT " + Math.min(maxRows, 100) + " to bound result size");
            }
            if (complexity.hasUnboundedOrDynamicLimit()) {
                return RuleResult.block(
                        "AI sandbox forbids LIMIT ALL, LIMIT NULL, WITH TIES, PERCENT, or dynamic LIMIT expressions",
                        "Use a static literal LIMIT <= " + maxRows);
            }
            Long outerLimit = complexity.outerLimit();
            if (outerLimit != null) {
                if (outerLimit > maxRows) {
                    return RuleResult.block(
                            "LIMIT " + outerLimit + " exceeds AI sandbox cap of " + maxRows + " rows",
                            "Reduce LIMIT to at most " + maxRows);
                }
            } else if (complexity.outerHasParameterizedLimit()) {
                if (!allowParameterizedLimit) {
                    return RuleResult.block(
                            "AI sandbox requires a literal LIMIT <= " + maxRows + " rather than an unbounded parameter",
                            "Use a literal LIMIT <= " + maxRows + " or enable allow-parameterized-limit");
                }
            } else {
                return RuleResult.block(
                        "AI sandbox requires a static literal outer LIMIT <= " + maxRows,
                        "Replace outer LIMIT with a literal integer <= " + maxRows);
            }
        }
        return RuleResult.pass();
    }

    /**
     * Checks 1-part, 2-part ({@code schema.table}), and 3-part ({@code catalog.schema.table})
     * references against dialect system schemas and table prefixes (plus fail-closed baseline
     * catalogs across major SQL engines).
     */
    private static boolean isSystemCatalog(String rawTable, io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect dialect) {
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        int lastDot = norm.lastIndexOf('.');
        String bare = lastDot >= 0 && lastDot < norm.length() - 1 ? norm.substring(lastDot + 1) : norm;
        if (bare.startsWith("pg_")) {
            return true;
        }
        for (String prefix : dialect.systemCatalogTablePrefixes()) {
            if (bare.startsWith(prefix)) {
                return true;
            }
        }
        if (lastDot > 0) {
            int prevDot = norm.lastIndexOf('.', lastDot - 1);
            String schema = prevDot >= 0 ? norm.substring(prevDot + 1, lastDot) : norm.substring(0, lastDot);
            return "pg_catalog".equals(schema)
                    || "information_schema".equals(schema)
                    || schema.startsWith("pg_")
                    || dialect.systemCatalogSchemas().contains(schema);
        }
        return false;
    }
}
