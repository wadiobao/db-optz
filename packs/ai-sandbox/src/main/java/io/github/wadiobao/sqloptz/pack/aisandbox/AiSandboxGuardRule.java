package io.github.wadiobao.sqloptz.pack.aisandbox;

import io.github.wadiobao.sqloptz.api.QueryComplexity;
import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.rule.guard.TableColumnAllowlistRule;
import java.util.Locale;

/**
 * Fail-closed sandbox guard for LLM-generated (Text-to-SQL) and untrusted BI queries.
 *
 * <p>Enforces three hard boundaries in one rule:
 * <ol>
 *   <li><b>Strict read-only:</b> blocks all mutations, DDL, session/transaction changes, opaque
 *       statements, and any function outside {@code ParserConfig.pureFunctions()} (such as
 *       {@code pg_sleep}, {@code pg_read_file}, {@code dblink}, {@code lo_import}).</li>
 *   <li><b>System catalog protection:</b> optionally blocks reads from {@code pg_catalog.*},
 *       {@code information_schema.*}, and {@code pg_*} system tables to prevent schema/role
 *       exfiltration.</li>
 *   <li><b>Mandatory bounded row cap:</b> requires {@code LIMIT <= maxRows} (or {@code FETCH FIRST})
 *       on {@code SELECT} queries so an LLM cannot stream an entire table or pass {@code LIMIT 999999999}.</li>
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

    public AiSandboxGuardRule(
            long maxRows,
            boolean requireLimit,
            boolean allowParameterizedLimit,
            boolean forbidSystemCatalogs) {
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive");
        }
        this.maxRows = maxRows;
        this.requireLimit = requireLimit;
        this.allowParameterizedLimit = allowParameterizedLimit;
        this.forbidSystemCatalogs = forbidSystemCatalogs;
    }

    public static AiSandboxGuardRule defaults() {
        return new AiSandboxGuardRule(DEFAULT_MAX_ROWS, true, false, true);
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
                if (isSystemCatalog(rawTable)) {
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
        if (requireLimit) {
            if (!stmt.hasLimit()) {
                return RuleResult.block(
                        "AI sandbox requires an explicit LIMIT <= " + maxRows,
                        "Append LIMIT " + Math.min(maxRows, 100) + " to bound result size");
            }
            if (complexity.maxLimit() != null) {
                if (complexity.maxLimit() > maxRows) {
                    return RuleResult.block(
                            "LIMIT " + complexity.maxLimit() + " exceeds AI sandbox cap of " + maxRows + " rows",
                            "Reduce LIMIT to at most " + maxRows);
                }
            } else if (complexity.hasParameterizedLimit()) {
                if (!allowParameterizedLimit) {
                    return RuleResult.block(
                            "AI sandbox requires a literal LIMIT <= " + maxRows + " rather than an unbounded parameter",
                            "Use a literal LIMIT <= " + maxRows + " or enable allow-parameterized-limit");
                }
            } else {
                // Fail-closed: dynamic expression LIMIT (e.g. LIMIT 1000 * 1000) cannot be proven <= maxRows
                return RuleResult.block(
                        "AI sandbox requires a static literal LIMIT <= " + maxRows,
                        "Replace dynamic LIMIT expression with a literal integer <= " + maxRows);
            }
        }
        return RuleResult.pass();
    }

    private static boolean isSystemCatalog(String rawTable) {
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable).toLowerCase(Locale.ROOT);
        if (norm.startsWith("pg_catalog.") || norm.startsWith("information_schema.")) {
            return true;
        }
        int dot = norm.lastIndexOf('.');
        String bare = dot >= 0 && dot < norm.length() - 1 ? norm.substring(dot + 1) : norm;
        return bare.startsWith("pg_");
    }
}
