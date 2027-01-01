package io.github.wadiobao.dboptz.pack.optimizer;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CorrelatedSelectSubqueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CountForExistenceRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CrossTableOrJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CteOptimizationFenceRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.HavingNonAggregateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.HibernateInMemoryPaginationRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.IlikeWithoutTrigramRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.MixedDirectionOrderByRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.MultiOneToManyFanoutJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.NonStrictOuterJoinPredicateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.NotInNullableSubqueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.PartialIndexCandidateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.RedundantCountJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.RedundantDistinctRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.ToastColumnInListQueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.UnionVsUnionAllRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.UnusedLeftJoinRule;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider contributing the 17 deep PostgreSQL 15–17 &amp; Hibernate/JPA query
 * optimization advisory rules ({@code db-optz.packs.optimizer.*}).
 *
 * <p>Opt-in via {@code db-optz.packs.optimizer.enabled=true} so adding the JAR never introduces
 * unexpected advisory noise until explicitly activated.
 *
 * @since 0.6.0
 */
public final class OptimizerRulePack implements RulePack {

    public static final String PACK_ID = "optimizer";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "Query Optimizer Suite Pack (SQL / PostgreSQL)";
    }

    @Override
    public List<SqlRule> createRules(RulePackConfig config) {
        if (config == null || config.isEmpty() || !config.getBoolean("enabled", true)) {
            return List.of();
        }
        long ilikeMinRows = config.getLong("ilike-min-rows", IlikeWithoutTrigramRule.DEFAULT_MIN_ROWS);
        long partialMinRows = config.getLong("partial-index-min-rows", PartialIndexCandidateRule.DEFAULT_MIN_ROWS);
        double partialMaxSel = parseDouble(
                config.getString("partial-index-max-selectivity", null),
                PartialIndexCandidateRule.DEFAULT_MAX_SELECTIVITY);
        long orMinRows = config.getLong("single-table-or-min-rows", CrossTableOrJoinRule.DEFAULT_MIN_SINGLE_TABLE_ROWS);
        long correlatedExemptLimit = config.getLong(
                "correlated-subquery-exempt-limit", CorrelatedSelectSubqueryRule.DEFAULT_EXEMPT_LIMIT);
        int toastAvgWidth = config.getInt("toast-avg-width-bytes", ToastColumnInListQueryRule.DEFAULT_AVG_WIDTH_BYTES);
        long toastMinRows = config.getLong("toast-min-rows", ToastColumnInListQueryRule.DEFAULT_MIN_ROWS);
        long toastExemptLimit = config.getLong("toast-exempt-limit", ToastColumnInListQueryRule.DEFAULT_EXEMPT_LIMIT);
        long hibernateMinRows = config.getLong(
                "hibernate-pagination-min-rows", HibernateInMemoryPaginationRule.DEFAULT_MIN_PARENT_ROWS);

        return List.of(
                new MixedDirectionOrderByRule(),
                new IlikeWithoutTrigramRule(ilikeMinRows),
                new PartialIndexCandidateRule(partialMinRows, partialMaxSel),
                new CrossTableOrJoinRule(orMinRows),
                new MultiOneToManyFanoutJoinRule(),
                new NonStrictOuterJoinPredicateRule(),
                new RedundantCountJoinRule(),
                new UnusedLeftJoinRule(),
                new CorrelatedSelectSubqueryRule(correlatedExemptLimit),
                new NotInNullableSubqueryRule(),
                new CteOptimizationFenceRule(),
                new CountForExistenceRule(),
                new HavingNonAggregateRule(),
                new UnionVsUnionAllRule(),
                new ToastColumnInListQueryRule(toastAvgWidth, toastMinRows, toastExemptLimit),
                new RedundantDistinctRule(),
                new HibernateInMemoryPaginationRule(hibernateMinRows));
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(
                MixedDirectionOrderByRule.RULE_ID,
                IlikeWithoutTrigramRule.RULE_ID,
                PartialIndexCandidateRule.RULE_ID,
                CrossTableOrJoinRule.RULE_ID,
                MultiOneToManyFanoutJoinRule.RULE_ID,
                NonStrictOuterJoinPredicateRule.RULE_ID,
                RedundantCountJoinRule.RULE_ID,
                UnusedLeftJoinRule.RULE_ID,
                CorrelatedSelectSubqueryRule.RULE_ID,
                NotInNullableSubqueryRule.RULE_ID,
                CteOptimizationFenceRule.RULE_ID,
                CountForExistenceRule.RULE_ID,
                HavingNonAggregateRule.RULE_ID,
                UnionVsUnionAllRule.RULE_ID,
                ToastColumnInListQueryRule.RULE_ID,
                RedundantDistinctRule.RULE_ID,
                HibernateInMemoryPaginationRule.RULE_ID);
    }

    private static double parseDouble(String raw, double fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
