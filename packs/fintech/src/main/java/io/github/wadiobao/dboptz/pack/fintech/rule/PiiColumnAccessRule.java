package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Detects access to Personally Identifiable Information (PII) or sensitive financial columns.
 *
 * <p>Partitions exact column names ({@code O(1)} set lookup) from ReDoS-free {@code *} wildcard
 * globs ({@code *_secret}, {@code card_*}), and resolves each referenced table's
 * {@link TableMetadata} at most once per statement to check PostgreSQL {@code @sqloptz:pii} column
 * semantic tags.
 *
 * <p>Also detects {@code SELECT *}, {@code TABLE <tbl>}, {@code RETURNING *}, and whole-row alias
 * projections ({@code SELECT u FROM users u}). In strict blocking {@link RuleCategory#GUARD} mode,
 * wildcard/whole-row projections fail closed when table metadata is unavailable so cold-start
 * metadata misses can never expose PII columns.
 *
 * @since 0.1.0
 */
public final class PiiColumnAccessRule implements SqlRule {

    /** Semantic column tag marking PII columns directly in PostgreSQL schema comments. */
    public static final String SEMANTIC_TAG = "pii";

    /** Default sensitive financial / PII column names and wildcard patterns. */
    public static final Set<String> DEFAULT_PII_PATTERNS = Set.of(
            "ssn",
            "national_id",
            "cccd",
            "tax_id",
            "card_number",
            "pan",
            "cvv",
            "bank_account",
            "iban",
            "password_hash",
            "*_secret",
            "*_token");

    private static final int MAX_NAME_LENGTH = 40;

    private final Set<String> exactPatterns;
    private final List<String> wildcardPatterns;
    private final boolean blocking;
    private final boolean ignoreCountAndNullChecks;

    private PiiColumnAccessRule(Collection<String> patterns, boolean blocking, boolean ignoreCountAndNullChecks) {
        Objects.requireNonNull(patterns, "patterns");
        Set<String> exact = new HashSet<>();
        List<String> wildcards = new ArrayList<>();
        for (String p : patterns) {
            if (p != null && !p.isBlank()) {
                String norm = p.trim().toLowerCase(Locale.ROOT);
                if (norm.indexOf('*') >= 0) {
                    wildcards.add(norm);
                } else {
                    exact.add(norm);
                }
            }
        }
        this.exactPatterns = Set.copyOf(exact);
        this.wildcardPatterns = List.copyOf(wildcards);
        this.blocking = blocking;
        this.ignoreCountAndNullChecks = ignoreCountAndNullChecks;
    }

    /** Creates an advisory {@link RuleCategory#LINT} rule with {@link #DEFAULT_PII_PATTERNS}. */
    public static PiiColumnAccessRule advisory() {
        return new PiiColumnAccessRule(DEFAULT_PII_PATTERNS, false, false);
    }

    /** Creates an advisory {@link RuleCategory#LINT} rule with custom PII patterns. */
    public static PiiColumnAccessRule advisory(Collection<String> patterns) {
        return new PiiColumnAccessRule(patterns, false, false);
    }

    /**
     * Creates an advisory {@link RuleCategory#LINT} rule optionally ignoring {@code COUNT(col)}
     * and {@code WHERE col IS [NOT] NULL} references that do not return PII values.
     *
     * @since 0.5.0
     */
    public static PiiColumnAccessRule advisory(Collection<String> patterns, boolean ignoreCountAndNullChecks) {
        return new PiiColumnAccessRule(patterns, false, ignoreCountAndNullChecks);
    }

    /** Creates a blocking {@link RuleCategory#GUARD} rule with custom PII patterns. */
    public static PiiColumnAccessRule strict(Collection<String> patterns) {
        return new PiiColumnAccessRule(patterns, true, false);
    }

    /**
     * Creates a blocking {@link RuleCategory#GUARD} rule optionally ignoring {@code COUNT(col)}
     * and {@code WHERE col IS [NOT] NULL} references that do not return PII values.
     *
     * @since 0.5.0
     */
    public static PiiColumnAccessRule strict(Collection<String> patterns, boolean ignoreCountAndNullChecks) {
        return new PiiColumnAccessRule(patterns, true, ignoreCountAndNullChecks);
    }

    @Override
    public String id() {
        return blocking ? "GUARD_PII_COLUMN_ACCESS" : "LINT_PII_COLUMN_ACCESS";
    }

    @Override
    public RuleCategory category() {
        return blocking ? RuleCategory.GUARD : RuleCategory.LINT;
    }

    @Override
    public int order() {
        return blocking ? 45 : 140;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        boolean hasSchema = schema != null && schema != SchemaMetadata.EMPTY;
        if (exactPatterns.isEmpty() && wildcardPatterns.isEmpty() && !hasSchema && !blocking) {
            return RuleResult.pass();
        }
        for (StatementInfo statement : context.info().statements()) {
            // Resolve each table's metadata at most once per statement (O(T) instead of O(C * T)).
            Map<String, TableMetadata> resolvedTables = null;
            boolean anyTaggedColumn = false;
            if (hasSchema && !statement.tables().isEmpty()) {
                resolvedTables = new HashMap<>(statement.tables().size() * 2);
                for (String tableName : statement.tables()) {
                    Optional<TableMetadata> metaOpt = schema.findTable(tableName);
                    if (metaOpt.isPresent()) {
                        TableMetadata tm = metaOpt.get();
                        resolvedTables.put(tableName, tm);
                        if (!anyTaggedColumn) {
                            for (ColumnMetadata cm : tm.columns().values()) {
                                if (cm.hasSemanticTag(SEMANTIC_TAG)) {
                                    anyTaggedColumn = true;
                                    break;
                                }
                            }
                        }
                    }
                }
            }

            Set<ColumnRef> inspectedColumns = (ignoreCountAndNullChecks
                    && statement.kind() == io.github.wadiobao.dboptz.sql.api.StatementKind.SELECT)
                    ? statement.valueReturningColumns()
                    : statement.columns();
            for (ColumnRef ref : inspectedColumns) {
                String col = TableColumnAllowlistRule.normalizeIdentifier(ref.column());
                if (matchesAny(col) || (anyTaggedColumn && isTaggedPii(ref, col, resolvedTables, schema))) {
                    return reportOrBlock(
                            "statement accesses sensitive PII column: " + truncate(col),
                            "Remove the PII column from the query, mask it, or use an audited PII-approved path");
                }
            }

            if (statement.selectsAllColumns()) {
                if (resolvedTables != null) {
                    for (String tableName : statement.tables()) {
                        TableMetadata tm = resolvedTables.get(tableName);
                        if (tm == null) {
                            if (blocking) {
                                return reportOrBlock(
                                        "wildcard/whole-row query on table '" + truncate(tableName)
                                                + "' blocked fail-closed because schema metadata is unavailable",
                                        "Replace SELECT */RETURNING * with an explicit list of non-PII columns");
                            }
                            continue;
                        }
                        for (ColumnMetadata colMeta : tm.columns().values()) {
                            if (matchesAny(colMeta.name()) || colMeta.hasSemanticTag(SEMANTIC_TAG)) {
                                return reportOrBlock(
                                        "SELECT * on table '" + truncate(tm.tableName())
                                                + "' exposes sensitive PII column: " + truncate(colMeta.name()),
                                        "Replace SELECT * with an explicit list of non-PII columns");
                            }
                        }
                    }
                } else if (blocking && !statement.tables().isEmpty()) {
                    return reportOrBlock(
                            "wildcard/whole-row projection blocked fail-closed under strict PII guard without schema metadata",
                            "Replace SELECT */RETURNING * with an explicit list of non-PII columns");
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean isTaggedPii(
            ColumnRef ref,
            String colName,
            Map<String, TableMetadata> resolvedTables,
            SchemaMetadata schema) {
        if (ref.table() != null) {
            TableMetadata tm = resolvedTables != null ? resolvedTables.get(ref.table()) : null;
            if (tm == null) {
                tm = schema.findTable(ref.table()).orElse(null);
            }
            if (tm != null) {
                ColumnMetadata cm = tm.columns().get(colName);
                return cm != null && cm.hasSemanticTag(SEMANTIC_TAG);
            }
            return false;
        }
        if (resolvedTables != null) {
            for (TableMetadata tm : resolvedTables.values()) {
                ColumnMetadata cm = tm.columns().get(colName);
                if (cm != null && cm.hasSemanticTag(SEMANTIC_TAG)) {
                    return true;
                }
            }
        }
        return false;
    }

    private RuleResult reportOrBlock(String message, String suggestion) {
        return blocking
                ? RuleResult.block(message, suggestion)
                : RuleResult.report(Severity.WARN, message, suggestion);
    }

    private boolean matchesAny(String column) {
        if (exactPatterns.contains(column)) {
            return true;
        }
        for (String pattern : wildcardPatterns) {
            if (globMatches(pattern, column)) {
                return true;
            }
        }
        return false;
    }

    /** Linear-time wildcard matching supporting {@code *} without regex backtracking (ReDoS-free). */
    static boolean globMatches(String pattern, String text) {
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

    private static String truncate(String s) {
        return s.length() > MAX_NAME_LENGTH ? s.substring(0, MAX_NAME_LENGTH) + "..." : s;
    }
}
