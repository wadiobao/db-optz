package io.github.wadiobao.dboptz.pack.aisandbox;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Fail-closed sandbox guard for LLM-generated (Text-to-SQL) and untrusted BI queries.
 *
 * <p>Enforces six hard boundaries in one rule:
 * <ol>
 *   <li><b>Strict read-only:</b> blocks all mutations, DDL, session/transaction changes, row locks,
 *       opaque statements, and any function outside {@code ParserConfig.pureFunctions()} (such as
 *       {@code pg_sleep}, {@code pg_read_file}, {@code dblink}, {@code lo_import}).</li>
 *   <li><b>Dialect-aware DoS function blocking:</b> blocks set-returning, ReDoS, or memory-amplifying
 *       functions ({@code generate_series}, {@code unnest}, {@code repeat}, {@code lpad}, {@code rpad},
 *       {@code regexp_matches}, {@code jsonb_array_elements}, etc. + {@link SqlDialect#amplifyingFunctions()}).</li>
 *   <li><b>System catalog &amp; table/column boundary enforcement:</b> blocks system catalogs,
 *       enforces optional {@code allowedTables} / {@code deniedTables} / {@code deniedColumns}
 *       (supporting linear-time {@code *} globs), and blocks {@code @dboptz:pii}-tagged columns
 *       by default so LLMs cannot exfiltrate sensitive user data.</li>
 *   <li><b>Mandatory outer bounded row cap:</b> requires the <em>outermost</em> {@code SELECT} to
 *       have a static literal {@code LIMIT <= maxRows} (rejecting {@code LIMIT ALL},
 *       {@code LIMIT NULL}, {@code FETCH ... WITH TIES}, {@code FETCH ... PERCENT}, dynamic
 *       expressions, and subquery-only limits).</li>
 *   <li><b>Maximum {@code OFFSET} cap:</b> blocks deep {@code OFFSET > maxOffset} scans (literal or
 *       parameterised) that would waste DB I/O even under a small {@code LIMIT}.</li>
 * </ol>
 *
 * @since 0.4.0
 */
public final class AiSandboxGuardRule implements SqlRule {

    public static final long DEFAULT_MAX_ROWS = 1_000L;
    public static final long DEFAULT_MAX_OFFSET = 10_000L;
    public static final String PII_SEMANTIC_TAG = "pii";

    /** Default sensitive columns denied to untrusted LLM queries unless overridden. */
    public static final Set<String> DEFAULT_DENIED_COLUMNS = Set.of(
            "password_hash", "*_secret", "*_token");

    private final long maxRows;
    private final long maxOffset;
    private final boolean requireLimit;
    private final boolean allowParameterizedLimit;
    private final boolean forbidSystemCatalogs;
    private final boolean forbidAmplifyingFunctions;
    private final boolean forbidPiiColumns;
    private final Set<String> allowedTables;
    private final Set<String> deniedTables;
    private final Set<String> deniedBareTables;
    private final Set<String> deniedExactColumns;
    private final List<String> deniedWildcardColumns;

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
        this(maxRows, DEFAULT_MAX_OFFSET, requireLimit, allowParameterizedLimit,
                forbidSystemCatalogs, forbidAmplifyingFunctions, true,
                Set.of(), Set.of(), Set.of());
    }

    /**
     * Full constructor supporting table allow/deny lists, column deny globs, {@code @dboptz:pii}
     * blocking, and maximum {@code OFFSET} caps.
     *
     * @since 0.5.0
     */
    public AiSandboxGuardRule(
            long maxRows,
            long maxOffset,
            boolean requireLimit,
            boolean allowParameterizedLimit,
            boolean forbidSystemCatalogs,
            boolean forbidAmplifyingFunctions,
            boolean forbidPiiColumns,
            Collection<String> allowedTables,
            Collection<String> deniedTables,
            Collection<String> deniedColumns) {
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive");
        }
        if (maxOffset < 0) {
            throw new IllegalArgumentException("maxOffset must be non-negative");
        }
        this.maxRows = maxRows;
        this.maxOffset = maxOffset;
        this.requireLimit = requireLimit;
        this.allowParameterizedLimit = allowParameterizedLimit;
        this.forbidSystemCatalogs = forbidSystemCatalogs;
        this.forbidAmplifyingFunctions = forbidAmplifyingFunctions;
        this.forbidPiiColumns = forbidPiiColumns;

        this.allowedTables = normalizeTables(allowedTables);
        this.deniedTables = normalizeTables(deniedTables);
        this.deniedBareTables = bareNamesOf(this.deniedTables);

        Set<String> exactCols = new HashSet<>();
        List<String> wildCols = new ArrayList<>();
        if (deniedColumns != null) {
            for (String p : deniedColumns) {
                if (p != null && !p.isBlank()) {
                    String norm = p.trim().toLowerCase(Locale.ROOT);
                    if (norm.indexOf('*') >= 0) {
                        wildCols.add(norm);
                    } else {
                        exactCols.add(norm);
                    }
                }
            }
        }
        this.deniedExactColumns = Set.copyOf(exactCols);
        this.deniedWildcardColumns = List.copyOf(wildCols);
    }

    public static AiSandboxGuardRule defaults() {
        return new AiSandboxGuardRule(
                DEFAULT_MAX_ROWS, DEFAULT_MAX_OFFSET, true, false, true, true, true,
                Set.of(), Set.of(), DEFAULT_DENIED_COLUMNS);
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

        SqlDialect dialect = context.dialect();
        for (String rawTable : stmt.tables()) {
            if (forbidSystemCatalogs && isSystemCatalog(rawTable, dialect)) {
                return RuleResult.block(
                        "AI sandbox forbids querying system catalog table",
                        "Query only approved application tables");
            }
            if (isDeniedTable(rawTable)) {
                return RuleResult.block(
                        "AI sandbox forbids querying denied table",
                        "Query only approved reporting tables or views");
            }
            if (!allowedTables.isEmpty() && !isAllowedTable(rawTable)) {
                return RuleResult.block(
                        "AI sandbox table is not in the configured allowed-tables list",
                        "Restrict queries to approved tables in db-optz.packs.ai-sandbox.allowed-tables");
            }
        }

        RuleResult colViolation = checkColumnsAndPii(stmt, context.schemaMetadata());
        if (colViolation != null) {
            return colViolation;
        }

        QueryComplexity complexity = stmt.complexity();
        if (complexity.hasRowLock()) {
            return RuleResult.block(
                    "AI sandbox forbids row-locking clauses (FOR UPDATE / FOR SHARE)",
                    "Remove row locks from read-only AI queries");
        }
        if (forbidAmplifyingFunctions && hasAmplifyingFunction(complexity, dialect)) {
            return RuleResult.block(
                    "AI sandbox forbids set-returning, ReDoS, or memory-amplifying functions",
                    "Query bounded application tables directly without row/memory amplification functions");
        }

        RuleResult offsetViolation = checkOffset(stmt, context.paramHints());
        if (offsetViolation != null) {
            return offsetViolation;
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

    private RuleResult checkOffset(StatementInfo stmt, ParamHints hints) {
        if (stmt.complexity().hasDynamicOrUnboundedOffset()) {
            return RuleResult.block(
                    "AI sandbox forbids dynamic, cast, named-parameter, or subquery OFFSET expressions",
                    "Use a static literal OFFSET <= " + maxOffset + " or keyset pagination (WHERE id > ?)");
        }
        if (stmt.maxOffset() != null && stmt.maxOffset() > maxOffset) {
            return RuleResult.block(
                    "OFFSET " + stmt.maxOffset() + " exceeds AI sandbox cap of " + maxOffset,
                    "Use keyset pagination (WHERE id > ?) or reduce OFFSET to <= " + maxOffset);
        }
        if (!stmt.offsetParamIndexes().isEmpty()) {
            for (Integer idx : stmt.offsetParamIndexes()) {
                Long bound = hints.numericValue(idx);
                if (bound != null && bound > maxOffset) {
                    return RuleResult.block(
                            "parameterised OFFSET exceeds AI sandbox cap of " + maxOffset,
                            "Use keyset pagination (WHERE id > ?) or bind OFFSET <= " + maxOffset);
                }
                if (bound == null && !allowParameterizedLimit) {
                    return RuleResult.block(
                            "AI sandbox requires a literal OFFSET <= " + maxOffset + " rather than an unchecked parameter",
                            "Use a literal OFFSET <= " + maxOffset + " or keyset pagination");
                }
            }
        }
        return null;
    }

    private RuleResult checkColumnsAndPii(StatementInfo stmt, SchemaMetadata schema) {
        boolean hasDeniedPatterns = !deniedExactColumns.isEmpty() || !deniedWildcardColumns.isEmpty();
        boolean hasSchema = schema != null && schema != SchemaMetadata.EMPTY;
        if (!hasDeniedPatterns && !forbidPiiColumns) {
            return null;
        }

        Map<String, TableMetadata> resolvedTables = null;
        if (hasSchema && !stmt.tables().isEmpty()) {
            resolvedTables = new HashMap<>(stmt.tables().size() * 2);
            for (String tableName : stmt.tables()) {
                Optional<TableMetadata> metaOpt = schema.findTable(tableName);
                if (metaOpt.isPresent()) {
                    resolvedTables.put(tableName, metaOpt.get());
                }
            }
        }

        for (ColumnRef ref : stmt.columns()) {
            String col = TableColumnAllowlistRule.normalizeIdentifier(ref.column());
            if (hasDeniedPatterns && matchesDeniedColumn(col)) {
                return RuleResult.block(
                        "AI sandbox forbids accessing denied column",
                        "Remove sensitive columns from the query");
            }
            if (forbidPiiColumns && isTaggedPii(ref, col, resolvedTables, schema)) {
                return RuleResult.block(
                        "AI sandbox forbids accessing @dboptz:pii sensitive column",
                        "Select only non-PII columns or query a redacted reporting view");
            }
        }

        if (stmt.selectsAllColumns() && !stmt.tables().isEmpty()) {
            if (resolvedTables == null) {
                return RuleResult.block(
                        "AI sandbox blocks SELECT * / TABLE wildcard projection because schema metadata is unavailable",
                        "Replace SELECT * with an explicit list of safe columns");
            }
            for (String tableName : stmt.tables()) {
                TableMetadata tm = resolvedTables.get(tableName);
                if (tm == null) {
                    return RuleResult.block(
                            "AI sandbox blocks SELECT * / TABLE wildcard projection because table metadata is unavailable",
                            "Replace SELECT * with an explicit list of safe columns");
                }
                if (forbidPiiColumns && tm.hasColumnWithSemanticTag(PII_SEMANTIC_TAG)) {
                    return RuleResult.block(
                            "AI sandbox blocks SELECT * because table contains a @dboptz:pii column",
                            "Replace SELECT * with an explicit list of non-PII columns");
                }
                if (hasDeniedPatterns) {
                    for (String colName : tm.columns().keySet()) {
                        if (matchesDeniedColumn(colName)) {
                            return RuleResult.block(
                                    "AI sandbox blocks SELECT * because table contains a denied column",
                                    "Replace SELECT * with an explicit list of safe columns");
                        }
                    }
                }
            }
        }
        return null;
    }

    private static boolean hasAmplifyingFunction(QueryComplexity complexity, SqlDialect dialect) {
        if (complexity.hasAmplifyingFunction() || complexity.invokedFunctionsOverflow()) {
            return true;
        }
        Set<String> dialectAmplifying = dialect.amplifyingFunctions();
        for (String fn : complexity.invokedFunctions()) {
            if (dialectAmplifying.contains(fn)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDeniedTable(String rawTable) {
        if (deniedTables.isEmpty()) {
            return false;
        }
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        String schemaTable = stripCatalog(norm);
        String bare = stripSchema(norm);
        return deniedTables.contains(norm)
                || deniedTables.contains(schemaTable)
                || deniedTables.contains(bare)
                || (norm.indexOf('.') < 0 && deniedBareTables.contains(bare));
    }

    private boolean isAllowedTable(String rawTable) {
        // Strict schema-aware allowlist match (matches TableColumnAllowlistRule): prevents cross-schema
        // escapes like admin.customers matching ["customers"] or unqualified sales matching ["reporting.sales"].
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        return allowedTables.contains(norm);
    }

    private boolean matchesDeniedColumn(String column) {
        if (deniedExactColumns.contains(column)) {
            return true;
        }
        for (String pattern : deniedWildcardColumns) {
            if (globMatches(pattern, column)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTaggedPii(
            ColumnRef ref,
            String colName,
            Map<String, TableMetadata> resolvedTables,
            SchemaMetadata schema) {
        if (resolvedTables == null || resolvedTables.isEmpty()) {
            return false;
        }
        if (ref.table() != null) {
            TableMetadata tm = resolvedTables.get(ref.table());
            if (tm == null && schema != null && schema != SchemaMetadata.EMPTY) {
                tm = schema.findTable(ref.table()).orElse(null);
            }
            if (tm != null) {
                return tm.columnsWithSemanticTag(PII_SEMANTIC_TAG).contains(colName);
            }
            return false;
        }
        for (TableMetadata tm : resolvedTables.values()) {
            if (tm.columnsWithSemanticTag(PII_SEMANTIC_TAG).contains(colName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSystemCatalog(String rawTable, SqlDialect dialect) {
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

    private static Set<String> normalizeTables(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                out.add(TableColumnAllowlistRule.normalizeIdentifier(item));
            }
        }
        return Set.copyOf(out);
    }

    private static Set<String> bareNamesOf(Set<String> normalized) {
        if (normalized.isEmpty()) {
            return Set.of();
        }
        Set<String> bare = new HashSet<>();
        for (String name : normalized) {
            bare.add(stripSchema(name));
        }
        return Set.copyOf(bare);
    }

    private static String stripCatalog(String normalized) {
        int lastDot = normalized.lastIndexOf('.');
        if (lastDot <= 0) {
            return normalized;
        }
        int prevDot = normalized.lastIndexOf('.', lastDot - 1);
        return prevDot >= 0 && prevDot < lastDot - 1 ? normalized.substring(prevDot + 1) : normalized;
    }

    private static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }

    private static boolean globMatches(String pattern, String text) {
        int p = 0;
        int t = 0;
        int starIdx = -1;
        int matchIdx = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == text.charAt(t)) {
                p++;
                t++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                starIdx = p;
                matchIdx = t;
                p++;
            } else if (starIdx != -1) {
                p = starIdx + 1;
                matchIdx++;
                t = matchIdx;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }
}
