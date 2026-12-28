package io.github.wadiobao.sqloptz.rule.lint;

import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;

/**
 * Advises against oversized {@code IN (?, ?, ...)} lists exceeding a configurable item threshold.
 *
 * <p>Very large variable-length {@code IN} lists increase PostgreSQL parser/planner overhead and
 * fragment statement caches (including {@code sql-optz}'s Caffeine cache) because each distinct
 * arity produces a different SQL text. Binding a single PostgreSQL array with {@code = ANY(?)}
 * keeps the SQL text constant and avoids cache bloat.
 *
 * @since 0.3.0
 */
public final class LargeInListRule implements SqlRule {

    /** Default maximum number of items allowed inside a single {@code IN (...)} list. */
    public static final int DEFAULT_MAX_ITEMS = 100;

    private final int maxItems;

    /** Creates a rule using {@link #DEFAULT_MAX_ITEMS} ({@value #DEFAULT_MAX_ITEMS}). */
    public LargeInListRule() {
        this(DEFAULT_MAX_ITEMS);
    }

    /**
     * Creates a rule reporting whenever an {@code IN (...)} list contains more than
     * {@code maxItems} entries.
     *
     * @param maxItems maximum permitted list size; must be {@code >= 1}
     */
    public LargeInListRule(int maxItems) {
        if (maxItems < 1) {
            throw new IllegalArgumentException("maxItems must be >= 1");
        }
        this.maxItems = maxItems;
    }

    /** Returns the configured maximum {@code IN} list size. */
    public int maxItems() {
        return maxItems;
    }

    @Override
    public String id() {
        return "LINT_LARGE_IN_LIST";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 139;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.maxInListSize() > maxItems) {
                return RuleResult.report(
                        Severity.WARN,
                        "IN list contains " + stmt.maxInListSize()
                                + " items, exceeding the recommended threshold of " + maxItems,
                        "Replace IN (?, ?, ...) with PostgreSQL array binding '= ANY(?)' (Connection.createArrayOf) "
                                + "to improve planning and avoid statement cache fragmentation");
            }
        }
        return RuleResult.pass();
    }
}
