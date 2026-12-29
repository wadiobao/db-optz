package io.github.wadiobao.dboptz.sql.rule.lint;

import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Advises against deep pagination using a large {@code OFFSET}, supporting both literal offsets
 * and bound {@link java.sql.PreparedStatement} parameters via {@link ParamHints}.
 *
 * <p>PostgreSQL must still scan and discard all skipped rows before returning the requested page,
 * causing latency and I/O to grow linearly with the offset value. Generates a concrete keyset
 * (cursor-based) pagination suggestion derived from the statement's {@code ORDER BY} clause and
 * primary key when available.
 *
 * @since 0.1.0
 */
public final class LargeOffsetRule implements SqlRule {

    /** Default maximum {@code OFFSET} allowed before reporting a warning. */
    public static final long DEFAULT_MAX_OFFSET = 1000L;

    private final long maxOffset;

    /**
     * Creates a rule with the {@link #DEFAULT_MAX_OFFSET} threshold ({@value #DEFAULT_MAX_OFFSET}).
     */
    public LargeOffsetRule() {
        this(DEFAULT_MAX_OFFSET);
    }

    /**
     * Creates a rule that reports whenever an {@code OFFSET} exceeds {@code maxOffset}.
     *
     * @param maxOffset maximum allowed offset; must be {@code >= 0}
     * @throws IllegalArgumentException if {@code maxOffset < 0}
     */
    public LargeOffsetRule(long maxOffset) {
        if (maxOffset < 0) {
            throw new IllegalArgumentException("maxOffset must be >= 0");
        }
        this.maxOffset = maxOffset;
    }

    /**
     * Returns the configured offset threshold.
     *
     * @return the maximum offset allowed without a finding
     */
    public long maxOffset() {
        return maxOffset;
    }

    @Override
    public String id() {
        return "LINT_LARGE_OFFSET";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 120;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        ParamHints hints = context.paramHints();
        for (StatementInfo statement : context.info().statements()) {
            boolean exceeded = statement.maxOffset() != null && statement.maxOffset() > maxOffset;
            if (!exceeded && !statement.offsetParamIndexes().isEmpty()) {
                for (Integer idx : statement.offsetParamIndexes()) {
                    Long bound = hints.numericValue(idx);
                    if (bound != null && bound > maxOffset) {
                        exceeded = true;
                        break;
                    }
                }
            }
            if (exceeded) {
                return RuleResult.report(
                        Severity.WARN,
                        "OFFSET exceeds the recommended threshold of " + maxOffset + " rows",
                        buildKeysetSuggestion(statement, context.schemaMetadata()));
            }
        }
        return RuleResult.pass();
    }

    private static String buildKeysetSuggestion(StatementInfo statement, SchemaMetadata schema) {
        List<String> orderSpec = statement.orderByColumns();
        List<String> pkCols = resolvePrimaryKey(statement, schema);

        if (!orderSpec.isEmpty()) {
            List<String> cols = new ArrayList<>();
            List<String> orderParts = new ArrayList<>();
            boolean firstDesc = false;
            for (int i = 0; i < orderSpec.size(); i++) {
                String entry = orderSpec.get(i);
                String[] parts = entry.split(" ");
                cols.add(parts[0]);
                orderParts.add(entry);
                if (i == 0 && parts.length > 1 && "DESC".equals(parts[1])) {
                    firstDesc = true;
                }
            }
            // Append PK tie-breaker when not already in ORDER BY for deterministic cursor pagination
            for (String pk : pkCols) {
                if (!cols.contains(pk)) {
                    cols.add(pk);
                    orderParts.add(pk + (firstDesc ? " DESC" : " ASC"));
                }
            }
            String op = firstDesc ? "<" : ">";
            String placeholders = String.join(", ", cols.stream().map(c -> "?").toList());
            String lhs = cols.size() == 1 ? cols.get(0) : "(" + String.join(", ", cols) + ")";
            String rhs = cols.size() == 1 ? "?" : "(" + placeholders + ")";
            return "Use keyset pagination: WHERE " + lhs + " " + op + " " + rhs
                    + " ORDER BY " + String.join(", ", orderParts) + " LIMIT ?";
        }
        if (!pkCols.isEmpty()) {
            String lhs = pkCols.size() == 1 ? pkCols.get(0) : "(" + String.join(", ", pkCols) + ")";
            String rhs = pkCols.size() == 1 ? "?" : "(" + String.join(", ", pkCols.stream().map(c -> "?").toList()) + ")";
            return "Use keyset pagination on primary key: WHERE " + lhs + " > " + rhs
                    + " ORDER BY " + String.join(", ", pkCols) + " LIMIT ?";
        }
        return "Use keyset (cursor-based) pagination instead of a large OFFSET";
    }

    private static List<String> resolvePrimaryKey(StatementInfo statement, SchemaMetadata schema) {
        if (schema == SchemaMetadata.EMPTY || statement.tables().size() != 1) {
            return List.of();
        }
        String table = statement.tables().iterator().next();
        Optional<TableMetadata> metaOpt = schema.findTable(table);
        return metaOpt.map(TableMetadata::primaryKeyColumns).orElse(List.of());
    }
}
