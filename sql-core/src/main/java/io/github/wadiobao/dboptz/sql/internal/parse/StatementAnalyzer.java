package io.github.wadiobao.dboptz.sql.internal.parse;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.BoundColumnValues;
import io.github.wadiobao.dboptz.sql.api.ColumnComparisonRef;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.LeftJoinInfo;
import io.github.wadiobao.dboptz.sql.api.NotInSubqueryRef;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.WindowDefinition;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Concat;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsDistinctExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.expression.operators.relational.RegExpMatchOperator;
import net.sf.jsqlparser.expression.operators.relational.SimilarToExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.CopyStatement;
import net.sf.jsqlparser.statement.ReturningClause;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.StatementFeatures;
import net.sf.jsqlparser.statement.StmtFeature;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.table.KeyElement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.insert.ConflictActionType;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.insert.InsertConflictAction;
import net.sf.jsqlparser.statement.insert.InsertConflictTarget;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.merge.MergeDelete;
import net.sf.jsqlparser.statement.merge.MergeOperation;
import net.sf.jsqlparser.statement.merge.MergeUpdate;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.Distinct;
import net.sf.jsqlparser.statement.select.Fetch;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperation;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.UnionOp;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.statement.truncate.Truncate;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.update.UpdateSet;
import net.sf.jsqlparser.util.TablesNamesFinder;

final class StatementAnalyzer {

    private static final StatementInfo UNKNOWN_STATEMENT = new StatementInfo(
            StatementKind.UNKNOWN, Set.of(), Set.of(), Set.of(), Set.of(),
            false, false, false, false, Set.of(), false, null, Set.of(),
            Effects.UNKNOWN);

    private final Predicate<String> pure;

    StatementAnalyzer(Set<String> pureFunctions) {
        this.pure = name -> pureFunctions.contains(name.toLowerCase(Locale.ROOT));
    }

    StatementInfo analyze(Statement s) {
        StatementKind kind = kindOf(s);
        if (kind == StatementKind.UNKNOWN) {
            return UNKNOWN_STATEMENT;
        }

        boolean hasWhere = false;
        boolean hasLimit = false;
        if (s instanceof PlainSelect ps) {
            hasWhere = ps.getWhere() != null;
            hasLimit = ps.getLimit() != null || ps.getFetch() != null;
        } else if (s instanceof Select sel) {
            hasLimit = sel.getLimit() != null || sel.getFetch() != null;
        } else if (s instanceof Update u) {
            hasWhere = u.getWhere() != null;
        } else if (s instanceof Delete d) {
            hasWhere = d.getWhere() != null;
        }

        Metrics metrics = inspect(s);
        if (metrics == null) {
            // Fail-closed: if AST inspection failed, mark statement as UNKNOWN so enforcing
            // GUARD rules block rather than letting an uninspected statement through.
            return UNKNOWN_STATEMENT;
        }

        return new StatementInfo(
                kind,
                metrics.tables,
                metrics.modifiedTables,
                metrics.columns,
                metrics.functionsOnColumns,
                hasWhere,
                hasLimit,
                metrics.selectsAllColumns,
                metrics.hasLeadingWildcardLike,
                metrics.likeParamIndexes,
                metrics.hasUnsafeWrite,
                metrics.maxOffset,
                metrics.offsetParamIndexes,
                effectsOf(s, metrics.hasMySqlSelectInto),
                metrics.filterColumns,
                metrics.columnComparisons,
                metrics.hasAggregateOrGroupBy,
                metrics.maxInListSize,
                metrics.orderByColumns,
                metrics.queryScopes,
                metrics.complexity,
                metrics.valueReturningColumns,
                metrics.unscopedModifiedTables,
                metrics.hasReturning,
                metrics.optimizerFlags,
                metrics.notInSubqueries,
                metrics.negativeFilterColumns,
                metrics.orPredicateColumns,
                metrics.ilikeColumns);
    }

    /**
     * Asks the parser what the statement may do. If the analysis itself fails, the answer is the
     * most pessimistic one, so a guard blocks rather than lets the statement through.
     */
    private Effects effectsOf(Statement s, boolean hasMySqlSelectInto) {
        try {
            StatementFeatures f = s.getFeatures(pure);
            Set<String> unresolved = f.getUnresolvedReferences() == null
                    ? Set.of() : new HashSet<>(f.getUnresolvedReferences());
            boolean readsData = f.may(StmtFeature.READS_DATA)
                    || (s instanceof CopyStatement copy && !copy.isFrom());
            boolean mayModifyData = f.mayModifyData()
                    || hasMySqlSelectInto
                    || (s instanceof CopyStatement);
            return new Effects(
                    readsData,
                    f.returnsResultSet(),
                    mayModifyData,
                    f.may(StmtFeature.MODIFIES_SCHEMA),
                    f.may(StmtFeature.MODIFIES_SESSION),
                    f.may(StmtFeature.MODIFIES_TRANSACTION),
                    f.isOpaque(),
                    unresolved);
        } catch (RuntimeException | StackOverflowError e) {
            return Effects.UNKNOWN;
        }
    }

    private StatementKind kindOf(Statement s) {
        if (s instanceof UnsupportedStatement) {
            return StatementKind.UNKNOWN;
        }
        if (s instanceof Select) {
            return StatementKind.SELECT;
        }
        if (s instanceof Insert) {
            return StatementKind.INSERT;
        }
        if (s instanceof Update) {
            return StatementKind.UPDATE;
        }
        if (s instanceof Delete) {
            return StatementKind.DELETE;
        }
        if (s instanceof Merge) {
            return StatementKind.MERGE;
        }
        if (s instanceof CreateTable || s instanceof Drop || s instanceof Alter || s instanceof Truncate) {
            return StatementKind.DDL;
        }
        return StatementKind.OTHER;
    }

    private Metrics inspect(Statement s) {
        try {
            StatementMetricsVisitor visitor = new StatementMetricsVisitor(s);
            Set<String> tables = visitor.getTables(s);
            return visitor.toMetrics(tables);
        } catch (RuntimeException | StackOverflowError e) {
            return null;
        }
    }

    private record Metrics(
            Set<String> tables,
            Set<String> modifiedTables,
            Set<String> unscopedModifiedTables,
            Set<ColumnRef> columns,
            Set<FunctionOnColumnRef> functionsOnColumns,
            boolean selectsAllColumns,
            boolean hasLeadingWildcardLike,
            Set<Integer> likeParamIndexes,
            boolean hasUnsafeWrite,
            Long maxOffset,
            Set<Integer> offsetParamIndexes,
            Set<ColumnRef> filterColumns,
            Set<ColumnComparisonRef> columnComparisons,
            boolean hasAggregateOrGroupBy,
            int maxInListSize,
            List<String> orderByColumns,
            List<QueryScopeInfo> queryScopes,
            QueryComplexity complexity,
            Set<ColumnRef> valueReturningColumns,
            boolean hasReturning,
            boolean hasMySqlSelectInto,
            int optimizerFlags,
            List<NotInSubqueryRef> notInSubqueries,
            Set<ColumnRef> negativeFilterColumns,
            Set<ColumnRef> orPredicateColumns,
            Set<ColumnRef> ilikeColumns) {
    }

    /**
     * Single-pass AST visitor extending {@link TablesNamesFinder} with lexical alias scoping to
     * collect table names, non-append modified tables, column references, filter columns,
     * column comparisons, function-wrapped predicate columns, wildcard projections, leading-wildcard
     * LIKE patterns, unsafe writes, OFFSET values, IN-list sizes, aggregates, and ORDER BY keys.
     */
    private static final class StatementMetricsVisitor extends TablesNamesFinder<Void> {

        private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
                "count", "sum", "avg", "min", "max",
                "array_agg", "string_agg", "json_agg", "jsonb_agg",
                "bool_and", "bool_or", "bit_and", "bit_or",
                "every", "xmlagg", "percentile_cont", "percentile_disc");

        /** Set-returning or memory-amplifying functions unsafe for untrusted AI/BI sandboxes. */
        private static final Set<String> AMPLIFYING_FUNCTIONS = Set.of(
                "generate_series", "generate_subscripts", "unnest", "array_fill", "string_to_table",
                "repeat", "lpad", "rpad",
                "regexp_match", "regexp_matches", "regexp_replace",
                "regexp_split_to_array", "regexp_split_to_table",
                "json_array_elements", "json_array_elements_text",
                "jsonb_array_elements", "jsonb_array_elements_text",
                "json_each", "json_each_text", "jsonb_each", "jsonb_each_text",
                "xmlparse");

        private static final int MAX_TRACKED_FUNCTIONS = 64;

        /** PostgreSQL whole-row composite serialization functions (e.g. row_to_json(u)). */
        private static final Set<String> WHOLE_ROW_FUNCTIONS = Set.of(
                "row_to_json", "to_json", "to_jsonb", "hstore");

        private static final String AMBIGUOUS_KEY = "<AMBIGUOUS>";

        private final Statement rootStatement;
        private final Set<String> discoveredBaseTables = new HashSet<>();
        private final Set<String> modifiedTables = new HashSet<>();
        private final Set<String> unscopedModifiedTables = new HashSet<>();
        private final Deque<Scope> scopes = new ArrayDeque<>();
        private final Set<ColumnRef> resolvedColumns = new HashSet<>();
        private final Set<ColumnRef> resolvedValueReturningColumns = new HashSet<>();
        private final Set<ColumnRef> resolvedFilterColumns = new HashSet<>();
        private final Set<ColumnComparisonRef> resolvedComparisons = new HashSet<>();
        private final Set<FunctionOnColumnRef> resolvedFunctions = new HashSet<>();
        private final Set<Integer> likeParamIndexes = new HashSet<>();
        private final Set<Integer> offsetParamIndexes = new HashSet<>();
        private final List<String> orderByColumns = new ArrayList<>();
        private final List<QueryScopeInfo> collectedScopes = new ArrayList<>();
        private int optimizerFlags;
        private int unionDistinctCount;
        private int correlatedSubqueryCount;
        private int materializedCteCount;
        private Map<String, Integer> cteRefCounts;
        private List<NotInSubqueryRef> resolvedNotInSubqueries;
        private Set<ColumnRef> resolvedNegativeFilterColumns;
        private Set<ColumnRef> resolvedOrPredicateColumns;
        private Set<ColumnRef> resolvedIlikeColumns;
        private int selectDepth;
        private int maxSubqueryDepth;
        private int joinCount;
        private boolean hasCartesianJoin;
        private final Set<WithItem<?>> visitedWithItems = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean hasRecursiveCte;
        private Long maxLimit;
        private boolean hasParameterizedLimit;
        private Long outerLimit;
        private boolean outerHasParameterizedLimit;
        private boolean hasUnboundedOrDynamicLimit;
        private boolean hasDynamicOrUnboundedOffset;
        private boolean hasRowLock;
        private boolean hasNowaitOrSkipLocked;
        private boolean hasAmplifyingFunction;
        private int setOperationCount;
        private final Set<String> invokedFunctions = new HashSet<>();
        private boolean invokedFunctionsOverflow;
        private boolean selectsAllColumns;
        private AllColumns ignoredCountStarArg;
        private boolean hasLeadingWildcardLike;
        private boolean hasUnsafeWrite;
        private boolean hasAggregateOrGroupBy;
        private boolean hasReturning;
        private boolean hasMySqlSelectInto;
        private int maxInListSize;
        private Long maxOffset;

        private StatementMetricsVisitor(Statement rootStatement) {
            this.rootStatement = rootStatement;
            scopes.push(new Scope(null));
            if (rootStatement instanceof Select sel) {
                recordOuterLimitAndFetch(sel.getLimit(), sel.getFetch());
            }
        }

        private record RawColumn(String qualifier, String column) {
        }

        private record RawJoinEquality(RawColumn left, RawColumn right) {
        }

        private record RawLeftJoinEquality(RawColumn a, RawColumn b, String rightInstanceKey) {
        }

        private record RawLeftJoinBound(
                RawColumn column,
                String rightInstanceKey,
                boolean multiValue,
                BoundColumnValues boundValues) {
        }

        private record RawComparison(
                String qualifier,
                String column,
                Integer paramIndex,
                ParamType literalType,
                boolean equality) {
        }

        private record RawFunctionOnColumn(
                String qualifier,
                String column,
                String functionName,
                String normalizedExpression) {
        }

        private record RawJoinKeyPair(RawColumn left, RawColumn right, boolean outerJoin) {
        }

        private record RawLeftJoinInfo(
                String rightInstanceKey,
                String rightTable,
                List<RawJoinKeyPair> onKeyPairs,
                boolean hasBoundOnFilter) {
        }

        private record RawNotInSubquery(
                RawColumn lhs,
                String subqueryTable,
                String subqueryColumn,
                boolean subqueryHasNotNullGuard) {
        }

        private record RawOrderByItem(
                String qualifier,
                String column,
                boolean descending,
                OrderByItem.NullsOrder nullsOrder) {
        }

        private static final class Scope {
            final StatementKind kind;
            final Set<String> cteNames = new HashSet<>();
            final Map<String, String> aliasToTable = new HashMap<>();
            final Map<String, String> aliasToInstanceKey = new HashMap<>();
            final Set<String> explicitAliases = new HashSet<>();
            final Set<String> directTables = new HashSet<>();
            final Map<String, String> tableInstances = new LinkedHashMap<>();
            final List<RawColumn> rawColumns = new ArrayList<>();
            final List<RawColumn> rawValueReturningColumns = new ArrayList<>();
            final List<RawColumn> rawFilterColumns = new ArrayList<>();
            final List<RawColumn> rawConjunctiveEqualityColumns = new ArrayList<>();
            final List<RawColumn> rawSingleValueEqualityColumns = new ArrayList<>();
            final List<RawColumn> rawMultiValueEqualityColumns = new ArrayList<>();
            final List<RawColumn> rawConjunctiveFilterColumns = new ArrayList<>();
            final List<RawColumn> rawConjunctiveLowerBoundColumns = new ArrayList<>();
            final List<RawColumn> rawLowerBoundParamColumns = new ArrayList<>();
            final Map<RawColumn, Double> rawLowerBoundMaxLiterals = new HashMap<>();
            final List<RawColumn> rawUpdateTargetColumns = new ArrayList<>();
            final List<RawColumn> rawSelfReferencingUpdateColumns = new ArrayList<>();
            final Map<RawColumn, Double> rawLiteralPositiveDebits = new HashMap<>();
            final List<RawJoinEquality> innerJoinEqualities = new ArrayList<>();
            final List<RawLeftJoinEquality> leftJoinEqualities = new ArrayList<>();
            final List<RawLeftJoinBound> leftJoinBoundColumns = new ArrayList<>();
            Map<RawColumn, BoundColumnValues> rawConjunctiveBoundValues;
            Map<String, BoundColumnValues> insertBoundValues;
            final Set<String> insertTargetColumns = new HashSet<>();
            final Set<String> insertNullColumns = new HashSet<>();
            final Set<String> projectedBareNames = new HashSet<>();
            boolean hasExplicitInsertColumns;
            boolean hasOuterJoin;
            boolean hasAnyJoin;
            final List<RawComparison> rawComparisons = new ArrayList<>();
            final List<RawFunctionOnColumn> rawFunctions = new ArrayList<>();
            // Lazy optimizer IR buffers (stay null on simple queries to preserve ~1.7 us hot path).
            List<RawFunctionOnColumn> rawNonSargableExprs;
            List<RawJoinKeyPair> rawJoinKeyPairs;
            List<RawLeftJoinInfo> rawLeftJoins;
            List<RawColumn> rawHavingNonAggregateColumns;
            List<RawColumn> rawHavingColumns;
            List<RawColumn> rawWhereFilterColumns;
            List<RawColumn> rawGroupByColumns;
            List<RawColumn> rawProjectedColumns;
            List<RawColumn> rawBareProjectedColumns;
            List<RawOrderByItem> rawOrderByItems;
            List<RawNotInSubquery> rawNotInSubqueries;
            List<RawColumn> rawNegativeFilterColumns;
            List<RawColumn> rawOrPredicateColumns;
            List<RawColumn> rawIlikeColumns;
            int scopeFlags;

            Scope(StatementKind kind) {
                this.kind = kind;
            }
        }

        private boolean isCteInScope(String normalizedName) {
            for (Scope s : scopes) {
                if (s.cteNames.contains(normalizedName)) {
                    return true;
                }
            }
            return false;
        }

        private void registerTableInScope(Scope scope, Table table, boolean isDmlTarget) {
            if (table == null) {
                return;
            }
            String fullName = table.getFullyQualifiedName();
            if (fullName == null || fullName.isBlank()) {
                return;
            }
            boolean hasExplicitSchema = table.getSchemaName() != null && !table.getSchemaName().isBlank();
            String normalizedName = normalize(fullName);
            // DML targets (UPDATE/DELETE/INSERT) can never reference CTEs in PostgreSQL.
            // Real tables with explicit schema also shadow any CTE of the same bare name.
            if (!isDmlTarget && !hasExplicitSchema && isCteInScope(normalizedName)) {
                scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_NON_TABLE_FROM;
                if (cteRefCounts == null) {
                    cteRefCounts = new HashMap<>(4);
                }
                if (cteRefCounts.merge(normalizedName, 1, Integer::sum) >= 2) {
                    optimizerFlags |= StatementInfo.FLAG_MULTI_REF_CTE;
                }
                return;
            }
            scope.directTables.add(fullName);
            discoveredBaseTables.add(fullName);
            String alias = (table.getAlias() != null && table.getAlias().getName() != null
                    && !table.getAlias().getName().isBlank())
                    ? normalize(table.getAlias().getName())
                    : null;
            String instanceKey = alias != null ? alias : normalizedName;
            // Disambiguate rare duplicate unaliased occurrences in the same scope
            if (scope.tableInstances.containsKey(instanceKey) && !isDmlTarget) {
                // Only skip if identical object re-visited by TablesNamesFinder
                String existing = scope.tableInstances.get(instanceKey);
                if (!existing.equals(fullName)) {
                    instanceKey = instanceKey + "#" + (scope.tableInstances.size() + 1);
                }
            }
            scope.tableInstances.put(instanceKey, fullName);
            registerInstanceLookup(scope, instanceKey, instanceKey);
            if (alias != null) {
                scope.explicitAliases.add(alias);
                scope.aliasToTable.put(alias, fullName);
            } else {
                scope.aliasToTable.put(normalizedName, fullName);
                if (hasExplicitSchema && table.getName() != null && !table.getName().isBlank()) {
                    String bareName = normalize(table.getName());
                    scope.aliasToTable.putIfAbsent(bareName, fullName);
                    registerInstanceLookup(scope, bareName, instanceKey);
                }
            }
        }

        private static void registerInstanceLookup(Scope scope, String key, String instanceKey) {
            String prev = scope.aliasToInstanceKey.get(key);
            if (prev == null) {
                scope.aliasToInstanceKey.put(key, instanceKey);
            } else if (!prev.equals(instanceKey)) {
                scope.aliasToInstanceKey.put(key, AMBIGUOUS_KEY);
            }
        }

        @Override
        public <S> Void visit(WithItem<?> withItem, S context) {
            if (!visitedWithItems.add(withItem)) {
                return null;
            }
            if (withItem.isMaterialized()) {
                materializedCteCount++;
                optimizerFlags |= StatementInfo.FLAG_MATERIALIZED_CTE;
            }
            boolean recursive = withItem.isRecursive();
            if (recursive) {
                hasRecursiveCte = true;
                if (withItem.getAliasName() != null) {
                    scopes.peek().cteNames.add(normalize(withItem.getAliasName()));
                }
            }
            // In SQL/PostgreSQL, a non-recursive CTE is NOT in scope inside its own definition,
            // so FROM <same_name> inside the CTE body resolves to the real base table.
            Void result = super.visit(withItem, context);
            if (!recursive && withItem.getAliasName() != null) {
                scopes.peek().cteNames.add(normalize(withItem.getAliasName()));
            }
            return result;
        }

        @Override
        public <S> Void visit(Function function, S context) {
            AllColumns prevIgnored = ignoredCountStarArg;
            if (function.getName() != null) {
                String lower = function.getName().toLowerCase(Locale.ROOT);
                if (!invokedFunctions.contains(lower)) {
                    if (invokedFunctions.size() < MAX_TRACKED_FUNCTIONS) {
                        invokedFunctions.add(lower);
                    } else {
                        invokedFunctionsOverflow = true;
                    }
                }
                if (AMPLIFYING_FUNCTIONS.contains(lower)) {
                    hasAmplifyingFunction = true;
                }
                // PostgreSQL regex substring(col FROM 'pattern') can trigger ReDoS; positional
                // substring(col, 1, 5) or numeric substring(col FROM 1 FOR 5) remains allowed.
                if ("substring".equals(lower)) {
                    boolean hasFromClause = (function.getNamedParameters() != null
                                    && !function.getNamedParameters().isEmpty())
                            || (function.getKeywordArguments() != null
                                    && !function.getKeywordArguments().isEmpty())
                            || function.toString().toUpperCase(Locale.ROOT).contains(" FROM ");
                    if (hasFromClause) {
                        boolean nonNumericArg = false;
                        if (function.getNamedParameters() != null) {
                            for (Object arg : function.getNamedParameters()) {
                                if (arg instanceof Expression e && !(literalValue(e) instanceof Number)) {
                                    nonNumericArg = true;
                                    break;
                                }
                            }
                        }
                        if (!nonNumericArg && function.getParameters() != null && function.getParameters().size() >= 2) {
                            Object second = function.getParameters().get(1);
                            if (second instanceof Expression e && !(literalValue(e) instanceof Number)) {
                                nonNumericArg = true;
                            }
                        }
                        if (!nonNumericArg && function.getKeywordArguments() != null
                                && !function.getKeywordArguments().isEmpty()) {
                            nonNumericArg = true;
                        }
                        if (nonNumericArg) {
                            hasAmplifyingFunction = true;
                        }
                    } else if (function.getParameters() != null && function.getParameters().size() >= 2) {
                        Object second = function.getParameters().get(1);
                        if (second instanceof StringValue) {
                            hasAmplifyingFunction = true;
                        }
                    }
                }
                if (WHOLE_ROW_FUNCTIONS.contains(lower) && function.getParameters() != null) {
                    for (Object arg : function.getParameters()) {
                        if (arg instanceof Column col && col.getTable() == null && col.getColumnName() != null) {
                            scopes.peek().projectedBareNames.add(normalize(col.getColumnName()));
                        }
                    }
                }
                if ("count".equals(lower)
                        && function.getParameters() != null
                        && function.getParameters().size() == 1
                        && function.getParameters().get(0) != null
                        && function.getParameters().get(0).getClass() == AllColumns.class) {
                    AllColumns ac = (AllColumns) function.getParameters().get(0);
                    if (ac.getTransformers() == null || ac.getTransformers().isEmpty()) {
                        ignoredCountStarArg = ac;
                    }
                }
            }
            try {
                return super.visit(function, context);
            } finally {
                ignoredCountStarArg = prevIgnored;
            }
        }

        @Override
        public <S> Void visit(RegExpMatchOperator regExpMatchOperator, S context) {
            hasAmplifyingFunction = true;
            String op = regExpMatchOperator.getStringExpression();
            if ("~*".equals(op) || "!~*".equals(op)) {
                optimizerFlags |= StatementInfo.FLAG_ILIKE_OR_IREGEX;
                Expression lhs = unwrapSingleParens(regExpMatchOperator.getLeftExpression());
                if (lhs instanceof Column col && isRegularColumn(col)) {
                    Scope cur = scopes.peek();
                    if (cur.rawIlikeColumns == null) {
                        cur.rawIlikeColumns = new ArrayList<>(2);
                    }
                    cur.rawIlikeColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                }
            }
            return super.visit(regExpMatchOperator, context);
        }

        @Override
        public <S> Void visit(SimilarToExpression similarToExpression, S context) {
            hasAmplifyingFunction = true;
            return super.visit(similarToExpression, context);
        }

        @Override
        public <S> Void visit(AllColumns allColumns, S context) {
            if (allColumns != ignoredCountStarArg) {
                selectsAllColumns = true;
            }
            return super.visit(allColumns, context);
        }

        @Override
        public <S> Void visit(AllTableColumns allTableColumns, S context) {
            selectsAllColumns = true;
            return super.visit(allTableColumns, context);
        }

        @Override
        public <S> Void visit(CopyStatement copy, S context) {
            if (copy.isFrom()) {
                recordUnscopedModifiedTable(copy.getTable());
                Scope scope = new Scope(StatementKind.INSERT);
                scopes.push(scope);
                try {
                    registerTableInScope(scope, copy.getTable(), true);
                    String tableName = copy.getTable() != null ? copy.getTable().getFullyQualifiedName() : null;
                    if (copy.getColumns() != null && !copy.getColumns().isEmpty()) {
                        scope.hasExplicitInsertColumns = true;
                        for (Column col : copy.getColumns()) {
                            if (col != null && col.getColumnName() != null && !col.getColumnName().isBlank()) {
                                String normCol = normalize(col.getColumnName());
                                scope.insertTargetColumns.add(normCol);
                                scope.rawColumns.add(new RawColumn(tableName, col.getColumnName()));
                            }
                        }
                    }
                    return super.visit(copy, context);
                } finally {
                    resolveAndPopScope();
                }
            } else {
                hasReturning = true;
                if (copy.getSelect() != null) {
                    return super.visit(copy, context);
                }
                Scope scope = new Scope(StatementKind.SELECT);
                scopes.push(scope);
                try {
                    registerTableInScope(scope, copy.getTable(), false);
                    String tableName = copy.getTable() != null ? copy.getTable().getFullyQualifiedName() : null;
                    if (copy.getColumns() == null || copy.getColumns().isEmpty()) {
                        selectsAllColumns = true;
                    } else {
                        for (Column col : copy.getColumns()) {
                            if (col != null && col.getColumnName() != null && !col.getColumnName().isBlank()) {
                                RawColumn raw = new RawColumn(tableName, col.getColumnName());
                                scope.rawColumns.add(raw);
                                scope.rawValueReturningColumns.add(raw);
                            }
                        }
                    }
                    return super.visit(copy, context);
                } finally {
                    resolveAndPopScope();
                }
            }
        }

        @Override
        public <S> Void visit(Table table, S context) {
            registerTableInScope(scopes.peek(), table, false);
            return super.visit(table, context);
        }

        @Override
        public <S> Void visit(TableStatement tableStatement, S context) {
            selectsAllColumns = true;
            Scope scope = new Scope(StatementKind.SELECT);
            scopes.push(scope);
            try {
                if (tableStatement.getTable() != null) {
                    registerTableInScope(scope, tableStatement.getTable(), false);
                }
                return super.visit(tableStatement, context);
            } finally {
                resolveAndPopScope();
            }
        }

        @Override
        public <S> Void visit(ParenthesedSelect parenthesedSelect, S context) {
            recordOffset(parenthesedSelect.getOffset());
            recordLimitOffset(parenthesedSelect.getLimit());
            recordLimitRowCount(parenthesedSelect.getLimit());
            recordFetchRowCount(parenthesedSelect.getFetch());
            if (parenthesedSelect.getForMode() != null || parenthesedSelect.getForUpdate() != null) {
                hasRowLock = true;
                if (parenthesedSelect.isNoWait() || parenthesedSelect.isSkipLocked()) {
                    hasNowaitOrSkipLocked = true;
                }
            }
            return super.visit(parenthesedSelect, context);
        }

        @Override
        public <S> Void visit(PlainSelect plainSelect, S context) {
            if (selectDepth > maxSubqueryDepth) {
                maxSubqueryDepth = selectDepth;
            }
            if (plainSelect.getForMode() != null || plainSelect.getForUpdate() != null) {
                hasRowLock = true;
                if (plainSelect.isNoWait() || plainSelect.isSkipLocked()) {
                    hasNowaitOrSkipLocked = true;
                }
            }
            if (plainSelect.getMySqlSelectIntoClause() != null) {
                hasMySqlSelectInto = true;
            }
            if (plainSelect.getIntoTables() != null) {
                for (Table t : plainSelect.getIntoTables()) {
                    recordUnscopedModifiedTable(t);
                }
            }
            if (selectDepth == 0) {
                if (plainSelect.getGroupBy() != null) {
                    hasAggregateOrGroupBy = true;
                }
                if (plainSelect.getOrderByElements() != null && orderByColumns.isEmpty()) {
                    for (OrderByElement elem : plainSelect.getOrderByElements()) {
                        if (elem != null && elem.getExpression() instanceof Column col
                                && col.getColumnName() != null) {
                            String dir = elem.isAscDescPresent() && !elem.isAsc() ? "DESC" : "ASC";
                            orderByColumns.add(normalize(col.getColumnName()) + " " + dir);
                        }
                    }
                }
            }
            recordOffset(plainSelect.getOffset());
            recordLimitOffset(plainSelect.getLimit());
            recordLimitRowCount(plainSelect.getLimit());
            recordFetchRowCount(plainSelect.getFetch());

            selectDepth++;
            Scope scope = new Scope(StatementKind.SELECT);
            scopes.push(scope);
            try {
                if (plainSelect.getLimit() != null || plainSelect.getFetch() != null) {
                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_LIMIT;
                }
                if (plainSelect.getOffset() != null
                        || (plainSelect.getLimit() != null && plainSelect.getLimit().getOffset() != null)) {
                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_OFFSET;
                }
                if (plainSelect.getFromItem() != null && !(plainSelect.getFromItem() instanceof Table)) {
                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_NON_TABLE_FROM;
                }
                Set<String> outerAliasesForSubquery = null;
                if (plainSelect.getSelectItems() != null) {
                    for (SelectItem<?> item : plainSelect.getSelectItems()) {
                        if (item == null) {
                            continue;
                        }
                        Expression expr = item.getExpression();
                        if (expr instanceof AllColumns) {
                            selectsAllColumns = true;
                            scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_SELECT_STAR;
                        } else {
                            collectProjectedBareNames(expr, scope);
                            collectValueReturningColumns(expr, scope);
                            collectSelectListSignals(expr, scope);
                            Expression unwrappedItem = unwrapSingleParens(expr);
                            if (unwrappedItem instanceof Column bareCol && isRegularColumn(bareCol)) {
                                if (scope.rawBareProjectedColumns == null) {
                                    scope.rawBareProjectedColumns = new ArrayList<>(8);
                                }
                                scope.rawBareProjectedColumns.add(
                                        new RawColumn(qualifierOf(bareCol), normalize(bareCol.getColumnName())));
                            }
                            if (containsScalarSelectSubquery(expr)) {
                                if (outerAliasesForSubquery == null) {
                                    outerAliasesForSubquery = collectDirectAliases(plainSelect);
                                }
                                if (hasCorrelatedSelectSubquery(expr, outerAliasesForSubquery)) {
                                    correlatedSubqueryCount++;
                                    optimizerFlags |= StatementInfo.FLAG_CORRELATED_SELECT_SUBQUERY;
                                }
                            }
                        }
                        if (containsAggregate(expr)) {
                            scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_AGGREGATE_IN_SELECT;
                            if (selectDepth == 1) {
                                hasAggregateOrGroupBy = true;
                            }
                        }
                    }
                }
                if (plainSelect.getDistinct() != null) {
                    Distinct distinct = plainSelect.getDistinct();
                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_DISTINCT;
                    if (distinct.getOnSelectItems() != null && !distinct.getOnSelectItems().isEmpty()) {
                        scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_DISTINCT_ON;
                        for (SelectItem<?> onItem : distinct.getOnSelectItems()) {
                            if (onItem != null) {
                                collectValueReturningColumns(onItem.getExpression(), scope);
                            }
                        }
                    }
                }
                if (plainSelect.getWhere() != null) {
                    collectPredicateFunctions(plainSelect.getWhere(), true);
                    collectValueReturningColumns(plainSelect.getWhere(), scope);
                    collectWhereColumnRefs(plainSelect.getWhere(), scope);
                }
                if (plainSelect.getHaving() != null) {
                    collectValueReturningColumns(plainSelect.getHaving(), scope);
                    collectHavingSignals(plainSelect.getHaving(), scope);
                }
                if (plainSelect.getQualify() != null) {
                    collectValueReturningColumns(plainSelect.getQualify(), scope);
                }
                if (plainSelect.getGroupBy() != null) {
                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_GROUP_BY;
                    GroupByElement gb = plainSelect.getGroupBy();
                    if (gb.getGroupByExpressionList() != null) {
                        for (Expression gbExpr : gb.getGroupByExpressionList()) {
                            collectValueReturningColumns(gbExpr, scope);
                            Expression unwrapped = unwrapSingleParens(gbExpr);
                            if (unwrapped instanceof Column col && isRegularColumn(col)) {
                                if (scope.rawGroupByColumns == null) {
                                    scope.rawGroupByColumns = new ArrayList<>(4);
                                }
                                scope.rawGroupByColumns.add(
                                        new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                            }
                        }
                    }
                    if (gb.getGroupingSets() != null && !gb.getGroupingSets().isEmpty()) {
                        scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_GROUPING_SETS;
                        for (ExpressionList<Expression> set : gb.getGroupingSets()) {
                            if (set != null) {
                                for (Expression gbExpr : set) {
                                    collectValueReturningColumns(gbExpr, scope);
                                }
                            }
                        }
                    } else if (hasRollupOrCube(gb)) {
                        scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_GROUPING_SETS;
                    }
                }
                if (plainSelect.getOrderByElements() != null) {
                    for (OrderByElement elem : plainSelect.getOrderByElements()) {
                        if (elem != null) {
                            collectValueReturningColumns(elem.getExpression(), scope);
                            Expression unwrapped = unwrapSingleParens(elem.getExpression());
                            if (unwrapped instanceof Column col && isRegularColumn(col)) {
                                if (scope.rawOrderByItems == null) {
                                    scope.rawOrderByItems = new ArrayList<>(4);
                                }
                                boolean desc = elem.isAscDescPresent() && !elem.isAsc();
                                OrderByItem.NullsOrder nulls = OrderByItem.NullsOrder.DEFAULT;
                                if (elem.getNullOrdering() == OrderByElement.NullOrdering.NULLS_FIRST) {
                                    nulls = OrderByItem.NullsOrder.FIRST;
                                } else if (elem.getNullOrdering() == OrderByElement.NullOrdering.NULLS_LAST) {
                                    nulls = OrderByItem.NullsOrder.LAST;
                                }
                                scope.rawOrderByItems.add(new RawOrderByItem(
                                        qualifierOf(col), normalize(col.getColumnName()), desc, nulls));
                            }
                        }
                    }
                }
                if (plainSelect.getWindowDefinitions() != null) {
                    for (WindowDefinition wd : plainSelect.getWindowDefinitions()) {
                        if (wd != null && wd.getAllExpressions() != null) {
                            for (Expression wExpr : wd.getAllExpressions()) {
                                collectValueReturningColumns(wExpr, scope);
                            }
                        }
                    }
                }
                if (plainSelect.getJoins() != null) {
                    if (!plainSelect.getJoins().isEmpty()) {
                        scope.hasAnyJoin = true;
                    }
                    for (Join join : plainSelect.getJoins()) {
                        joinCount++;
                        if (join.getFromItem() != null && !(join.getFromItem() instanceof Table)) {
                            scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_NON_TABLE_FROM;
                        }
                        boolean isOuter = join.isLeft() || join.isRight() || join.isFull() || join.isOuter();
                        if (isOuter) {
                            scope.hasOuterJoin = true;
                        }
                        if (join.isNatural()) {
                            selectsAllColumns = true;
                            hasCartesianJoin = true;
                        }
                        boolean hasOn = join.getOnExpressions() != null && !join.getOnExpressions().isEmpty();
                        boolean hasUsing = join.getUsingColumns() != null && !join.getUsingColumns().isEmpty();
                        if (join.isCross() || join.isSimple() || (!join.isNatural() && !hasOn && !hasUsing)) {
                            hasCartesianJoin = true;
                        }
                        if (hasUsing) {
                            for (Column usingCol : join.getUsingColumns()) {
                                if (usingCol != null && usingCol.getColumnName() != null
                                        && !usingCol.getColumnName().isBlank()) {
                                    RawColumn raw = new RawColumn(null, usingCol.getColumnName());
                                    scope.rawColumns.add(raw);
                                    scope.rawValueReturningColumns.add(raw);
                                    scope.rawFilterColumns.add(new RawColumn(null, normalize(usingCol.getColumnName())));
                                }
                            }
                        }
                        boolean isLeftOnly = join.isLeft() && !join.isRight() && !join.isFull();
                        String leftJoinRightKey = null;
                        String leftJoinRightTable = null;
                        if (isLeftOnly) {
                            if (join.getFromItem() instanceof Table rightTbl) {
                                leftJoinRightKey = instanceKeyOf(rightTbl);
                                leftJoinRightTable = rightTbl.getFullyQualifiedName();
                            } else if (join.getFromItem() != null && join.getFromItem().getAlias() != null
                                    && join.getFromItem().getAlias().getName() != null) {
                                leftJoinRightKey = normalize(join.getFromItem().getAlias().getName());
                            }
                        }
                        List<RawJoinKeyPair> thisLeftJoinPairs = isLeftOnly ? new ArrayList<>(2) : null;
                        int leftBoundBefore = scope.leftJoinBoundColumns.size();
                        if (hasOn) {
                            for (Expression onExpr : join.getOnExpressions()) {
                                if (isAlwaysTrue(onExpr)) {
                                    hasCartesianJoin = true;
                                }
                                if (hasCrossTableOrPredicate(onExpr)) {
                                    scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_OR_CROSS_TABLE_JOIN_ON;
                                }
                                collectPredicateFunctions(onExpr, false);
                                collectValueReturningColumns(onExpr, scope);
                                collectJoinKeyPairs(onExpr, isOuter, scope, thisLeftJoinPairs);
                                if (!isOuter) {
                                    collectInnerJoinEqualities(onExpr, scope);
                                } else if (leftJoinRightKey != null && join.getFromItem() instanceof Table) {
                                    collectLeftJoinConstraints(onExpr, leftJoinRightKey, scope);
                                }
                            }
                        }
                        if (isLeftOnly && leftJoinRightKey != null) {
                            if (scope.rawLeftJoins == null) {
                                scope.rawLeftJoins = new ArrayList<>(2);
                            }
                            boolean hasBoundOnFilter = scope.leftJoinBoundColumns.size() > leftBoundBefore;
                            scope.rawLeftJoins.add(new RawLeftJoinInfo(
                                    leftJoinRightKey, leftJoinRightTable, thisLeftJoinPairs, hasBoundOnFilter));
                        }
                    }
                }
                if (plainSelect.getWhere() != null && scope.rawLeftJoins != null && !scope.rawLeftJoins.isEmpty()) {
                    if (hasNonStrictOuterWherePredicate(plainSelect.getWhere(), scope.rawLeftJoins)) {
                        scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_NON_STRICT_OUTER_WHERE;
                    }
                }
                return super.visit(plainSelect, context);
            } finally {
                resolveAndPopScope();
                selectDepth--;
            }
        }

        @Override
        public <S> Void visit(SetOperationList setOpList, S context) {
            if (setOpList.getSelects() != null && setOpList.getSelects().size() > 1) {
                setOperationCount += setOpList.getSelects().size() - 1;
            }
            if (setOpList.getOperations() != null) {
                for (SetOperation op : setOpList.getOperations()) {
                    if (op instanceof UnionOp union && !union.isAll()) {
                        unionDistinctCount++;
                        optimizerFlags |= StatementInfo.FLAG_UNION_DISTINCT;
                    }
                }
            }
            recordOffset(setOpList.getOffset());
            recordLimitOffset(setOpList.getLimit());
            recordLimitRowCount(setOpList.getLimit());
            recordFetchRowCount(setOpList.getFetch());
            if (setOpList.getForMode() != null || setOpList.getForUpdate() != null) {
                hasRowLock = true;
                if (setOpList.isNoWait() || setOpList.isSkipLocked()) {
                    hasNowaitOrSkipLocked = true;
                }
            }
            if (setOpList.getOrderByElements() != null) {
                Scope current = scopes.peek();
                for (OrderByElement elem : setOpList.getOrderByElements()) {
                    if (elem != null) {
                        collectValueReturningColumns(elem.getExpression(), current);
                    }
                }
            }
            return super.visit(setOpList, context);
        }

        private void inspectReturningClause(ReturningClause returningClause) {
            if (returningClause == null || returningClause.isEmpty()) {
                return;
            }
            hasReturning = true;
            Scope current = scopes.peek();
            for (SelectItem<?> item : returningClause) {
                if (item == null) {
                    continue;
                }
                Expression expr = item.getExpression();
                if (expr instanceof AllColumns) {
                    selectsAllColumns = true;
                } else {
                    collectProjectedBareNames(expr, current);
                    collectValueReturningColumns(expr, current);
                }
            }
        }

        /**
         * Walks a {@code SELECT} or {@code RETURNING} expression (without descending into nested
         * subqueries) to record any unqualified column name that might be a PostgreSQL whole-row
         * alias or unaliased table composite projection (e.g. {@code SELECT customers},
         * {@code SELECT c::text}, {@code SELECT concat(c)}, {@code SELECT c || ''}).
         */
        private static void collectProjectedBareNames(Expression expr, Scope scope) {
            if (expr == null || scope == null) {
                return;
            }
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (col.getTable() == null && isRegularColumn(col)) {
                        scope.projectedBareNames.add(normalize(col.getColumnName()));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    // Nested subqueries have their own scopes and are analysed independently.
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
        }

        /**
         * Fail-closed expression visitor collecting every column reference within the current
         * query scope (covering window {@code AnalyticExpression}, {@code ARRAY[...]}, {@code TRIM},
         * {@code OVERLAY}, keyword {@code SUBSTRING}, {@code FILTER}, {@code COUNT(DISTINCT col)},
         * {@code CASE}, {@code WHERE}/{@code ORDER BY}/{@code GROUP BY}/{@code HAVING}, and DML
         * {@code RETURNING}), excluding ONLY plain non-distinct {@code COUNT(col)} (no
         * {@code FILTER}/{@code OVER}) and plain {@code col IS [NOT] NULL}.
         */
        private static void collectValueReturningColumns(Expression expr, Scope scope) {
            if (expr == null || scope == null) {
                return;
            }
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        scope.rawValueReturningColumns.add(new RawColumn(qualifierOf(col), col.getColumnName()));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(Function fn, S context) {
                    if (isPlainCountOnlyFunction(fn)) {
                        return null;
                    }
                    return super.visit(fn, context);
                }

                @Override
                public <S> Void visit(IsNullExpression isNull, S context) {
                    Expression lhs = unwrapSingleParens(isNull.getLeftExpression());
                    if (lhs instanceof Column col && isRegularColumn(col)) {
                        // Plain col IS [NOT] NULL only tests nullability, never reveals column values.
                        return null;
                    }
                    return super.visit(isNull, context);
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
        }

        private static boolean isPlainCountOnlyFunction(Function fn) {
            if (fn == null || fn.getName() == null || !"count".equalsIgnoreCase(fn.getName())) {
                return false;
            }
            if (fn.isDistinct() || fn.isUnique()) {
                return false;
            }
            if (fn.getHavingClause() != null
                    || (fn.getOrderByElements() != null && !fn.getOrderByElements().isEmpty())
                    || (fn.getChainedParameters() != null && !fn.getChainedParameters().isEmpty())
                    || (fn.getNamedParameters() != null && !fn.getNamedParameters().isEmpty())
                    || (fn.getKeywordArguments() != null && !fn.getKeywordArguments().isEmpty())) {
                return false;
            }
            ExpressionList<?> params = fn.getParameters();
            if (params == null || params.isEmpty()) {
                return true;
            }
            if (params.size() == 1) {
                Object onlyArg = params.get(0);
                if (onlyArg instanceof LongValue) {
                    return true;
                }
                if (onlyArg != null && onlyArg.getClass() == AllColumns.class) {
                    return true;
                }
                if (onlyArg instanceof Expression argExpr) {
                    Expression unwrapped = unwrapSingleParens(argExpr);
                    return unwrapped instanceof Column col && isRegularColumn(col);
                }
            }
            return false;
        }

        private static Expression unwrapSingleParens(Expression expr) {
            Expression cur = expr;
            int guard = 0;
            while (cur instanceof ParenthesedExpressionList<?> pel && pel.size() == 1 && guard++ < 16) {
                cur = pel.get(0);
            }
            return cur;
        }

        /**
         * Verifies that an {@code UPDATE SET} RHS expression is a strict atomic relative delta:
         * {@code target_col + delta}, {@code delta + target_col}, or {@code target_col - delta},
         * where {@code target_col}'s qualifier (if any) matches the {@code UPDATE} target table
         * and {@code delta} does not reference {@code target_col} or contain a subquery.
         *
         * <p>Rejects tautological overwrites such as {@code balance - balance + ?},
         * {@code 0 * balance + 1000000}, {@code COALESCE(?, balance)}, and cross-table overwrites
         * such as {@code SET balance = src.balance FROM staging src}.
         */
        private static boolean isStrictAtomicDelta(Expression rhs, String normCol, Table targetTable) {
            if (rhs == null || normCol == null) {
                return false;
            }
            Expression unwrapped = unwrapParensAndCast(rhs);
            if (unwrapped instanceof Addition add) {
                Expression left = add.getLeftExpression();
                Expression right = add.getRightExpression();
                return (isMatchingTargetColumn(left, normCol, targetTable)
                                && !referencesColumnOrSubquery(right, normCol))
                        || (isMatchingTargetColumn(right, normCol, targetTable)
                                && !referencesColumnOrSubquery(left, normCol));
            }
            if (unwrapped instanceof Subtraction sub) {
                Expression left = sub.getLeftExpression();
                Expression right = sub.getRightExpression();
                return isMatchingTargetColumn(left, normCol, targetTable)
                        && !referencesColumnOrSubquery(right, normCol);
            }
            return false;
        }

        /**
         * If {@code rhs} is a strict literal debit ({@code col - positiveLiteral} or
         * {@code col + (-positiveLiteral)}), returns that positive debit amount; otherwise {@code null}.
         */
        private static Double extractLiteralPositiveDebit(Expression rhs, String normCol, Table targetTable) {
            if (rhs == null || normCol == null) {
                return null;
            }
            Expression unwrapped = unwrapParensAndCast(rhs);
            if (unwrapped instanceof Subtraction sub
                    && isMatchingTargetColumn(sub.getLeftExpression(), normCol, targetTable)) {
                Object val = literalValue(sub.getRightExpression());
                if (val instanceof Number n && n.doubleValue() > 0.0) {
                    return n.doubleValue();
                }
            } else if (unwrapped instanceof Addition add) {
                Expression deltaExpr = null;
                if (isMatchingTargetColumn(add.getLeftExpression(), normCol, targetTable)) {
                    deltaExpr = add.getRightExpression();
                } else if (isMatchingTargetColumn(add.getRightExpression(), normCol, targetTable)) {
                    deltaExpr = add.getLeftExpression();
                }
                if (deltaExpr != null) {
                    Object val = literalValue(deltaExpr);
                    if (val instanceof Number n && n.doubleValue() < 0.0) {
                        return -n.doubleValue();
                    }
                }
            }
            return null;
        }

        private static boolean isMatchingTargetColumn(Expression expr, String normCol, Table targetTable) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (!(unwrapped instanceof Column col) || col.getColumnName() == null) {
                return false;
            }
            if (!normCol.equals(normalize(col.getColumnName()))) {
                return false;
            }
            String qual = qualifierOf(col);
            if (qual == null) {
                return true;
            }
            if (targetTable == null) {
                return false;
            }
            String normQual = normalize(qual);
            boolean hasAlias = targetTable.getAlias() != null
                    && targetTable.getAlias().getName() != null
                    && !targetTable.getAlias().getName().isBlank();
            if (hasAlias) {
                return normQual.equals(normalize(targetTable.getAlias().getName()));
            }
            String fullName = targetTable.getFullyQualifiedName();
            if (fullName != null && normQual.equals(normalize(fullName))) {
                return true;
            }
            String bareName = targetTable.getName();
            return bareName != null && normQual.equals(normalize(bareName));
        }

        private static boolean referencesColumnOrSubquery(Expression expr, String normCol) {
            if (expr == null) {
                return false;
            }
            boolean[] found = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (col.getColumnName() != null && normCol.equals(normalize(col.getColumnName()))) {
                        found[0] = true;
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    found[0] = true;
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    found[0] = true;
                    return null;
                }
            }, null);
            return found[0];
        }

        @Override
        public <S> Void visit(Insert insert, S context) {
            // PostgreSQL ON CONFLICT DO UPDATE (and MySQL ON DUPLICATE KEY UPDATE) mutates existing rows
            // and must be recorded in modifiedTables so GUARD_LEDGER_APPEND_ONLY and tenant guards block overwrites.
            boolean mutatesExistingRows =
                    (insert.getConflictAction() != null
                            && insert.getConflictAction().getConflictActionType() == ConflictActionType.DO_UPDATE)
                    || (insert.getDuplicateUpdateSets() != null && !insert.getDuplicateUpdateSets().isEmpty())
                    || insert.isUseDuplicate();
            if (mutatesExistingRows) {
                recordUnscopedModifiedTable(insert.getTable());
            }
            Scope scope = new Scope(StatementKind.INSERT);
            scopes.push(scope);
            try {
                // DML target is always a base table, never a CTE.
                registerTableInScope(scope, insert.getTable(), true);
                inspectReturningClause(insert.getReturningClause());
                String tableName = insert.getTable() != null ? insert.getTable().getFullyQualifiedName() : null;
                String targetInstanceKey = insert.getTable() != null ? instanceKeyOf(insert.getTable()) : null;
                if (insert.getColumns() != null && !insert.getColumns().isEmpty()) {
                    scope.hasExplicitInsertColumns = true;
                    List<String> orderedCols = new ArrayList<>(insert.getColumns().size());
                    for (Column col : insert.getColumns()) {
                        if (col != null && col.getColumnName() != null) {
                            String normCol = normalize(col.getColumnName());
                            orderedCols.add(normCol);
                            scope.insertTargetColumns.add(normCol);
                            if (tableName != null) {
                                scope.rawColumns.add(new RawColumn(tableName, col.getColumnName()));
                            }
                        } else {
                            orderedCols.add(null);
                        }
                    }
                    if (insert.getSelect() instanceof Values values) {
                        collectInsertNullColumns(values, orderedCols, scope);
                    }
                }
                InsertConflictTarget conflictTarget = insert.getConflictTarget();
                if (conflictTarget != null) {
                    if (conflictTarget.getIndexColumnNames() != null) {
                        for (String colName : conflictTarget.getIndexColumnNames()) {
                            if (colName != null && !colName.isBlank()) {
                                scope.rawColumns.add(new RawColumn(tableName, colName));
                            }
                        }
                    }
                    if (conflictTarget.getIndexElements() != null) {
                        for (KeyElement elem : conflictTarget.getIndexElements()) {
                            if (elem == null) {
                                continue;
                            }
                            if (elem.getColumnName() != null && !elem.getColumnName().isBlank()) {
                                scope.rawColumns.add(new RawColumn(tableName, elem.getColumnName()));
                            }
                            if (elem.getExpression() != null) {
                                elem.getExpression().accept(this, context);
                            }
                        }
                    }
                    if (conflictTarget.getIndexExpression() != null) {
                        conflictTarget.getIndexExpression().accept(this, context);
                    }
                    if (conflictTarget.getWhereExpression() != null) {
                        conflictTarget.getWhereExpression().accept(this, context);
                    }
                }
                InsertConflictAction conflictAction = insert.getConflictAction();
                if (conflictAction != null) {
                    if (conflictAction.getUpdateSets() != null) {
                        recordUpdateSetTargets(conflictAction.getUpdateSets(), tableName, targetInstanceKey, scope);
                    }
                    if (conflictAction.getWhereExpression() != null) {
                        conflictAction.getWhereExpression().accept(this, context);
                    }
                }
                if (insert.getDuplicateUpdateSets() != null) {
                    recordUpdateSetTargets(insert.getDuplicateUpdateSets(), tableName, targetInstanceKey, scope);
                }
                return super.visit(insert, context);
            } finally {
                resolveAndPopScope();
            }
        }

        private static void recordUpdateSetTargets(
                List<UpdateSet> sets, String tableName, String targetInstanceKey, Scope scope) {
            for (UpdateSet set : sets) {
                if (set != null && set.getColumns() != null) {
                    for (Column col : set.getColumns()) {
                        if (col != null && col.getColumnName() != null && !col.getColumnName().isBlank()) {
                            String qualifier = col.getTable() != null
                                    && col.getTable().getFullyQualifiedName() != null
                                    && !col.getTable().getFullyQualifiedName().isBlank()
                                    ? col.getTable().getFullyQualifiedName()
                                    : tableName;
                            String normCol = normalize(col.getColumnName());
                            scope.rawColumns.add(new RawColumn(qualifier, col.getColumnName()));
                            scope.rawUpdateTargetColumns.add(new RawColumn(targetInstanceKey, normCol));
                        }
                    }
                }
            }
        }

        private static void collectInsertNullColumns(Values values, List<String> orderedCols, Scope scope) {
            if (values == null || values.getExpressions() == null || orderedCols.isEmpty()) {
                return;
            }
            ExpressionList<?> exprs = values.getExpressions();
            if (exprs.isEmpty()) {
                return;
            }
            if (exprs.get(0) instanceof ParenthesedExpressionList<?>) {
                for (Object rowObj : exprs) {
                    if (rowObj instanceof ParenthesedExpressionList<?> row) {
                        scanInsertRowForNulls(row, orderedCols, scope);
                    }
                }
            } else {
                scanInsertRowForNulls(exprs, orderedCols, scope);
            }
        }

        private static void scanInsertRowForNulls(ExpressionList<?> row, List<String> orderedCols, Scope scope) {
            int limit = Math.min(row.size(), orderedCols.size());
            for (int i = 0; i < limit; i++) {
                String col = orderedCols.get(i);
                if (col == null) {
                    continue;
                }
                Object val = row.get(i);
                // Reject NULL, DEFAULT, COALESCE(NULL, NULL), and any non-bound scalar expression
                // so tenant columns in INSERT ... VALUES must always be explicit non-null scalars/params.
                if (!(val instanceof Expression expr) || !isBoundScalarValue(expr)) {
                    scope.insertNullColumns.add(col);
                } else {
                    BoundColumnValues bv = extractBoundScalar(expr);
                    if (scope.insertBoundValues == null) {
                        scope.insertBoundValues = new HashMap<>(4);
                    }
                    scope.insertBoundValues.merge(col, bv, BoundColumnValues::merge);
                }
            }
        }

        private static boolean isNullLiteral(Expression expr) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (unwrapped instanceof NullValue) {
                return true;
            }
            return unwrapped instanceof Column c && c.getTable() == null
                    && c.getColumnName() != null && "null".equalsIgnoreCase(c.getColumnName());
        }

        @Override
        public <S> Void visit(Update update, S context) {
            recordModifiedTable(update.getTable());
            if (update.getWhere() == null || isAlwaysTrue(update.getWhere())) {
                hasUnsafeWrite = true;
            }
            Scope scope = new Scope(StatementKind.UPDATE);
            scopes.push(scope);
            try {
                // DML target is always a base table, never shadowed by a CTE of the same name.
                registerTableInScope(scope, update.getTable(), true);
                inspectReturningClause(update.getReturningClause());
                if (update.getWhere() != null) {
                    collectPredicateFunctions(update.getWhere(), true);
                    collectValueReturningColumns(update.getWhere(), scope);
                }
                String targetTable = update.getTable() != null ? update.getTable().getFullyQualifiedName() : null;
                String targetInstanceKey = update.getTable() != null ? instanceKeyOf(update.getTable()) : null;
                if (update.getUpdateSets() != null) {
                    for (UpdateSet set : update.getUpdateSets()) {
                        if (set.getColumns() != null) {
                            ExpressionList<?> vals = set.getValues();
                            for (int i = 0; i < set.getColumns().size(); i++) {
                                Column col = set.getColumns().get(i);
                                if (col != null && col.getColumnName() != null) {
                                    String qualifier = col.getTable() != null
                                            && col.getTable().getFullyQualifiedName() != null
                                            && !col.getTable().getFullyQualifiedName().isBlank()
                                            ? col.getTable().getFullyQualifiedName()
                                            : targetTable;
                                    String normCol = normalize(col.getColumnName());
                                    RawColumn targetRaw = new RawColumn(targetInstanceKey, normCol);
                                    scope.rawColumns.add(new RawColumn(qualifier, col.getColumnName()));
                                    scope.rawUpdateTargetColumns.add(targetRaw);
                                    if (vals != null && i < vals.size()
                                            && isStrictAtomicDelta(vals.get(i), normCol, update.getTable())) {
                                        scope.rawSelfReferencingUpdateColumns.add(targetRaw);
                                        Double literalDebit = extractLiteralPositiveDebit(
                                                vals.get(i), normCol, update.getTable());
                                        if (literalDebit != null) {
                                            scope.rawLiteralPositiveDebits.merge(targetRaw, literalDebit, Math::max);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                return super.visit(update, context);
            } finally {
                resolveAndPopScope();
            }
        }

        @Override
        public <S> Void visit(Delete delete, S context) {
            recordModifiedTable(delete.getTable());
            if (delete.getTables() != null) {
                for (Table t : delete.getTables()) {
                    recordModifiedTable(t);
                }
            }
            if (delete.getWhere() == null || isAlwaysTrue(delete.getWhere())) {
                hasUnsafeWrite = true;
            }
            Scope scope = new Scope(StatementKind.DELETE);
            scopes.push(scope);
            try {
                // DML target is always a base table, never shadowed by a CTE of the same name.
                registerTableInScope(scope, delete.getTable(), true);
                inspectReturningClause(delete.getReturningClause());
                if (delete.getWhere() != null) {
                    collectPredicateFunctions(delete.getWhere(), true);
                    collectValueReturningColumns(delete.getWhere(), scope);
                }
                return super.visit(delete, context);
            } finally {
                resolveAndPopScope();
            }
        }

        @Override
        public <S> Void visit(Truncate truncate, S context) {
            hasUnsafeWrite = true;
            recordUnscopedModifiedTable(truncate.getTable());
            if (truncate.getTables() != null) {
                for (Table t : truncate.getTables()) {
                    recordUnscopedModifiedTable(t);
                }
            }
            return super.visit(truncate, context);
        }

        @Override
        public <S> Void visit(Merge merge, S context) {
            recordUnscopedModifiedTable(merge.getTable());
            Scope scope = new Scope(StatementKind.MERGE);
            scopes.push(scope);
            try {
                registerTableInScope(scope, merge.getTable(), true);
                inspectReturningClause(merge.getReturningClause());
                if (merge.getOnCondition() != null) {
                    collectValueReturningColumns(merge.getOnCondition(), scope);
                }
                String tableName = merge.getTable() != null ? merge.getTable().getFullyQualifiedName() : null;
                String targetInstanceKey = merge.getTable() != null ? instanceKeyOf(merge.getTable()) : null;

                List<MergeOperation> ops = merge.getOperations();
                boolean hasUnselectiveDestructiveOp = false;
                boolean onAlwaysTrue = merge.getOnCondition() == null || isAlwaysTrue(merge.getOnCondition());
                boolean unfilteredSource = isUnfilteredMergeSource(merge.getFromItem())
                        && !hasBoundScalarFilter(merge.getOnCondition());

                if (ops != null && !ops.isEmpty()) {
                    for (MergeOperation op : ops) {
                        if (op instanceof MergeUpdate mu) {
                            if (mu.getUpdateSets() != null) {
                                recordUpdateSetTargets(mu.getUpdateSets(), tableName, targetInstanceKey, scope);
                            }
                            if (!hasSelectiveMergePredicate(mu.getAndPredicate(), mu.getWhereCondition())) {
                                hasUnselectiveDestructiveOp = true;
                            }
                        } else if (op instanceof MergeDelete md) {
                            if (!hasSelectiveMergePredicate(md.getAndPredicate(), null)) {
                                hasUnselectiveDestructiveOp = true;
                            }
                        }
                    }
                } else if (merge.getMergeUpdate() != null) {
                    MergeUpdate mu = merge.getMergeUpdate();
                    if (mu.getUpdateSets() != null) {
                        recordUpdateSetTargets(mu.getUpdateSets(), tableName, targetInstanceKey, scope);
                    }
                    if (!hasSelectiveMergePredicate(mu.getAndPredicate(), mu.getWhereCondition())) {
                        hasUnselectiveDestructiveOp = true;
                    }
                }
                if (hasUnselectiveDestructiveOp && (onAlwaysTrue || unfilteredSource)) {
                    hasUnsafeWrite = true;
                }
                return super.visit(merge, context);
            } finally {
                resolveAndPopScope();
            }
        }

        private static boolean hasSelectiveMergePredicate(Expression andPred, Expression whereCond) {
            if (andPred != null && !isAlwaysTrue(andPred)) {
                return true;
            }
            return whereCond != null && !isAlwaysTrue(whereCond);
        }

        private static boolean isUnfilteredMergeSource(FromItem fromItem) {
            if (fromItem == null) {
                return true;
            }
            if (fromItem instanceof Table) {
                return true;
            }
            if (fromItem instanceof ParenthesedSelect ps && ps.getSelect() instanceof PlainSelect plain) {
                return plain.getFromItem() != null
                        && (plain.getWhere() == null || isAlwaysTrue(plain.getWhere()))
                        && plain.getLimit() == null
                        && plain.getFetch() == null;
            }
            return false;
        }

        /**
         * Returns {@code true} if {@code expr} contains at least one conjunctive comparison against
         * a bound scalar value/parameter (rather than purely column-to-column join equalities).
         */
        private static boolean hasBoundScalarFilter(Expression expr) {
            if (expr == null || isAlwaysTrue(expr)) {
                return false;
            }
            Expression unwrapped = unwrapSingleParens(expr);
            if (unwrapped instanceof AndExpression and) {
                return hasBoundScalarFilter(and.getLeftExpression())
                        || hasBoundScalarFilter(and.getRightExpression());
            }
            if (unwrapped instanceof ComparisonOperator cmp && !(cmp instanceof NotEqualsTo)) {
                Expression left = cmp.getLeftExpression();
                Expression right = cmp.getRightExpression();
                return (left instanceof Column && isBoundScalarValue(right))
                        || (right instanceof Column && isBoundScalarValue(left));
            }
            if (unwrapped instanceof InExpression inExpr && !inExpr.isNot()
                    && inExpr.getLeftExpression() instanceof Column
                    && inExpr.getRightExpression() instanceof ExpressionList<?> list
                    && !(inExpr.getRightExpression() instanceof ParenthesedSelect)
                    && !list.isEmpty() && allBoundScalarValues(list)) {
                return true;
            }
            return false;
        }

        @Override
        public <S> Void visit(Drop drop, S context) {
            drop.visitTables(this::recordUnscopedModifiedTable);
            return super.visit(drop, context);
        }

        @Override
        public <S> Void visit(Alter alter, S context) {
            recordUnscopedModifiedTable(alter.getTable());
            return super.visit(alter, context);
        }

        @Override
        public <S> Void visit(CreateTable createTable, S context) {
            recordUnscopedModifiedTable(createTable.getTable());
            return super.visit(createTable, context);
        }

        private void recordModifiedTable(Table table) {
            if (table != null && table.getFullyQualifiedName() != null && !table.getFullyQualifiedName().isBlank()) {
                String fullName = table.getFullyQualifiedName();
                modifiedTables.add(fullName);
                discoveredBaseTables.add(fullName);
            }
        }

        private void recordUnscopedModifiedTable(Table table) {
            if (table != null && table.getFullyQualifiedName() != null && !table.getFullyQualifiedName().isBlank()) {
                String fullName = table.getFullyQualifiedName();
                modifiedTables.add(fullName);
                unscopedModifiedTables.add(fullName);
                discoveredBaseTables.add(fullName);
            }
        }

        @Override
        public <S> Void visit(Column column, S context) {
            if (column.getColumnName() != null && !column.getColumnName().isBlank()) {
                String qualifier = column.getTable() != null ? column.getTable().getFullyQualifiedName() : null;
                if (qualifier != null && qualifier.isBlank()) {
                    qualifier = null;
                }
                scopes.peek().rawColumns.add(new RawColumn(qualifier, column.getColumnName()));
            }
            return super.visit(column, context);
        }

        @Override
        public <S> Void visit(LikeExpression likeExpression, S context) {
            String op = likeExpression.getStringExpression();
            if (op != null && op.toUpperCase(Locale.ROOT).contains("SIMILAR")) {
                hasAmplifyingFunction = true;
            }
            if (likeExpression.isCaseInsensitive()) {
                optimizerFlags |= StatementInfo.FLAG_ILIKE_OR_IREGEX;
                Expression lhs = unwrapSingleParens(likeExpression.getLeftExpression());
                if (lhs instanceof Column col && isRegularColumn(col)) {
                    Scope cur = scopes.peek();
                    if (cur.rawIlikeColumns == null) {
                        cur.rawIlikeColumns = new ArrayList<>(2);
                    }
                    cur.rawIlikeColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                }
            }
            if (likeExpression.isNot()) {
                Expression lhs = unwrapSingleParens(likeExpression.getLeftExpression());
                if (lhs instanceof Column col && isRegularColumn(col)) {
                    addNegativeFilterColumn(scopes.peek(), col);
                }
            }
            Expression right = likeExpression.getRightExpression();
            if (startsWithPercent(right)) {
                hasLeadingWildcardLike = true;
            }
            Integer paramIdx = leadingParamIndex(right);
            if (paramIdx != null) {
                likeParamIndexes.add(paramIdx);
            }
            return super.visit(likeExpression, context);
        }

        @Override
        public <S> Void visit(InExpression inExpression, S context) {
            Expression right = inExpression.getRightExpression();
            if (right instanceof ExpressionList<?> list && !(right instanceof ParenthesedSelect)) {
                if (list.size() > maxInListSize) {
                    maxInListSize = list.size();
                }
            }
            return super.visit(inExpression, context);
        }

        private static final int MAX_IN_COMPARISONS = 8;

        /**
         * Walks a {@code WHERE} or {@code JOIN ON} predicate expression (without descending into
         * nested {@code Select} subqueries, which have their own scopes) to collect functions
         * wrapping columns, filter columns, and column-vs-param/literal comparisons.
         *
         * @param topLevelConjunctive {@code true} only for top-level {@code AND}-chained
         *                            {@code WHERE} predicates (never under {@code OR}/{@code NOT}
         *                            or {@code JOIN ON}), ensuring {@code equality=true} accurately
         *                            reflects mandatory single-row key constraints.
         */
        private void collectPredicateFunctions(Expression expr, boolean topLevelConjunctive) {
            if (expr == null) {
                return;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child) {
                        collectPredicateFunctions(child, topLevelConjunctive);
                    }
                }
                return;
            }
            if (expr instanceof AndExpression and) {
                collectPredicateFunctions(and.getLeftExpression(), topLevelConjunctive);
                collectPredicateFunctions(and.getRightExpression(), topLevelConjunctive);
                return;
            }
            if (expr instanceof OrExpression or) {
                Scope curScope = scopes.peek();
                if (hasCrossTableOrPredicate(or)) {
                    curScope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_OR_CROSS_TABLE_WHERE;
                }
                collectOrBranchColumns(or.getLeftExpression(), curScope);
                collectOrBranchColumns(or.getRightExpression(), curScope);
                collectPredicateFunctions(or.getLeftExpression(), false);
                collectPredicateFunctions(or.getRightExpression(), false);
                return;
            }
            if (expr instanceof NotExpression notExpr) {
                collectPredicateFunctions(notExpr.getExpression(), false);
                return;
            }
            if (expr instanceof InExpression inExpr) {
                Expression lhs = inExpr.getLeftExpression();
                Expression unwrappedLhs = unwrapSingleParens(lhs);
                if (unwrappedLhs instanceof Column col && isRegularColumn(col)) {
                    String qual = qualifierOf(col);
                    String normCol = normalize(col.getColumnName());
                    RawColumn raw = new RawColumn(qual, normCol);
                    scopes.peek().rawFilterColumns.add(raw);
                    if (inExpr.isNot()) {
                        addNegativeFilterColumn(scopes.peek(), col);
                    }
                    Expression rhs = inExpr.getRightExpression();
                    if (inExpr.isNot() && rhs instanceof Select sel) {
                        recordNotInSubquery(scopes.peek(), raw, sel);
                    } else if (rhs instanceof ExpressionList<?> list && !(rhs instanceof ParenthesedSelect)) {
                        if (topLevelConjunctive && !inExpr.isNot() && !list.isEmpty()) {
                            scopes.peek().rawConjunctiveFilterColumns.add(raw);
                            if (allBoundScalarValues(list)) {
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                recordRawBoundValues(scopes.peek(), raw, extractBoundList(list));
                                if (list.size() > 1) {
                                    scopes.peek().rawMultiValueEqualityColumns.add(raw);
                                } else {
                                    scopes.peek().rawSingleValueEqualityColumns.add(raw);
                                }
                            }
                        }
                        int limit = Math.min(list.size(), MAX_IN_COMPARISONS);
                        for (int i = 0; i < limit; i++) {
                            Object item = list.get(i);
                            if (item instanceof Expression itemExpr) {
                                recordColumnComparison(col, itemExpr, false);
                            }
                        }
                    }
                } else {
                    if (inExpr.isNot() && inExpr.getRightExpression() instanceof Select sel) {
                        recordNotInSubquery(scopes.peek(), null, sel);
                    }
                    collectNonSargableColumnExpr(lhs, scopes.peek());
                    collectPredicateFunctions(lhs, false);
                }
                return;
            }
            if (expr instanceof Between between) {
                if (between.getLeftExpression() instanceof Column col && isRegularColumn(col)) {
                    RawColumn raw = new RawColumn(qualifierOf(col), normalize(col.getColumnName()));
                    scopes.peek().rawFilterColumns.add(raw);
                    if (topLevelConjunctive && !between.isNot()) {
                        scopes.peek().rawConjunctiveFilterColumns.add(raw);
                        recordLowerBound(scopes.peek(), raw, between.getBetweenExpressionStart());
                    }
                    recordColumnComparison(col, between.getBetweenExpressionStart(), false);
                    recordColumnComparison(col, between.getBetweenExpressionEnd(), false);
                } else {
                    collectNonSargableColumnExpr(between.getLeftExpression(), scopes.peek());
                    collectPredicateFunctions(between.getLeftExpression(), false);
                }
                return;
            }
            if (expr instanceof IsNullExpression isNull) {
                if (isNull.getLeftExpression() instanceof Column col && isRegularColumn(col)) {
                    scopes.peek().rawFilterColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                } else {
                    collectPredicateFunctions(isNull.getLeftExpression(), false);
                }
                return;
            }
            if (expr instanceof net.sf.jsqlparser.expression.BinaryExpression bin) {
                Expression left = bin.getLeftExpression();
                Expression right = bin.getRightExpression();
                if (left instanceof Column col && isRegularColumn(col)) {
                    scopes.peek().rawFilterColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                }
                if (right instanceof Column col && isRegularColumn(col)) {
                    scopes.peek().rawFilterColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                }
                if (bin instanceof LikeExpression) {
                    collectNonSargableColumnExpr(left, scopes.peek());
                } else if (bin instanceof ComparisonOperator cmpOp) {
                    if (isCountExistenceComparison(cmpOp)) {
                        optimizerFlags |= StatementInfo.FLAG_COUNT_EXISTENCE_CHECK;
                    }
                    if (bin instanceof NotEqualsTo) {
                        if (left instanceof Column col && isRegularColumn(col)) {
                            addNegativeFilterColumn(scopes.peek(), col);
                        }
                        if (right instanceof Column col && isRegularColumn(col)) {
                            addNegativeFilterColumn(scopes.peek(), col);
                        }
                    }
                    collectNonSargableColumnExpr(left, scopes.peek());
                    collectNonSargableColumnExpr(right, scopes.peek());
                    boolean eq = topLevelConjunctive && (bin instanceof EqualsTo);
                    if (left instanceof Column leftCol && isRegularColumn(leftCol)
                            && right instanceof Column rightCol && isRegularColumn(rightCol)) {
                        // Column-to-column equality in WHERE only propagates an already-bound value,
                        // never originates a bound tenant constraint on its own.
                        if (eq && !isSameColumnSelfComparison(leftCol, rightCol)) {
                            RawColumn rawL = new RawColumn(qualifierOf(leftCol), normalize(leftCol.getColumnName()));
                            RawColumn rawR = new RawColumn(qualifierOf(rightCol), normalize(rightCol.getColumnName()));
                            scopes.peek().innerJoinEqualities.add(new RawJoinEquality(rawL, rawR));
                            if (scopes.peek().rawJoinKeyPairs == null) {
                                scopes.peek().rawJoinKeyPairs = new ArrayList<>(4);
                            }
                            scopes.peek().rawJoinKeyPairs.add(new RawJoinKeyPair(rawL, rawR, false));
                        }
                    } else if (left instanceof Column col && isRegularColumn(col)) {
                        recordColumnComparison(col, right, eq);
                        if (topLevelConjunctive && !(bin instanceof NotEqualsTo)) {
                            RawColumn raw = new RawColumn(qualifierOf(col), normalize(col.getColumnName()));
                            if (isBoundScalarValue(right)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                if (eq) {
                                    scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                    scopes.peek().rawSingleValueEqualityColumns.add(raw);
                                    recordRawBoundValues(scopes.peek(), raw, extractBoundScalar(right));
                                } else if (bin instanceof GreaterThanEquals || bin instanceof GreaterThan) {
                                    recordLowerBound(scopes.peek(), raw, right);
                                }
                            } else if (eq && isBoundAnyArrayValue(right)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                scopes.peek().rawMultiValueEqualityColumns.add(raw);
                                recordRawBoundValues(scopes.peek(), raw, extractBoundAny(right));
                            }
                        }
                    } else if (right instanceof Column col && isRegularColumn(col)) {
                        recordColumnComparison(col, left, eq);
                        if (topLevelConjunctive && !(bin instanceof NotEqualsTo)) {
                            RawColumn raw = new RawColumn(qualifierOf(col), normalize(col.getColumnName()));
                            if (isBoundScalarValue(left)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                if (eq) {
                                    scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                    scopes.peek().rawSingleValueEqualityColumns.add(raw);
                                    recordRawBoundValues(scopes.peek(), raw, extractBoundScalar(left));
                                } else if (bin instanceof MinorThanEquals || bin instanceof MinorThan) {
                                    recordLowerBound(scopes.peek(), raw, left);
                                }
                            } else if (eq && isBoundAnyArrayValue(left)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                scopes.peek().rawMultiValueEqualityColumns.add(raw);
                                recordRawBoundValues(scopes.peek(), raw, extractBoundAny(left));
                            }
                        }
                    }
                }
                collectPredicateFunctions(left, false);
                collectPredicateFunctions(right, false);
                return;
            }
            if (expr instanceof Function fn && fn.getName() != null && fn.getParameters() != null) {
                String fnName = fn.getName().toLowerCase(Locale.ROOT);
                for (Object arg : fn.getParameters()) {
                    if (arg instanceof Column col && isRegularColumn(col)) {
                        String qualifier = qualifierOf(col);
                        String normCol = normalize(col.getColumnName());
                        String normExpr = fnName + "(" + normCol + ")";
                        scopes.peek().rawFunctions.add(new RawFunctionOnColumn(qualifier, normCol, fnName, normExpr));
                    }
                }
                return;
            }
            if (expr instanceof ExtractExpression extract && extract.getExpression() instanceof Column col
                    && isRegularColumn(col)) {
                String qualifier = qualifierOf(col);
                String normCol = normalize(col.getColumnName());
                String field = extract.getName() != null ? extract.getName().toLowerCase(Locale.ROOT) : "";
                String normExpr = "extract(" + field + " from " + normCol + ")";
                scopes.peek().rawFunctions.add(new RawFunctionOnColumn(qualifier, normCol, "extract", normExpr));
            }
        }

        private void recordColumnComparison(Column col, Expression valueExpr, boolean equality) {
            if (valueExpr == null) {
                return;
            }
            while (valueExpr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                valueExpr = pel.get(0);
            }
            String qual = qualifierOf(col);
            String normCol = normalize(col.getColumnName());
            if (valueExpr instanceof JdbcParameter jp && jp.getIndex() != null) {
                scopes.peek().rawComparisons.add(new RawComparison(qual, normCol, jp.getIndex(), null, equality));
                return;
            }
            ParamType litType = classifyLiteral(valueExpr);
            if (litType != null) {
                scopes.peek().rawComparisons.add(new RawComparison(qual, normCol, null, litType, equality));
            }
        }

        private static ParamType classifyLiteral(Expression expr) {
            if (expr instanceof StringValue) {
                return ParamType.STRING;
            }
            if (expr instanceof LongValue) {
                return ParamType.INTEGER;
            }
            if (expr instanceof DoubleValue) {
                return ParamType.DECIMAL;
            }
            if (expr instanceof DateValue) {
                return ParamType.DATE;
            }
            if (expr instanceof TimeValue) {
                return ParamType.TIME;
            }
            if (expr instanceof TimestampValue) {
                return ParamType.TIMESTAMP;
            }
            if (expr instanceof BooleanValue) {
                return ParamType.BOOLEAN;
            }
            if (expr instanceof Column c && c.getTable() == null && c.getColumnName() != null) {
                String lower = c.getColumnName().toLowerCase(Locale.ROOT);
                if ("true".equals(lower) || "false".equals(lower)) {
                    return ParamType.BOOLEAN;
                }
            }
            return null;
        }

        private static boolean isRegularColumn(Column col) {
            if (col == null || col.getColumnName() == null || col.getColumnName().isBlank()) {
                return false;
            }
            if (col.getTable() == null) {
                String lower = col.getColumnName().toLowerCase(Locale.ROOT);
                return !"true".equals(lower) && !"false".equals(lower) && !"null".equals(lower);
            }
            return true;
        }

        private static boolean containsAggregate(Expression expr) {
            if (expr == null) {
                return false;
            }
            boolean[] found = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Function fn, S context) {
                    if (fn.getName() != null
                            && AGGREGATE_FUNCTIONS.contains(fn.getName().toLowerCase(Locale.ROOT))) {
                        found[0] = true;
                        return null;
                    }
                    return super.visit(fn, context);
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
            return found[0];
        }

        private static String qualifierOf(Column col) {
            if (col.getTable() == null) {
                return null;
            }
            String q = col.getTable().getFullyQualifiedName();
            return (q == null || q.isBlank()) ? null : q;
        }

        private static Expression unwrapParensAndCast(Expression expr) {
            Expression cur = expr;
            int guard = 0;
            while (cur != null && guard++ < 16) {
                if (cur instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                    cur = pel.get(0);
                } else if (cur instanceof CastExpression cast) {
                    cur = cast.getLeftExpression();
                } else {
                    break;
                }
            }
            return cur;
        }

        private static boolean isBoundScalarValue(Expression expr) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (unwrapped == null) {
                return false;
            }
            if (unwrapped instanceof JdbcParameter || unwrapped instanceof JdbcNamedParameter) {
                return true;
            }
            return classifyLiteral(unwrapped) != null;
        }

        private static boolean allBoundScalarValues(ExpressionList<?> list) {
            for (Object item : list) {
                if (!(item instanceof Expression e) || !isBoundScalarValue(e)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Records a top-level conjunctive lower-bound predicate ({@code col >= bound} or
         * {@code col > bound}) when {@code bound} is a JDBC parameter or a non-negative numeric
         * literal (rejecting negative bounds like {@code balance >= -1000}).
         */
        private static void recordLowerBound(Scope scope, RawColumn raw, Expression boundExpr) {
            Expression unwrapped = unwrapParensAndCast(boundExpr);
            if (unwrapped == null) {
                return;
            }
            if (unwrapped instanceof JdbcParameter || unwrapped instanceof JdbcNamedParameter) {
                scope.rawConjunctiveLowerBoundColumns.add(raw);
                scope.rawLowerBoundParamColumns.add(raw);
                return;
            }
            Object lit = literalValue(unwrapped);
            if (lit instanceof Number n && n.doubleValue() >= 0.0) {
                scope.rawConjunctiveLowerBoundColumns.add(raw);
                scope.rawLowerBoundMaxLiterals.merge(raw, n.doubleValue(), Math::max);
            }
        }

        private void resolveAndPopScope() {
            Scope closed = scopes.pop();
            // Whole-row table/alias projection (e.g. SELECT customers, SELECT u::text, SELECT concat(u),
            // SELECT u || '', SELECT row_to_json(u)).
            for (String bare : closed.projectedBareNames) {
                if (closed.aliasToTable.containsKey(bare)
                        || (closed.aliasToTable.isEmpty() && lookupAlias(closed, bare) != null)) {
                    selectsAllColumns = true;
                    break;
                }
            }
            for (RawColumn raw : closed.rawColumns) {
                if (raw.qualifier == null) {
                    resolvedColumns.add(new ColumnRef(null, raw.column));
                    continue;
                }
                String normQualifier = normalize(raw.qualifier);
                // Check lexical table aliases BEFORE cteNames so a real table alias shadowing
                // a CTE name (e.g. WITH u AS (SELECT 1) SELECT u.ssn FROM users AS u) is never dropped.
                String mapped = lookupAlias(closed, normQualifier);
                if (mapped != null) {
                    resolvedColumns.add(new ColumnRef(mapped, raw.column));
                } else if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                    resolvedColumns.add(new ColumnRef(raw.qualifier, raw.column));
                }
            }
            for (RawColumn raw : closed.rawValueReturningColumns) {
                if (raw.qualifier == null) {
                    resolvedValueReturningColumns.add(new ColumnRef(null, raw.column));
                    continue;
                }
                String normQualifier = normalize(raw.qualifier);
                String mapped = lookupAlias(closed, normQualifier);
                if (mapped != null) {
                    resolvedValueReturningColumns.add(new ColumnRef(mapped, raw.column));
                } else if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                    resolvedValueReturningColumns.add(new ColumnRef(raw.qualifier, raw.column));
                }
            }
            for (RawColumn raw : closed.rawFilterColumns) {
                if (raw.qualifier == null) {
                    resolvedFilterColumns.add(new ColumnRef(null, raw.column));
                    continue;
                }
                String normQualifier = normalize(raw.qualifier);
                String mapped = lookupAlias(closed, normQualifier);
                if (mapped != null) {
                    resolvedFilterColumns.add(new ColumnRef(mapped, raw.column));
                } else if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                    resolvedFilterColumns.add(new ColumnRef(raw.qualifier, raw.column));
                }
            }
            for (RawComparison raw : closed.rawComparisons) {
                if (raw.qualifier == null) {
                    resolvedComparisons.add(new ColumnComparisonRef(
                            null, raw.column, raw.paramIndex, raw.literalType, raw.equality));
                    continue;
                }
                String normQualifier = normalize(raw.qualifier);
                String mapped = lookupAlias(closed, normQualifier);
                if (mapped != null) {
                    resolvedComparisons.add(new ColumnComparisonRef(
                            mapped, raw.column, raw.paramIndex, raw.literalType, raw.equality));
                } else if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                    resolvedComparisons.add(new ColumnComparisonRef(
                            raw.qualifier, raw.column, raw.paramIndex, raw.literalType, raw.equality));
                }
            }
            for (RawFunctionOnColumn raw : closed.rawFunctions) {
                if (raw.qualifier == null) {
                    resolvedFunctions.add(new FunctionOnColumnRef(
                            null, raw.column, raw.functionName, raw.normalizedExpression));
                    continue;
                }
                String normQualifier = normalize(raw.qualifier);
                String mapped = lookupAlias(closed, normQualifier);
                if (mapped != null) {
                    resolvedFunctions.add(new FunctionOnColumnRef(
                            mapped, raw.column, raw.functionName, raw.normalizedExpression));
                } else if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                    resolvedFunctions.add(new FunctionOnColumnRef(
                            raw.qualifier, raw.column, raw.functionName, raw.normalizedExpression));
                }
            }
            if (closed.rawNotInSubqueries != null) {
                if (resolvedNotInSubqueries == null) {
                    resolvedNotInSubqueries = new ArrayList<>(closed.rawNotInSubqueries.size());
                }
                for (RawNotInSubquery raw : closed.rawNotInSubqueries) {
                    ColumnRef lhs = resolveColumnRefForStatement(closed, raw.lhs);
                    resolvedNotInSubqueries.add(new NotInSubqueryRef(
                            lhs, raw.subqueryTable, raw.subqueryColumn, raw.subqueryHasNotNullGuard));
                }
            }
            if (closed.rawNegativeFilterColumns != null) {
                if (resolvedNegativeFilterColumns == null) {
                    resolvedNegativeFilterColumns = new HashSet<>(closed.rawNegativeFilterColumns.size() * 2);
                }
                for (RawColumn raw : closed.rawNegativeFilterColumns) {
                    ColumnRef ref = resolveColumnRefForStatement(closed, raw);
                    if (ref != null) {
                        resolvedNegativeFilterColumns.add(ref);
                    }
                }
            }
            if (closed.rawOrPredicateColumns != null) {
                if (resolvedOrPredicateColumns == null) {
                    resolvedOrPredicateColumns = new HashSet<>(closed.rawOrPredicateColumns.size() * 2);
                }
                for (RawColumn raw : closed.rawOrPredicateColumns) {
                    ColumnRef ref = resolveColumnRefForStatement(closed, raw);
                    if (ref != null) {
                        resolvedOrPredicateColumns.add(ref);
                    }
                }
            }
            if (closed.rawIlikeColumns != null) {
                if (resolvedIlikeColumns == null) {
                    resolvedIlikeColumns = new HashSet<>(closed.rawIlikeColumns.size() * 2);
                }
                for (RawColumn raw : closed.rawIlikeColumns) {
                    ColumnRef ref = resolveColumnRefForStatement(closed, raw);
                    if (ref != null) {
                        resolvedIlikeColumns.add(ref);
                    }
                }
            }
            if (closed.kind != null) {
                String singleInstanceKey = closed.tableInstances.size() == 1
                        ? closed.tableInstances.keySet().iterator().next()
                        : null;
                Set<ColumnRef> scopeEq = new HashSet<>();
                Set<ColumnRef> singleValEq = new HashSet<>();
                Set<ColumnRef> multiValSeeds = new HashSet<>();
                Map<ColumnRef, BoundColumnValues> resolvedBoundValues = null;
                for (RawColumn raw : closed.rawConjunctiveEqualityColumns) {
                    ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                    if (ref != null) {
                        scopeEq.add(ref);
                    }
                }
                if (closed.rawConjunctiveBoundValues != null) {
                    resolvedBoundValues = new HashMap<>(closed.rawConjunctiveBoundValues.size() * 2);
                    for (Map.Entry<RawColumn, BoundColumnValues> entry : closed.rawConjunctiveBoundValues.entrySet()) {
                        ColumnRef ref = resolveLocalInstanceColumn(closed, entry.getKey(), singleInstanceKey);
                        if (ref != null) {
                            resolvedBoundValues.merge(ref, entry.getValue(), BoundColumnValues::merge);
                        }
                    }
                }
                for (RawColumn raw : closed.rawSingleValueEqualityColumns) {
                    ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                    if (ref != null) {
                        singleValEq.add(ref);
                    }
                }
                for (RawColumn raw : closed.rawMultiValueEqualityColumns) {
                    ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                    if (ref != null) {
                        multiValSeeds.add(ref);
                    }
                }
                for (RawLeftJoinBound bound : closed.leftJoinBoundColumns) {
                    ColumnRef ref = resolveLocalInstanceColumn(closed, bound.column, singleInstanceKey);
                    if (ref != null && bound.rightInstanceKey.equals(ref.table())) {
                        scopeEq.add(ref);
                        if (bound.boundValues != null && !bound.boundValues.isEmpty()) {
                            if (resolvedBoundValues == null) {
                                resolvedBoundValues = new HashMap<>(4);
                            }
                            resolvedBoundValues.merge(ref, bound.boundValues, BoundColumnValues::merge);
                        }
                        if (bound.multiValue) {
                            multiValSeeds.add(ref);
                        } else {
                            singleValEq.add(ref);
                        }
                    }
                }
                // O(V + E) BFS propagation across undirected INNER JOIN / WHERE edges and directed LEFT JOIN (left -> right) edges.
                if ((!closed.innerJoinEqualities.isEmpty() || !closed.leftJoinEqualities.isEmpty())
                        && !scopeEq.isEmpty()) {
                    Map<ColumnRef, List<ColumnRef>> adj = new HashMap<>();
                    for (RawJoinEquality eq : closed.innerJoinEqualities) {
                        ColumnRef l = resolveLocalInstanceColumn(closed, eq.left, singleInstanceKey);
                        ColumnRef r = resolveLocalInstanceColumn(closed, eq.right, singleInstanceKey);
                        if (l != null && r != null && !l.equals(r) && l.column().equals(r.column())) {
                            adj.computeIfAbsent(l, k -> new ArrayList<>(2)).add(r);
                            adj.computeIfAbsent(r, k -> new ArrayList<>(2)).add(l);
                        }
                    }
                    for (RawLeftJoinEquality eq : closed.leftJoinEqualities) {
                        ColumnRef l = resolveLocalInstanceColumn(closed, eq.a, singleInstanceKey);
                        ColumnRef r = resolveLocalInstanceColumn(closed, eq.b, singleInstanceKey);
                        if (l != null && r != null && !l.equals(r) && l.column().equals(r.column())) {
                            if (eq.rightInstanceKey.equals(r.table()) && !eq.rightInstanceKey.equals(l.table())) {
                                adj.computeIfAbsent(l, k -> new ArrayList<>(2)).add(r);
                            } else if (eq.rightInstanceKey.equals(l.table()) && !eq.rightInstanceKey.equals(r.table())) {
                                adj.computeIfAbsent(r, k -> new ArrayList<>(2)).add(l);
                            }
                        }
                    }
                    if (!adj.isEmpty()) {
                        Deque<ColumnRef> queue = new ArrayDeque<>(scopeEq);
                        while (!queue.isEmpty()) {
                            ColumnRef cur = queue.poll();
                            BoundColumnValues curBound = resolvedBoundValues != null ? resolvedBoundValues.get(cur) : null;
                            List<ColumnRef> neighbors = adj.get(cur);
                            if (neighbors != null) {
                                for (ColumnRef next : neighbors) {
                                    boolean addedEq = scopeEq.add(next);
                                    boolean updatedBound = false;
                                    if (curBound != null && !curBound.isEmpty()) {
                                        BoundColumnValues prev = resolvedBoundValues.get(next);
                                        BoundColumnValues merged = prev == null ? curBound : prev.merge(curBound);
                                        if (!merged.equals(prev)) {
                                            resolvedBoundValues.put(next, merged);
                                            updatedBound = true;
                                        }
                                    }
                                    if (addedEq || updatedBound) {
                                        queue.add(next);
                                    }
                                }
                            }
                        }
                        // Propagate single-value equality separately so multi-value-only instances remain distinguishable.
                        if (!singleValEq.isEmpty()) {
                            Deque<ColumnRef> singleQueue = new ArrayDeque<>(singleValEq);
                            while (!singleQueue.isEmpty()) {
                                ColumnRef cur = singleQueue.poll();
                                List<ColumnRef> neighbors = adj.get(cur);
                                if (neighbors != null) {
                                    for (ColumnRef next : neighbors) {
                                        if (singleValEq.add(next)) {
                                            singleQueue.add(next);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Set<ColumnRef> multiOnly = Set.of();
                if (!multiValSeeds.isEmpty()) {
                    Set<ColumnRef> diff = new HashSet<>(scopeEq);
                    diff.removeAll(singleValEq);
                    if (!diff.isEmpty()) {
                        multiOnly = Set.copyOf(diff);
                    }
                }
                Set<ColumnRef> updateTargets = Set.of();
                if (!closed.rawUpdateTargetColumns.isEmpty()) {
                    Set<ColumnRef> targets = new HashSet<>(closed.rawUpdateTargetColumns.size());
                    for (RawColumn raw : closed.rawUpdateTargetColumns) {
                        ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                        if (ref != null) {
                            targets.add(ref);
                        } else if (raw.qualifier != null) {
                            targets.add(new ColumnRef(raw.qualifier, raw.column));
                        }
                    }
                    updateTargets = targets.isEmpty() ? Set.of() : Set.copyOf(targets);
                }
                Set<ColumnRef> selfRefUpdates = Set.of();
                if (!closed.rawSelfReferencingUpdateColumns.isEmpty()) {
                    Set<ColumnRef> refs = new HashSet<>(closed.rawSelfReferencingUpdateColumns.size());
                    for (RawColumn raw : closed.rawSelfReferencingUpdateColumns) {
                        ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                        if (ref != null) {
                            refs.add(ref);
                        } else if (raw.qualifier != null) {
                            refs.add(new ColumnRef(raw.qualifier, raw.column));
                        }
                    }
                    selfRefUpdates = refs.isEmpty() ? Set.of() : Set.copyOf(refs);
                }
                Set<ColumnRef> immutableEq = scopeEq.isEmpty() ? Set.of() : Set.copyOf(scopeEq);
                Set<ColumnRef> immutableFilter = immutableEq;
                if (!closed.rawConjunctiveFilterColumns.isEmpty()) {
                    Set<ColumnRef> extra = null;
                    for (RawColumn raw : closed.rawConjunctiveFilterColumns) {
                        ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                        if (ref != null && !immutableEq.contains(ref)) {
                            if (extra == null) {
                                extra = new HashSet<>(immutableEq);
                            }
                            extra.add(ref);
                        }
                    }
                    if (extra != null) {
                        immutableFilter = Set.copyOf(extra);
                    }
                }
                Set<ColumnRef> immutableLowerBounds = Set.of();
                if (!closed.rawConjunctiveLowerBoundColumns.isEmpty()) {
                    Set<ColumnRef> paramBounds = null;
                    if (!closed.rawLowerBoundParamColumns.isEmpty()) {
                        paramBounds = new HashSet<>(closed.rawLowerBoundParamColumns.size());
                        for (RawColumn raw : closed.rawLowerBoundParamColumns) {
                            ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                            if (ref != null) {
                                paramBounds.add(ref);
                            }
                        }
                    }
                    Map<ColumnRef, Double> maxLitBounds = null;
                    if (!closed.rawLowerBoundMaxLiterals.isEmpty()) {
                        maxLitBounds = new HashMap<>(closed.rawLowerBoundMaxLiterals.size() * 2);
                        for (Map.Entry<RawColumn, Double> entry : closed.rawLowerBoundMaxLiterals.entrySet()) {
                            ColumnRef ref = resolveLocalInstanceColumn(closed, entry.getKey(), singleInstanceKey);
                            if (ref != null) {
                                maxLitBounds.merge(ref, entry.getValue(), Math::max);
                            }
                        }
                    }
                    Map<ColumnRef, Double> litDebits = null;
                    if (!closed.rawLiteralPositiveDebits.isEmpty()) {
                        litDebits = new HashMap<>(closed.rawLiteralPositiveDebits.size() * 2);
                        for (Map.Entry<RawColumn, Double> entry : closed.rawLiteralPositiveDebits.entrySet()) {
                            ColumnRef ref = resolveLocalInstanceColumn(closed, entry.getKey(), singleInstanceKey);
                            if (ref == null && entry.getKey().qualifier != null) {
                                ref = new ColumnRef(entry.getKey().qualifier, entry.getKey().column);
                            }
                            if (ref != null) {
                                litDebits.merge(ref, entry.getValue(), Math::max);
                            }
                        }
                    }
                    Set<ColumnRef> lowerBounds = new HashSet<>(closed.rawConjunctiveLowerBoundColumns.size());
                    for (RawColumn raw : closed.rawConjunctiveLowerBoundColumns) {
                        ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                        if (ref == null) {
                            continue;
                        }
                        // If an UPDATE performs a literal debit (e.g. balance - 1000000) and has
                        // only a smaller literal lower bound (e.g. balance >= 0) with no bound param,
                        // reject the insufficient guard fail-closed.
                        if (litDebits != null) {
                            Double debit = litDebits.get(ref);
                            if (debit != null && (paramBounds == null || !paramBounds.contains(ref))) {
                                Double maxLit = maxLitBounds != null ? maxLitBounds.get(ref) : null;
                                if (maxLit == null || maxLit < debit) {
                                    continue;
                                }
                            }
                        }
                        lowerBounds.add(ref);
                    }
                    immutableLowerBounds = lowerBounds.isEmpty() ? Set.of() : Set.copyOf(lowerBounds);
                }
                Set<FunctionOnColumnRef> nonSargableExprs = Set.of();
                if (closed.rawNonSargableExprs != null && !closed.rawNonSargableExprs.isEmpty()) {
                    Set<FunctionOnColumnRef> resolved = new HashSet<>(closed.rawNonSargableExprs.size() * 2);
                    for (RawFunctionOnColumn raw : closed.rawNonSargableExprs) {
                        if (raw.qualifier == null) {
                            resolved.add(new FunctionOnColumnRef(
                                    null, raw.column, raw.functionName, raw.normalizedExpression));
                        } else {
                            String normQ = normalize(raw.qualifier);
                            String mapped = lookupAlias(closed, normQ);
                            if (mapped != null) {
                                resolved.add(new FunctionOnColumnRef(
                                        mapped, raw.column, raw.functionName, raw.normalizedExpression));
                            } else if (!isCteInScope(normQ) && !closed.cteNames.contains(normQ)) {
                                resolved.add(new FunctionOnColumnRef(
                                        raw.qualifier, raw.column, raw.functionName, raw.normalizedExpression));
                            }
                        }
                    }
                    nonSargableExprs = resolved.isEmpty() ? Set.of() : Set.copyOf(resolved);
                }
                List<JoinKeyPair> joinKeyPairs = List.of();
                if (closed.rawJoinKeyPairs != null && !closed.rawJoinKeyPairs.isEmpty()) {
                    List<JoinKeyPair> pairs = new ArrayList<>(closed.rawJoinKeyPairs.size());
                    for (RawJoinKeyPair raw : closed.rawJoinKeyPairs) {
                        ColumnRef l = resolveLocalInstanceColumn(closed, raw.left, singleInstanceKey);
                        ColumnRef r = resolveLocalInstanceColumn(closed, raw.right, singleInstanceKey);
                        if (l != null && r != null) {
                            pairs.add(new JoinKeyPair(l, r, raw.outerJoin));
                        }
                    }
                    joinKeyPairs = pairs.isEmpty() ? List.of() : List.copyOf(pairs);
                }
                List<LeftJoinInfo> leftJoins = List.of();
                if (closed.rawLeftJoins != null && !closed.rawLeftJoins.isEmpty()) {
                    List<LeftJoinInfo> ljs = new ArrayList<>(closed.rawLeftJoins.size());
                    for (RawLeftJoinInfo raw : closed.rawLeftJoins) {
                        List<JoinKeyPair> onPairs = List.of();
                        if (raw.onKeyPairs != null && !raw.onKeyPairs.isEmpty()) {
                            List<JoinKeyPair> resolvedPairs = new ArrayList<>(raw.onKeyPairs.size());
                            for (RawJoinKeyPair pair : raw.onKeyPairs) {
                                ColumnRef l = resolveLocalInstanceColumn(closed, pair.left, singleInstanceKey);
                                ColumnRef r = resolveLocalInstanceColumn(closed, pair.right, singleInstanceKey);
                                if (l != null && r != null) {
                                    resolvedPairs.add(new JoinKeyPair(l, r, true));
                                }
                            }
                            onPairs = resolvedPairs;
                        }
                        ljs.add(new LeftJoinInfo(
                                raw.rightInstanceKey, raw.rightTable, onPairs, raw.hasBoundOnFilter));
                    }
                    leftJoins = List.copyOf(ljs);
                }
                Set<ColumnRef> havingNonAgg = resolveLocalColumnSet(
                        closed, closed.rawHavingNonAggregateColumns, singleInstanceKey);
                Set<ColumnRef> havingAll = resolveLocalColumnSet(
                        closed, closed.rawHavingColumns, singleInstanceKey);
                Set<ColumnRef> whereAll = resolveLocalColumnSet(
                        closed, closed.rawWhereFilterColumns, singleInstanceKey);
                Set<ColumnRef> groupByCols = resolveLocalColumnSet(
                        closed, closed.rawGroupByColumns, singleInstanceKey);
                Set<ColumnRef> projectedCols = resolveLocalColumnSet(
                        closed, closed.rawProjectedColumns, singleInstanceKey);
                Set<ColumnRef> bareProjectedCols = resolveLocalColumnSet(
                        closed, closed.rawBareProjectedColumns, singleInstanceKey);
                List<OrderByItem> orderItems = List.of();
                if (closed.rawOrderByItems != null && !closed.rawOrderByItems.isEmpty()) {
                    List<OrderByItem> resolvedItems = new ArrayList<>(closed.rawOrderByItems.size());
                    for (RawOrderByItem raw : closed.rawOrderByItems) {
                        String tbl = null;
                        if (raw.qualifier != null) {
                            String normQ = normalize(raw.qualifier);
                            String mapped = lookupAlias(closed, normQ);
                            tbl = mapped != null ? mapped : raw.qualifier;
                        } else if (closed.directTables.size() == 1) {
                            tbl = closed.directTables.iterator().next();
                        }
                        resolvedItems.add(new OrderByItem(tbl, raw.column, raw.descending, raw.nullsOrder));
                    }
                    orderItems = List.copyOf(resolvedItems);
                }
                int flags = closed.scopeFlags;
                if (closed.kind == StatementKind.SELECT
                        && closed.tableInstances.size() == 1
                        && !closed.hasAnyJoin
                        && (flags & QueryScopeInfo.SCOPE_HAS_NON_TABLE_FROM) == 0
                        && !closed.hasOuterJoin
                        && joinKeyPairs.isEmpty()) {
                    flags |= QueryScopeInfo.SCOPE_SINGLE_BASE_TABLE;
                }
                collectedScopes.add(new QueryScopeInfo(
                        closed.kind,
                        closed.directTables,
                        closed.tableInstances,
                        immutableEq,
                        immutableFilter,
                        closed.insertTargetColumns,
                        closed.insertNullColumns,
                        closed.hasExplicitInsertColumns,
                        closed.hasOuterJoin,
                        updateTargets,
                        multiOnly,
                        selfRefUpdates,
                        immutableLowerBounds,
                        resolvedBoundValues == null || resolvedBoundValues.isEmpty()
                                ? Map.of() : Map.copyOf(resolvedBoundValues),
                        closed.insertBoundValues == null || closed.insertBoundValues.isEmpty()
                                ? Map.of() : Map.copyOf(closed.insertBoundValues),
                        nonSargableExprs,
                        joinKeyPairs,
                        leftJoins,
                        havingNonAgg,
                        groupByCols,
                        projectedCols,
                        orderItems,
                        flags,
                        bareProjectedCols,
                        havingAll,
                        whereAll));
            }
        }

        private ColumnRef resolveColumnRefForStatement(Scope closed, RawColumn raw) {
            if (raw == null) {
                return null;
            }
            if (raw.qualifier == null) {
                return new ColumnRef(null, raw.column);
            }
            String normQualifier = normalize(raw.qualifier);
            String mapped = lookupAlias(closed, normQualifier);
            if (mapped != null) {
                return new ColumnRef(mapped, raw.column);
            }
            if (!isCteInScope(normQualifier) && !closed.cteNames.contains(normQualifier)) {
                return new ColumnRef(raw.qualifier, raw.column);
            }
            return null;
        }

        private static Set<ColumnRef> resolveLocalColumnSet(
                Scope closed, List<RawColumn> rawList, String singleInstanceKey) {
            if (rawList == null || rawList.isEmpty()) {
                return Set.of();
            }
            Set<ColumnRef> out = new HashSet<>(rawList.size() * 2);
            for (RawColumn raw : rawList) {
                ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                if (ref != null) {
                    out.add(ref);
                } else {
                    out.add(new ColumnRef(raw.qualifier, raw.column));
                }
            }
            return out.isEmpty() ? Set.of() : Set.copyOf(out);
        }

        private static void addNegativeFilterColumn(Scope scope, Column col) {
            if (scope.rawNegativeFilterColumns == null) {
                scope.rawNegativeFilterColumns = new ArrayList<>(2);
            }
            scope.rawNegativeFilterColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
        }

        private static void collectOrBranchColumns(Expression expr, Scope scope) {
            if (expr == null) {
                return;
            }
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        if (scope.rawOrPredicateColumns == null) {
                            scope.rawOrPredicateColumns = new ArrayList<>(4);
                        }
                        scope.rawOrPredicateColumns.add(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
        }

        /**
         * Captures non-sargable arithmetic ({@code +}, {@code -}, {@code *}, {@code /}, {@code %}),
         * string concatenation ({@code ||}), and explicit type casts ({@code col::type} /
         * {@code CAST(col AS type)}) wrapping a predicate column (e.g. {@code WHERE id + 1 = ?} or
         * {@code WHERE code::text = ?}), while ignoring parameter/literal-only expressions like
         * {@code WHERE id = ? + 1}.
         */
        private static void collectNonSargableColumnExpr(Expression expr, Scope scope) {
            if (expr == null) {
                return;
            }
            Expression unwrapped = unwrapSingleParens(expr);
            String opName;
            if (unwrapped instanceof Addition) {
                opName = "+";
            } else if (unwrapped instanceof Subtraction) {
                opName = "-";
            } else if (unwrapped instanceof Multiplication) {
                opName = "*";
            } else if (unwrapped instanceof Division) {
                opName = "/";
            } else if (unwrapped instanceof Modulo) {
                opName = "%";
            } else if (unwrapped instanceof Concat) {
                opName = "||";
            } else if (unwrapped instanceof CastExpression) {
                opName = "cast";
            } else if (unwrapped instanceof SignedExpression) {
                opName = "neg";
            } else {
                return;
            }
            List<Column> wrappedCols = new ArrayList<>(2);
            unwrapped.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        wrappedCols.add(col);
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
            if (wrappedCols.isEmpty()) {
                return;
            }
            if (scope.rawNonSargableExprs == null) {
                scope.rawNonSargableExprs = new ArrayList<>(2);
            }
            for (Column col : wrappedCols) {
                String normCol = normalize(col.getColumnName());
                String normExpr = canonicalNonSargableSignature(opName, normCol, unwrapped);
                scope.rawNonSargableExprs.add(new RawFunctionOnColumn(
                        qualifierOf(col), normCol, opName, normExpr));
            }
        }

        /**
         * Builds a strictly literal-free canonical signature for a non-sargable predicate expression
         * so raw SQL literals (such as secrets or PII in {@code col || 'token'}) never leak into
         * {@link StatementInfo} or published {@code Finding} messages.
         */
        private static String canonicalNonSargableSignature(String opName, String normCol, Expression expr) {
            if (expr instanceof CastExpression cast && cast.getColDataType() != null
                    && cast.getColDataType().getDataType() != null) {
                String rawType = cast.getColDataType().getDataType().trim().toLowerCase(Locale.ROOT);
                StringBuilder safeType = new StringBuilder(rawType.length());
                for (int i = 0; i < rawType.length() && safeType.length() < 32; i++) {
                    char c = rawType.charAt(i);
                    if (Character.isLetterOrDigit(c) || c == '_' || c == ' ') {
                        safeType.append(c);
                    }
                }
                String typeStr = safeType.toString().trim();
                if (!typeStr.isEmpty()) {
                    return "cast(" + normCol + " as " + typeStr + ")";
                }
            }
            if ("neg".equals(opName)) {
                return "-(" + normCol + ")";
            }
            return "expr(" + normCol + " " + opName + " ?)";
        }

        private void recordNotInSubquery(Scope scope, RawColumn lhs, Select subSelect) {
            optimizerFlags |= StatementInfo.FLAG_NOT_IN_SUBQUERY;
            String subTable = null;
            String subCol = null;
            boolean hasNotNull = false;
            Select unwrappedSel = subSelect instanceof ParenthesedSelect ps ? ps.getSelect() : subSelect;
            if (unwrappedSel instanceof PlainSelect inner) {
                // Only record subquery base table when there are no JOINs so nullability lookup
                // never misattributes a joined table's column to the FROM table.
                if ((inner.getJoins() == null || inner.getJoins().isEmpty())
                        && inner.getFromItem() instanceof Table t && t.getFullyQualifiedName() != null) {
                    subTable = normalize(t.getFullyQualifiedName());
                }
                if (inner.getSelectItems() != null && inner.getSelectItems().size() == 1) {
                    SelectItem<?> item = inner.getSelectItems().get(0);
                    if (item != null && unwrapSingleParens(item.getExpression()) instanceof Column c
                            && isRegularColumn(c)) {
                        subCol = normalize(c.getColumnName());
                    }
                }
                if (subCol != null && inner.getWhere() != null) {
                    hasNotNull = hasConjunctiveIsNotNull(inner.getWhere(), subCol);
                }
            }
            if (scope.rawNotInSubqueries == null) {
                scope.rawNotInSubqueries = new ArrayList<>(2);
            }
            scope.rawNotInSubqueries.add(new RawNotInSubquery(lhs, subTable, subCol, hasNotNull));
        }

        private static boolean hasConjunctiveIsNotNull(Expression expr, String normCol) {
            Expression unwrapped = unwrapSingleParens(expr);
            if (unwrapped instanceof AndExpression and) {
                return hasConjunctiveIsNotNull(and.getLeftExpression(), normCol)
                        || hasConjunctiveIsNotNull(and.getRightExpression(), normCol);
            }
            if (unwrapped instanceof IsNullExpression isNull && isNull.isNot()) {
                Expression lhs = unwrapSingleParens(isNull.getLeftExpression());
                return lhs instanceof Column col && isRegularColumn(col)
                        && normCol.equals(normalize(col.getColumnName()));
            }
            return false;
        }

        private static boolean isCountExistenceComparison(ComparisonOperator cmp) {
            return isCountExistenceComparison(cmp, false);
        }

        private static boolean isCountExistenceComparison(ComparisonOperator cmp, boolean subqueryOnly) {
            Expression left = unwrapSingleParens(cmp.getLeftExpression());
            Expression right = unwrapSingleParens(cmp.getRightExpression());
            if (isCountOrScalarCountSubquery(left, subqueryOnly) && isZeroOrOneExistenceThreshold(cmp, right, true)) {
                return true;
            }
            return isCountOrScalarCountSubquery(right, subqueryOnly) && isZeroOrOneExistenceThreshold(cmp, left, false);
        }

        private static boolean isCountOrScalarCountSubquery(Expression expr, boolean subqueryOnly) {
            if (!subqueryOnly && expr instanceof Function fn && fn.getName() != null
                    && "count".equalsIgnoreCase(fn.getName())) {
                return true;
            }
            if (expr instanceof ParenthesedSelect ps && ps.getSelect() instanceof PlainSelect inner) {
                if (inner.getGroupBy() != null || inner.getHaving() != null) {
                    return false;
                }
                if (inner.getSelectItems() != null && inner.getSelectItems().size() == 1) {
                    Expression itemExpr = unwrapSingleParens(inner.getSelectItems().get(0).getExpression());
                    return itemExpr instanceof Function fn && fn.getName() != null
                            && "count".equalsIgnoreCase(fn.getName());
                }
            }
            return false;
        }

        private static boolean isZeroOrOneExistenceThreshold(
                ComparisonOperator cmp, Expression boundExpr, boolean countOnLeft) {
            Object lit = literalValue(boundExpr);
            if (!(lit instanceof Number n)) {
                return false;
            }
            double v = n.doubleValue();
            if (v == 0.0) {
                return (countOnLeft ? (cmp instanceof GreaterThan) : (cmp instanceof MinorThan))
                        || cmp instanceof NotEqualsTo
                        || cmp instanceof EqualsTo;
            }
            if (v == 1.0) {
                return countOnLeft ? (cmp instanceof GreaterThanEquals) : (cmp instanceof MinorThanEquals);
            }
            return false;
        }

        private void collectSelectListSignals(Expression expr, Scope scope) {
            if (expr == null) {
                return;
            }
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        if (scope.rawProjectedColumns == null) {
                            scope.rawProjectedColumns = new ArrayList<>(8);
                        }
                        scope.rawProjectedColumns.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(Function fn, S context) {
                    if (fn.getName() != null) {
                        String lower = fn.getName().toLowerCase(Locale.ROOT);
                        if ("count".equals(lower) && fn.isDistinct()) {
                            scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_COUNT_DISTINCT;
                        }
                        if (AMPLIFYING_FUNCTIONS.contains(lower)) {
                            scope.scopeFlags |= QueryScopeInfo.SCOPE_HAS_SRF_IN_SELECT;
                        }
                    }
                    return super.visit(fn, context);
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
        }

        private static boolean containsScalarSelectSubquery(Expression expr) {
            if (expr == null) {
                return false;
            }
            boolean[] found = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    found[0] = true;
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    found[0] = true;
                    return null;
                }
            }, null);
            return found[0];
        }

        private static Set<String> collectDirectAliases(PlainSelect ps) {
            Set<String> aliases = new HashSet<>(4);
            addFromItemAlias(ps.getFromItem(), aliases);
            if (ps.getJoins() != null) {
                for (Join j : ps.getJoins()) {
                    addFromItemAlias(j.getFromItem(), aliases);
                }
            }
            return aliases;
        }

        private static void addFromItemAlias(FromItem item, Set<String> aliases) {
            if (item == null) {
                return;
            }
            if (item.getAlias() != null && item.getAlias().getName() != null && !item.getAlias().getName().isBlank()) {
                aliases.add(normalize(item.getAlias().getName()));
            } else if (item instanceof Table t) {
                if (t.getFullyQualifiedName() != null && !t.getFullyQualifiedName().isBlank()) {
                    aliases.add(normalize(t.getFullyQualifiedName()));
                }
                if (t.getName() != null && !t.getName().isBlank()) {
                    aliases.add(normalize(t.getName()));
                }
            }
        }

        private static boolean hasCorrelatedSelectSubquery(Expression expr, Set<String> outerAliases) {
            if (expr == null || outerAliases.isEmpty()) {
                return false;
            }
            boolean[] correlated = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(ParenthesedSelect ps, S context) {
                    inspectSubSelect(ps.getSelect());
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    inspectSubSelect(select instanceof ParenthesedSelect ps ? ps.getSelect() : select);
                    return null;
                }

                private void inspectSubSelect(Select sub) {
                    if (sub instanceof PlainSelect inner) {
                        Set<String> innerAliases = collectDirectAliases(inner);
                        if (referencesOuterAlias(inner, outerAliases, innerAliases)) {
                            correlated[0] = true;
                        }
                    }
                }
            }, null);
            return correlated[0];
        }

        private static boolean referencesOuterAlias(
                PlainSelect inner, Set<String> outerAliases, Set<String> innerAliases) {
            boolean[] found = {false};
            ExpressionVisitorAdapter<Void> finder = new ExpressionVisitorAdapter<>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    String q = qualifierOf(col);
                    if (q != null) {
                        String normQ = normalize(q);
                        if (outerAliases.contains(normQ) && !innerAliases.contains(normQ)) {
                            found[0] = true;
                        }
                    }
                    return null;
                }
            };
            if (inner.getWhere() != null) {
                inner.getWhere().accept(finder, null);
            }
            if (!found[0] && inner.getJoins() != null) {
                for (Join j : inner.getJoins()) {
                    if (j.getOnExpressions() != null) {
                        for (Expression on : j.getOnExpressions()) {
                            on.accept(finder, null);
                        }
                    }
                }
            }
            if (!found[0] && inner.getHaving() != null) {
                inner.getHaving().accept(finder, null);
            }
            return found[0];
        }

        private static void collectWhereColumnRefs(Expression where, Scope scope) {
            if (where == null) {
                return;
            }
            where.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        if (scope.rawWhereFilterColumns == null) {
                            scope.rawWhereFilterColumns = new ArrayList<>(4);
                        }
                        scope.rawWhereFilterColumns.add(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
        }

        private void collectHavingSignals(Expression having, Scope scope) {
            if (having == null) {
                return;
            }
            Expression unwrapped = unwrapSingleParens(having);
            if (unwrapped instanceof AndExpression and) {
                collectHavingSignals(and.getLeftExpression(), scope);
                collectHavingSignals(and.getRightExpression(), scope);
                return;
            }
            // Only scalar COUNT subqueries in HAVING count as existence checks; plain HAVING COUNT(col) > 0
            // is a standard post-GROUP BY group filter, not an EXISTS candidate.
            if (unwrapped instanceof ComparisonOperator cmp && isCountExistenceComparison(cmp, true)) {
                optimizerFlags |= StatementInfo.FLAG_COUNT_EXISTENCE_CHECK;
            }
            List<RawColumn> cols = new ArrayList<>(2);
            unwrapped.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    if (isRegularColumn(col)) {
                        cols.add(new RawColumn(qualifierOf(col), normalize(col.getColumnName())));
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }

                @Override
                public <S> Void visit(Select select, S context) {
                    return null;
                }
            }, null);
            if (!cols.isEmpty()) {
                if (scope.rawHavingColumns == null) {
                    scope.rawHavingColumns = new ArrayList<>(cols.size());
                }
                scope.rawHavingColumns.addAll(cols);
                if (!containsAggregate(unwrapped)) {
                    optimizerFlags |= StatementInfo.FLAG_HAVING_NON_AGGREGATE;
                    if (scope.rawHavingNonAggregateColumns == null) {
                        scope.rawHavingNonAggregateColumns = new ArrayList<>(cols.size());
                    }
                    scope.rawHavingNonAggregateColumns.addAll(cols);
                }
            }
        }

        private static boolean hasRollupOrCube(GroupByElement gb) {
            if (gb == null) {
                return false;
            }
            if (gb.isMysqlWithRollup()) {
                return true;
            }
            if (gb.getGroupingSets() != null && !gb.getGroupingSets().isEmpty()) {
                return true;
            }
            ExpressionList<?> exprs = gb.getGroupByExpressionList();
            if (exprs != null) {
                for (Object item : exprs) {
                    if (item instanceof Function fn && fn.getName() != null) {
                        String name = fn.getName().toLowerCase(Locale.ROOT);
                        if ("rollup".equals(name) || "cube".equals(name) || "grouping sets".equals(name)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private static void collectJoinKeyPairs(
                Expression expr, boolean isOuter, Scope scope, List<RawJoinKeyPair> perLeftJoinOut) {
            if (expr == null) {
                return;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child) {
                        collectJoinKeyPairs(child, isOuter, scope, perLeftJoinOut);
                    }
                }
                return;
            }
            if (expr instanceof AndExpression and) {
                collectJoinKeyPairs(and.getLeftExpression(), isOuter, scope, perLeftJoinOut);
                collectJoinKeyPairs(and.getRightExpression(), isOuter, scope, perLeftJoinOut);
                return;
            }
            if (expr instanceof EqualsTo eq) {
                Expression left = unwrapSingleParens(eq.getLeftExpression());
                Expression right = unwrapSingleParens(eq.getRightExpression());
                if (left instanceof Column lCol && isRegularColumn(lCol)
                        && right instanceof Column rCol && isRegularColumn(rCol)
                        && !isSameColumnSelfComparison(lCol, rCol)) {
                    RawJoinKeyPair pair = new RawJoinKeyPair(
                            new RawColumn(qualifierOf(lCol), normalize(lCol.getColumnName())),
                            new RawColumn(qualifierOf(rCol), normalize(rCol.getColumnName())),
                            isOuter);
                    if (scope.rawJoinKeyPairs == null) {
                        scope.rawJoinKeyPairs = new ArrayList<>(4);
                    }
                    scope.rawJoinKeyPairs.add(pair);
                    if (perLeftJoinOut != null) {
                        perLeftJoinOut.add(pair);
                    }
                }
            }
        }

        private static boolean hasCrossTableOrPredicate(Expression expr) {
            if (expr == null) {
                return false;
            }
            boolean[] found = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(OrExpression or, S context) {
                    Set<String> qualifiers = new HashSet<>(4);
                    or.accept(new ExpressionVisitorAdapter<Void>() {
                        @Override
                        public <S2> Void visit(Column col, S2 ctx2) {
                            String q = qualifierOf(col);
                            if (q != null) {
                                qualifiers.add(normalize(q));
                            }
                            return null;
                        }

                        @Override
                        public <S2> Void visit(ParenthesedSelect select, S2 ctx2) {
                            return null;
                        }

                        @Override
                        public <S2> Void visit(Select select, S2 ctx2) {
                            return null;
                        }
                    }, null);
                    if (qualifiers.size() >= 2) {
                        found[0] = true;
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }
            }, null);
            return found[0];
        }

        private static boolean hasNonStrictOuterWherePredicate(
                Expression where, List<RawLeftJoinInfo> leftJoins) {
            Set<String> rightKeys = new HashSet<>(leftJoins.size() * 2);
            for (RawLeftJoinInfo lj : leftJoins) {
                rightKeys.add(lj.rightInstanceKey);
            }
            boolean[] found = {false};
            where.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Function fn, S context) {
                    if (fn.getName() != null && "coalesce".equalsIgnoreCase(fn.getName())
                            && referencesAnyQualifier(fn, rightKeys)) {
                        found[0] = true;
                    }
                    return super.visit(fn, context);
                }

                @Override
                public <S> Void visit(IsDistinctExpression ide, S context) {
                    // Both IS DISTINCT FROM and IS NOT DISTINCT FROM are non-strict on NULL and block outer-join reduction.
                    if (referencesAnyQualifier(ide, rightKeys)) {
                        found[0] = true;
                    }
                    return super.visit(ide, context);
                }

                @Override
                public <S> Void visit(CaseExpression ce, S context) {
                    if (referencesAnyQualifier(ce, rightKeys)) {
                        found[0] = true;
                    }
                    return super.visit(ce, context);
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }
            }, null);
            return found[0];
        }

        private static boolean referencesAnyQualifier(Expression expr, Set<String> qualifiers) {
            boolean[] hit = {false};
            expr.accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Column col, S context) {
                    String q = qualifierOf(col);
                    if (q != null && qualifiers.contains(normalize(q))) {
                        hit[0] = true;
                    }
                    return null;
                }

                @Override
                public <S> Void visit(ParenthesedSelect select, S context) {
                    return null;
                }
            }, null);
            return hit[0];
        }

        /**
         * Resolves a predicate column strictly against {@code closed}'s OWN table instances —
         * NEVER inheriting aliases from enclosing outer scopes (prevents correlated outer-alias
         * bypasses like {@code EXISTS (SELECT 1 FROM orders o2 WHERE o.tenant_id = ?)}).
         */
        private static ColumnRef resolveLocalInstanceColumn(
                Scope closed, RawColumn raw, String singleInstanceKey) {
            if (raw.qualifier == null) {
                return singleInstanceKey != null ? new ColumnRef(singleInstanceKey, raw.column) : null;
            }
            String normQualifier = normalize(raw.qualifier);
            String instanceKey = closed.aliasToInstanceKey.get(normQualifier);
            if (instanceKey != null && !AMBIGUOUS_KEY.equals(instanceKey)) {
                return new ColumnRef(instanceKey, raw.column);
            }
            return null;
        }

        private static boolean isSameColumnSelfComparison(Column col, Expression other) {
            Expression unwrapped = unwrapParensAndCast(other);
            if (unwrapped instanceof Column otherCol && isRegularColumn(otherCol)) {
                String q1 = qualifierOf(col);
                String q2 = qualifierOf(otherCol);
                String c1 = normalize(col.getColumnName());
                String c2 = normalize(otherCol.getColumnName());
                if (!c1.equals(c2)) {
                    return false;
                }
                if (q1 == null || q2 == null) {
                    return true;
                }
                return normalize(q1).equals(normalize(q2));
            }
            return false;
        }

        private static void collectInnerJoinEqualities(Expression expr, Scope scope) {
            if (expr == null) {
                return;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child) {
                        collectInnerJoinEqualities(child, scope);
                    }
                }
                return;
            }
            if (expr instanceof AndExpression and) {
                collectInnerJoinEqualities(and.getLeftExpression(), scope);
                collectInnerJoinEqualities(and.getRightExpression(), scope);
                return;
            }
            if (expr instanceof EqualsTo eq
                    && eq.getLeftExpression() instanceof Column left && isRegularColumn(left)
                    && eq.getRightExpression() instanceof Column right && isRegularColumn(right)
                    && !isSameColumnSelfComparison(left, right)) {
                scope.innerJoinEqualities.add(new RawJoinEquality(
                        new RawColumn(qualifierOf(left), normalize(left.getColumnName())),
                        new RawColumn(qualifierOf(right), normalize(right.getColumnName()))));
            }
        }

        private static String instanceKeyOf(Table table) {
            if (table == null) {
                return null;
            }
            if (table.getAlias() != null && table.getAlias().getName() != null
                    && !table.getAlias().getName().isBlank()) {
                return normalize(table.getAlias().getName());
            }
            String fullName = table.getFullyQualifiedName();
            return (fullName == null || fullName.isBlank()) ? null : normalize(fullName);
        }

        /**
         * Extracts top-level conjunctive ({@code AND}) constraints from a {@code LEFT JOIN ... ON}
         * clause that safely constrain ONLY the right-hand table ({@code rightInstanceKey}):
         * directed column equalities ({@code left -> right}) and bound scalar/IN/ANY constraints
         * directly targeting {@code rightInstanceKey}. Never descends into {@code OR} or {@code NOT}.
         */
        private static void collectLeftJoinConstraints(Expression expr, String rightInstanceKey, Scope scope) {
            if (expr == null) {
                return;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child) {
                        collectLeftJoinConstraints(child, rightInstanceKey, scope);
                    }
                }
                return;
            }
            if (expr instanceof AndExpression and) {
                collectLeftJoinConstraints(and.getLeftExpression(), rightInstanceKey, scope);
                collectLeftJoinConstraints(and.getRightExpression(), rightInstanceKey, scope);
                return;
            }
            if (expr instanceof EqualsTo eq) {
                Expression left = eq.getLeftExpression();
                Expression right = eq.getRightExpression();
                if (left instanceof Column lCol && isRegularColumn(lCol)
                        && right instanceof Column rCol && isRegularColumn(rCol)
                        && !isSameColumnSelfComparison(lCol, rCol)) {
                    scope.leftJoinEqualities.add(new RawLeftJoinEquality(
                            new RawColumn(qualifierOf(lCol), normalize(lCol.getColumnName())),
                            new RawColumn(qualifierOf(rCol), normalize(rCol.getColumnName())),
                            rightInstanceKey));
                } else if (left instanceof Column col && isRegularColumn(col)) {
                    if (isBoundScalarValue(right)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, false, extractBoundScalar(right)));
                    } else if (isBoundAnyArrayValue(right)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, true, extractBoundAny(right)));
                    }
                } else if (right instanceof Column col && isRegularColumn(col)) {
                    if (isBoundScalarValue(left)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, false, extractBoundScalar(left)));
                    } else if (isBoundAnyArrayValue(left)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, true, extractBoundAny(left)));
                    }
                }
            } else if (expr instanceof InExpression inExpr && !inExpr.isNot()
                    && inExpr.getLeftExpression() instanceof Column col && isRegularColumn(col)
                    && inExpr.getRightExpression() instanceof ExpressionList<?> list
                    && !(inExpr.getRightExpression() instanceof ParenthesedSelect)
                    && !list.isEmpty() && allBoundScalarValues(list)) {
                scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                        new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                        rightInstanceKey, list.size() > 1, extractBoundList(list)));
            }
        }

        private static void recordRawBoundValues(Scope scope, RawColumn raw, BoundColumnValues values) {
            if (values == null || values.isEmpty()) {
                return;
            }
            if (scope.rawConjunctiveBoundValues == null) {
                scope.rawConjunctiveBoundValues = new HashMap<>(4);
            }
            scope.rawConjunctiveBoundValues.merge(raw, values, BoundColumnValues::merge);
        }

        private static BoundColumnValues extractBoundScalar(Expression expr) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (unwrapped instanceof JdbcParameter jp && jp.getIndex() != null) {
                return new BoundColumnValues(Set.of(jp.getIndex()), Set.of(), false);
            }
            if (unwrapped instanceof JdbcNamedParameter) {
                return new BoundColumnValues(Set.of(), Set.of(), true);
            }
            String canonical = canonicalLiteralString(unwrapped);
            if (canonical != null) {
                return new BoundColumnValues(Set.of(), Set.of(Fingerprints.hash(canonical)), false);
            }
            return new BoundColumnValues(Set.of(), Set.of(), true);
        }

        private static BoundColumnValues extractBoundList(ExpressionList<?> list) {
            Set<Integer> params = null;
            Set<String> hashes = null;
            boolean unverifiable = false;
            for (Object item : list) {
                if (item instanceof Expression e) {
                    BoundColumnValues bv = extractBoundScalar(e);
                    if (!bv.paramIndexes().isEmpty()) {
                        if (params == null) {
                            params = new HashSet<>(2);
                        }
                        params.addAll(bv.paramIndexes());
                    }
                    if (!bv.literalHashes().isEmpty()) {
                        if (hashes == null) {
                            hashes = new HashSet<>(2);
                        }
                        hashes.addAll(bv.literalHashes());
                    }
                    if (bv.hasUnverifiableBinding()) {
                        unverifiable = true;
                    }
                }
            }
            return new BoundColumnValues(
                    params == null ? Set.of() : params,
                    hashes == null ? Set.of() : hashes,
                    unverifiable);
        }

        private static BoundColumnValues extractBoundAny(Expression expr) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (unwrapped instanceof Function fn && fn.getParameters() != null && fn.getParameters().size() == 1) {
                Expression argExpr = fn.getParameters().get(0);
                Expression inner = unwrapParensAndCast(argExpr);
                if (inner instanceof JdbcParameter jp && jp.getIndex() != null) {
                    return new BoundColumnValues(Set.of(jp.getIndex()), Set.of(), false);
                }
                if (inner instanceof JdbcNamedParameter) {
                    return new BoundColumnValues(Set.of(), Set.of(), true);
                }
                if (inner instanceof net.sf.jsqlparser.expression.ArrayConstructor arr
                        && arr.getExpressions() != null && !arr.getExpressions().isEmpty()) {
                    Set<Integer> params = null;
                    Set<String> hashes = null;
                    boolean unverifiable = false;
                    for (Expression elem : arr.getExpressions()) {
                        BoundColumnValues bv = extractBoundScalar(elem);
                        if (!bv.paramIndexes().isEmpty()) {
                            if (params == null) {
                                params = new HashSet<>(2);
                            }
                            params.addAll(bv.paramIndexes());
                        }
                        if (!bv.literalHashes().isEmpty()) {
                            if (hashes == null) {
                                hashes = new HashSet<>(2);
                            }
                            hashes.addAll(bv.literalHashes());
                        }
                        if (bv.hasUnverifiableBinding()) {
                            unverifiable = true;
                        }
                    }
                    return new BoundColumnValues(
                            params == null ? Set.of() : params,
                            hashes == null ? Set.of() : hashes,
                            unverifiable);
                }
            }
            return new BoundColumnValues(Set.of(), Set.of(), true);
        }

        private static String canonicalLiteralString(Expression expr) {
            if (expr == null) {
                return null;
            }
            if (expr instanceof StringValue sv) {
                return sv.getValue() == null ? null : sv.getValue().trim();
            }
            if (expr instanceof LongValue lv) {
                return Long.toString(lv.getValue());
            }
            if (expr instanceof DoubleValue dv) {
                return java.math.BigDecimal.valueOf(dv.getValue()).stripTrailingZeros().toPlainString();
            }
            if (expr instanceof BooleanValue bv) {
                return Boolean.toString(bv.getValue());
            }
            if (expr instanceof net.sf.jsqlparser.expression.SignedExpression se) {
                String inner = canonicalLiteralString(unwrapParensAndCast(se.getExpression()));
                if (inner == null) {
                    return null;
                }
                return se.getSign() == '-' ? "-" + inner : inner;
            }
            if (expr instanceof DateValue dv && dv.getValue() != null) {
                return dv.getValue().toString();
            }
            if (expr instanceof TimeValue tv && tv.getValue() != null) {
                return tv.getValue().toString();
            }
            if (expr instanceof TimestampValue tsv && tsv.getValue() != null) {
                return tsv.getValue().toString();
            }
            return null;
        }

        /** Recognises PostgreSQL {@code = ANY(?)} / {@code = ANY(ARRAY[1, 2])} bound array predicates. */
        private static boolean isBoundAnyArrayValue(Expression expr) {
            Expression unwrapped = unwrapParensAndCast(expr);
            if (unwrapped instanceof Function fn && fn.getName() != null
                    && ("any".equalsIgnoreCase(fn.getName()) || "some".equalsIgnoreCase(fn.getName()))
                    && fn.getParameters() != null && fn.getParameters().size() == 1) {
                Object arg = fn.getParameters().get(0);
                if (arg instanceof Expression argExpr) {
                    Expression inner = unwrapParensAndCast(argExpr);
                    if (inner instanceof JdbcParameter || inner instanceof JdbcNamedParameter) {
                        return true;
                    }
                    if (inner instanceof net.sf.jsqlparser.expression.ArrayConstructor arr
                            && arr.getExpressions() != null && !arr.getExpressions().isEmpty()) {
                        for (Expression elem : arr.getExpressions()) {
                            if (!isBoundScalarValue(elem)) {
                                return false;
                            }
                        }
                        return true;
                    }
                }
            }
            return false;
        }

        private void recordOuterLimitAndFetch(Limit limit, Fetch fetch) {
            if (limit != null) {
                if (isUnboundedLimit(limit)) {
                    hasUnboundedOrDynamicLimit = true;
                } else {
                    Expression rowCount = limit.getRowCount();
                    if (rowCount instanceof LongValue lv) {
                        outerLimit = lv.getValue();
                    } else if (rowCount instanceof JdbcParameter || rowCount instanceof JdbcNamedParameter) {
                        outerHasParameterizedLimit = true;
                    } else if (rowCount != null) {
                        hasUnboundedOrDynamicLimit = true;
                    }
                }
            }
            if (fetch != null) {
                if (isUnboundedFetch(fetch)) {
                    hasUnboundedOrDynamicLimit = true;
                } else if (fetch.getFetchJdbcParameter() != null) {
                    outerHasParameterizedLimit = true;
                } else if (fetch.getExpression() != null) {
                    Expression expr = fetch.getExpression();
                    if (expr instanceof LongValue lv) {
                        outerLimit = lv.getValue();
                    } else if (expr instanceof JdbcParameter || expr instanceof JdbcNamedParameter) {
                        outerHasParameterizedLimit = true;
                    } else {
                        hasUnboundedOrDynamicLimit = true;
                    }
                } else if (fetch.getRowCount() > 0) {
                    outerLimit = fetch.getRowCount();
                }
            }
        }

        private static boolean isUnboundedLimit(Limit limit) {
            return limit.isLimitAll()
                    || limit.isLimitNull()
                    || (limit.getPercentUnit() != null && !limit.getPercentUnit().isBlank());
        }

        private static boolean isUnboundedFetch(Fetch fetch) {
            String raw = fetch.toString().toUpperCase(Locale.ROOT);
            if (raw.contains("TIES") || raw.contains("PERCENT")) {
                return true;
            }
            if (fetch.getFetchParameters() != null) {
                for (String p : fetch.getFetchParameters()) {
                    if (p != null) {
                        String up = p.toUpperCase(Locale.ROOT);
                        if (up.contains("PERCENT") || up.contains("TIES")) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private void recordLimitRowCount(Limit limit) {
            if (limit == null) {
                return;
            }
            if (isUnboundedLimit(limit)) {
                hasUnboundedOrDynamicLimit = true;
                return;
            }
            recordLimitExpression(limit.getRowCount());
        }

        private void recordFetchRowCount(Fetch fetch) {
            if (fetch == null) {
                return;
            }
            if (isUnboundedFetch(fetch)) {
                hasUnboundedOrDynamicLimit = true;
                return;
            }
            if (fetch.getFetchJdbcParameter() != null) {
                hasParameterizedLimit = true;
            }
            if (fetch.getExpression() != null) {
                recordLimitExpression(fetch.getExpression());
            } else if (fetch.getRowCount() > 0) {
                long v = fetch.getRowCount();
                if (maxLimit == null || v > maxLimit) {
                    maxLimit = v;
                }
            }
        }

        private void recordLimitExpression(Expression expr) {
            if (expr instanceof LongValue lv) {
                long value = lv.getValue();
                if (maxLimit == null || value > maxLimit) {
                    maxLimit = value;
                }
            } else if (expr instanceof JdbcParameter || expr instanceof JdbcNamedParameter) {
                hasParameterizedLimit = true;
            } else if (expr != null) {
                hasUnboundedOrDynamicLimit = true;
            }
        }

        private String lookupAlias(Scope closed, String normQualifier) {
            String direct = closed.aliasToTable.get(normQualifier);
            if (direct != null) {
                return direct;
            }
            for (Scope outer : scopes) {
                String found = outer.aliasToTable.get(normQualifier);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }

        private void recordOffset(Offset offset) {
            if (offset == null) {
                return;
            }
            recordOffsetExpression(offset.getOffset());
        }

        private void recordLimitOffset(Limit limit) {
            if (limit == null) {
                return;
            }
            recordOffsetExpression(limit.getOffset());
        }

        private void recordOffsetExpression(Expression expr) {
            if (expr == null) {
                return;
            }
            if (expr instanceof LongValue lv) {
                long value = lv.getValue();
                if (maxOffset == null || value > maxOffset) {
                    maxOffset = value;
                }
            } else if (expr instanceof JdbcParameter jp && jp.getIndex() != null) {
                offsetParamIndexes.add(jp.getIndex());
            } else {
                hasDynamicOrUnboundedOffset = true;
            }
        }

        private static boolean startsWithPercent(Expression expr) {
            if (expr == null) {
                return false;
            }
            if (expr instanceof StringValue sv) {
                String val = sv.getValue();
                return val != null && val.startsWith("%");
            }
            if (expr instanceof Concat concat) {
                return startsWithPercent(concat.getLeftExpression());
            }
            if (expr instanceof Function fn
                    && fn.getName() != null
                    && fn.getName().equalsIgnoreCase("concat")
                    && fn.getParameters() != null
                    && !fn.getParameters().isEmpty()) {
                return startsWithPercent(fn.getParameters().get(0));
            }
            return false;
        }

        private static Integer leadingParamIndex(Expression expr) {
            if (expr == null) {
                return null;
            }
            if (expr instanceof JdbcParameter jp) {
                return jp.getIndex();
            }
            if (expr instanceof Concat concat) {
                return leadingParamIndex(concat.getLeftExpression());
            }
            if (expr instanceof Function fn
                    && fn.getName() != null
                    && fn.getName().equalsIgnoreCase("concat")
                    && fn.getParameters() != null
                    && !fn.getParameters().isEmpty()) {
                return leadingParamIndex(fn.getParameters().get(0));
            }
            return null;
        }

        /**
         * Detects constant always-true WHERE/ON predicates such as {@code 1 = 1}, {@code -1 = -1},
         * {@code id = id}, {@code true}, {@code NOT (1 > 2)}, {@code 1 < 2}, {@code 1 IN (1)},
         * {@code 1 BETWEEN 0 AND 2}, {@code 'a' LIKE 'a'}, {@code 1 IS NOT DISTINCT FROM 1},
         * {@code EXISTS (SELECT 1)}, {@code CASE WHEN 1 = 1 THEN true END}, {@code 1 IS NOT NULL},
         * {@code true::boolean}, {@code 1 <> 2}, or {@code cond OR 1 = 1}.
         */
        private static boolean isAlwaysTrue(Expression expr) {
            if (expr == null) {
                return false;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                return isAlwaysTrue(pel.get(0));
            }
            if (expr instanceof CastExpression cast) {
                return isAlwaysTrue(cast.getLeftExpression());
            }
            if (expr instanceof NotExpression notExpr) {
                return isAlwaysFalse(notExpr.getExpression());
            }
            if (expr instanceof BooleanValue bv) {
                return bv.getValue();
            }
            if (expr instanceof Column col && col.getTable() == null
                    && "true".equalsIgnoreCase(col.getColumnName())) {
                return true;
            }
            if (expr instanceof OrExpression or) {
                return isAlwaysTrue(or.getLeftExpression()) || isAlwaysTrue(or.getRightExpression());
            }
            if (expr instanceof AndExpression and) {
                return isAlwaysTrue(and.getLeftExpression()) && isAlwaysTrue(and.getRightExpression());
            }
            if (expr instanceof EqualsTo eq) {
                if (isSelfColumnComparison(eq.getLeftExpression(), eq.getRightExpression())) {
                    return true;
                }
                Object left = literalValue(eq.getLeftExpression());
                Object right = literalValue(eq.getRightExpression());
                return left != null && right != null && literalValuesEqual(left, right);
            }
            if (expr instanceof NotEqualsTo neq) {
                Object left = literalValue(neq.getLeftExpression());
                Object right = literalValue(neq.getRightExpression());
                return left != null && right != null && !literalValuesEqual(left, right);
            }
            if (expr instanceof MinorThan lt) {
                return compareNumericLiterals(lt.getLeftExpression(), lt.getRightExpression(), -1, false);
            }
            if (expr instanceof MinorThanEquals lte) {
                return isSelfColumnComparison(lte.getLeftExpression(), lte.getRightExpression())
                        || compareNumericLiterals(lte.getLeftExpression(), lte.getRightExpression(), -1, true);
            }
            if (expr instanceof GreaterThan gt) {
                return compareNumericLiterals(gt.getLeftExpression(), gt.getRightExpression(), 1, false);
            }
            if (expr instanceof GreaterThanEquals gte) {
                return isSelfColumnComparison(gte.getLeftExpression(), gte.getRightExpression())
                        || compareNumericLiterals(gte.getLeftExpression(), gte.getRightExpression(), 1, true);
            }
            if (expr instanceof IsNullExpression isNull) {
                if (isNull.isNot()) {
                    return literalValue(isNull.getLeftExpression()) != null;
                }
                return isNullLiteral(isNull.getLeftExpression());
            }
            if (expr instanceof InExpression inExpr) {
                return evaluateConstantIn(inExpr, true);
            }
            if (expr instanceof Between between) {
                return evaluateConstantBetween(between, true);
            }
            if (expr instanceof LikeExpression like) {
                return evaluateConstantLike(like, true);
            }
            if (expr instanceof IsDistinctExpression ide) {
                return evaluateConstantIsDistinct(ide, true);
            }
            if (expr instanceof ExistsExpression exists) {
                return !exists.isNot() && isAlwaysNonEmptySubquery(exists.getRightExpression());
            }
            if (expr instanceof CaseExpression caseExpr) {
                return evaluateConstantCase(caseExpr, true);
            }
            return false;
        }

        private static boolean isAlwaysFalse(Expression expr) {
            if (expr == null) {
                return false;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                return isAlwaysFalse(pel.get(0));
            }
            if (expr instanceof CastExpression cast) {
                return isAlwaysFalse(cast.getLeftExpression());
            }
            if (expr instanceof NotExpression notExpr) {
                return isAlwaysTrue(notExpr.getExpression());
            }
            if (expr instanceof BooleanValue bv) {
                return !bv.getValue();
            }
            if (expr instanceof Column col && col.getTable() == null
                    && "false".equalsIgnoreCase(col.getColumnName())) {
                return true;
            }
            if (expr instanceof AndExpression and) {
                return isAlwaysFalse(and.getLeftExpression()) || isAlwaysFalse(and.getRightExpression());
            }
            if (expr instanceof OrExpression or) {
                return isAlwaysFalse(or.getLeftExpression()) && isAlwaysFalse(or.getRightExpression());
            }
            if (expr instanceof EqualsTo eq) {
                Object left = literalValue(eq.getLeftExpression());
                Object right = literalValue(eq.getRightExpression());
                return left != null && right != null && !literalValuesEqual(left, right);
            }
            if (expr instanceof NotEqualsTo neq) {
                if (isSelfColumnComparison(neq.getLeftExpression(), neq.getRightExpression())) {
                    return true;
                }
                Object left = literalValue(neq.getLeftExpression());
                Object right = literalValue(neq.getRightExpression());
                return left != null && right != null && literalValuesEqual(left, right);
            }
            if (expr instanceof MinorThan lt) {
                return isSelfColumnComparison(lt.getLeftExpression(), lt.getRightExpression())
                        || compareNumericLiterals(lt.getLeftExpression(), lt.getRightExpression(), 1, true);
            }
            if (expr instanceof MinorThanEquals lte) {
                return compareNumericLiterals(lte.getLeftExpression(), lte.getRightExpression(), 1, false);
            }
            if (expr instanceof GreaterThan gt) {
                return isSelfColumnComparison(gt.getLeftExpression(), gt.getRightExpression())
                        || compareNumericLiterals(gt.getLeftExpression(), gt.getRightExpression(), -1, true);
            }
            if (expr instanceof GreaterThanEquals gte) {
                return compareNumericLiterals(gte.getLeftExpression(), gte.getRightExpression(), -1, false);
            }
            if (expr instanceof IsNullExpression isNull) {
                if (!isNull.isNot()) {
                    return literalValue(isNull.getLeftExpression()) != null;
                }
                return isNullLiteral(isNull.getLeftExpression());
            }
            if (expr instanceof InExpression inExpr) {
                return evaluateConstantIn(inExpr, false);
            }
            if (expr instanceof Between between) {
                return evaluateConstantBetween(between, false);
            }
            if (expr instanceof LikeExpression like) {
                return evaluateConstantLike(like, false);
            }
            if (expr instanceof IsDistinctExpression ide) {
                return evaluateConstantIsDistinct(ide, false);
            }
            if (expr instanceof ExistsExpression exists) {
                return exists.isNot() && isAlwaysNonEmptySubquery(exists.getRightExpression());
            }
            if (expr instanceof CaseExpression caseExpr) {
                return evaluateConstantCase(caseExpr, false);
            }
            return false;
        }

        private static boolean isSelfColumnComparison(Expression left, Expression right) {
            Expression uLeft = unwrapParensAndCast(left);
            return uLeft instanceof Column lc && isRegularColumn(lc) && isSameColumnSelfComparison(lc, right);
        }

        private static boolean evaluateConstantIn(InExpression inExpr, boolean wantTrue) {
            if (!(inExpr.getRightExpression() instanceof ExpressionList<?> list)
                    || inExpr.getRightExpression() instanceof ParenthesedSelect
                    || list.isEmpty()) {
                return false;
            }
            Expression leftExpr = inExpr.getLeftExpression();
            Object leftVal = literalValue(leftExpr);
            if (leftVal == null) {
                if (wantTrue && !inExpr.isNot()) {
                    for (Object item : list) {
                        if (item instanceof Expression e && isSelfColumnComparison(leftExpr, e)) {
                            return true;
                        }
                    }
                }
                return false;
            }
            boolean allLiterals = true;
            boolean matched = false;
            for (Object item : list) {
                if (!(item instanceof Expression e)) {
                    allLiterals = false;
                    continue;
                }
                Object itemVal = literalValue(e);
                if (itemVal == null) {
                    allLiterals = false;
                } else if (literalValuesEqual(leftVal, itemVal)) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                boolean result = !inExpr.isNot();
                return wantTrue ? result : !result;
            }
            if (allLiterals) {
                boolean result = inExpr.isNot();
                return wantTrue ? result : !result;
            }
            return false;
        }

        private static boolean evaluateConstantBetween(Between between, boolean wantTrue) {
            Object v = literalValue(between.getLeftExpression());
            Object lo = literalValue(between.getBetweenExpressionStart());
            Object hi = literalValue(between.getBetweenExpressionEnd());
            if (v == null || lo == null || hi == null) {
                return false;
            }
            Boolean inRange = null;
            if (v instanceof Number vn && lo instanceof Number lon && hi instanceof Number hin) {
                inRange = Double.compare(vn.doubleValue(), lon.doubleValue()) >= 0
                        && Double.compare(vn.doubleValue(), hin.doubleValue()) <= 0;
            } else if (v instanceof String vs && lo instanceof String los && hi instanceof String his) {
                inRange = vs.compareTo(los) >= 0 && vs.compareTo(his) <= 0;
            }
            if (inRange == null) {
                return false;
            }
            boolean result = between.isNot() ? !inRange : inRange;
            return wantTrue ? result : !result;
        }

        private static boolean evaluateConstantLike(LikeExpression like, boolean wantTrue) {
            Object left = literalValue(like.getLeftExpression());
            Object right = literalValue(like.getRightExpression());
            if (!(left instanceof String ls) || !(right instanceof String rs)) {
                return false;
            }
            boolean matched = sqlLikeMatches(ls, rs, like.isCaseInsensitive());
            boolean result = like.isNot() ? !matched : matched;
            return wantTrue ? result : !result;
        }

        private static boolean sqlLikeMatches(String text, String pattern, boolean caseInsensitive) {
            String t = caseInsensitive ? text.toLowerCase(Locale.ROOT) : text;
            String p = caseInsensitive ? pattern.toLowerCase(Locale.ROOT) : pattern;
            int ti = 0;
            int pi = 0;
            int starIdx = -1;
            int matchIdx = 0;
            while (ti < t.length()) {
                if (pi < p.length() && (p.charAt(pi) == '_' || p.charAt(pi) == t.charAt(ti))) {
                    ti++;
                    pi++;
                } else if (pi < p.length() && p.charAt(pi) == '%') {
                    starIdx = pi;
                    matchIdx = ti;
                    pi++;
                } else if (starIdx != -1) {
                    pi = starIdx + 1;
                    matchIdx++;
                    ti = matchIdx;
                } else {
                    return false;
                }
            }
            while (pi < p.length() && p.charAt(pi) == '%') {
                pi++;
            }
            return pi == p.length();
        }

        private static boolean evaluateConstantIsDistinct(IsDistinctExpression ide, boolean wantTrue) {
            Expression l = ide.getLeftExpression();
            Expression r = ide.getRightExpression();
            Boolean equal = null;
            if (isSelfColumnComparison(l, r)) {
                equal = true;
            } else {
                boolean lNull = isNullLiteral(l);
                boolean rNull = isNullLiteral(r);
                if (lNull && rNull) {
                    equal = true;
                } else {
                    Object lv = literalValue(l);
                    Object rv = literalValue(r);
                    if ((lNull && rv != null) || (rNull && lv != null)) {
                        equal = false;
                    } else if (lv != null && rv != null) {
                        equal = literalValuesEqual(lv, rv);
                    }
                }
            }
            if (equal == null) {
                return false;
            }
            boolean result = ide.isNot() ? equal : !equal;
            return wantTrue ? result : !result;
        }

        private static boolean isAlwaysNonEmptySubquery(Expression expr) {
            Expression unwrapped = unwrapSingleParens(expr);
            Select sel = null;
            if (unwrapped instanceof ParenthesedSelect ps) {
                sel = ps.getSelect();
            } else if (unwrapped instanceof Select s) {
                sel = s;
            }
            if (sel instanceof PlainSelect plain) {
                if (plain.getFromItem() != null) {
                    return false;
                }
                if (plain.getWhere() != null && !isAlwaysTrue(plain.getWhere())) {
                    return false;
                }
                if (plain.getLimit() != null) {
                    Object rowCount = literalValue(plain.getLimit().getRowCount());
                    if (rowCount instanceof Number n && n.longValue() <= 0L) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }

        private static boolean evaluateConstantCase(CaseExpression ce, boolean wantTrue) {
            List<WhenClause> whens = ce.getWhenClauses();
            if (whens == null || whens.isEmpty()) {
                return wantTrue ? isAlwaysTrue(ce.getElseExpression()) : isAlwaysFalse(ce.getElseExpression());
            }
            if (ce.getSwitchExpression() == null) {
                boolean allStaticFalse = true;
                boolean allBranchesMatch = true;
                for (WhenClause wc : whens) {
                    if (wc == null) {
                        continue;
                    }
                    if (allStaticFalse && isAlwaysTrue(wc.getWhenExpression())) {
                        return wantTrue ? isAlwaysTrue(wc.getThenExpression()) : isAlwaysFalse(wc.getThenExpression());
                    }
                    if (!isAlwaysFalse(wc.getWhenExpression())) {
                        allStaticFalse = false;
                        boolean branchOk = wantTrue
                                ? isAlwaysTrue(wc.getThenExpression())
                                : isAlwaysFalse(wc.getThenExpression());
                        if (!branchOk) {
                            allBranchesMatch = false;
                        }
                    }
                }
                if (allStaticFalse) {
                    return wantTrue ? isAlwaysTrue(ce.getElseExpression()) : isAlwaysFalse(ce.getElseExpression());
                }
                return allBranchesMatch && ce.getElseExpression() != null
                        && (wantTrue ? isAlwaysTrue(ce.getElseExpression()) : isAlwaysFalse(ce.getElseExpression()));
            } else {
                Object sw = literalValue(ce.getSwitchExpression());
                if (sw == null) {
                    return false;
                }
                for (WhenClause wc : whens) {
                    if (wc == null) {
                        continue;
                    }
                    Object wv = literalValue(wc.getWhenExpression());
                    if (wv == null) {
                        return false;
                    }
                    if (literalValuesEqual(sw, wv)) {
                        return wantTrue ? isAlwaysTrue(wc.getThenExpression()) : isAlwaysFalse(wc.getThenExpression());
                    }
                }
                return wantTrue ? isAlwaysTrue(ce.getElseExpression()) : isAlwaysFalse(ce.getElseExpression());
            }
        }

        private static boolean literalValuesEqual(Object left, Object right) {
            if (left instanceof Number ln && right instanceof Number rn) {
                return Double.compare(ln.doubleValue(), rn.doubleValue()) == 0;
            }
            return Objects.equals(left, right);
        }

        private static boolean compareNumericLiterals(
                Expression leftExpr, Expression rightExpr, int expectedSign, boolean allowEqual) {
            Object left = literalValue(leftExpr);
            Object right = literalValue(rightExpr);
            if (!(left instanceof Number ln) || !(right instanceof Number rn)) {
                return false;
            }
            int cmp = Double.compare(ln.doubleValue(), rn.doubleValue());
            return (allowEqual && cmp == 0) || (expectedSign < 0 ? cmp < 0 : cmp > 0);
        }

        private static Object literalValue(Expression expr) {
            if (expr == null) {
                return null;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                return literalValue(pel.get(0));
            }
            if (expr instanceof SignedExpression se) {
                Object inner = literalValue(se.getExpression());
                if (inner instanceof Long l) {
                    return se.getSign() == '-' ? -l : l;
                }
                if (inner instanceof Double d) {
                    return se.getSign() == '-' ? -d : d;
                }
                return null;
            }
            if (expr instanceof LongValue lv) {
                return lv.getValue();
            }
            if (expr instanceof DoubleValue dv) {
                return dv.getValue();
            }
            if (expr instanceof StringValue sv) {
                return sv.getValue();
            }
            if (expr instanceof BooleanValue bv) {
                return bv.getValue();
            }
            if (expr instanceof Addition add) {
                Object l = literalValue(add.getLeftExpression());
                Object r = literalValue(add.getRightExpression());
                if (l instanceof Long ll && r instanceof Long rl) {
                    return ll + rl;
                }
                if (l instanceof Number ln && r instanceof Number rn) {
                    return ln.doubleValue() + rn.doubleValue();
                }
                return null;
            }
            if (expr instanceof Subtraction sub) {
                Object l = literalValue(sub.getLeftExpression());
                Object r = literalValue(sub.getRightExpression());
                if (l instanceof Long ll && r instanceof Long rl) {
                    return ll - rl;
                }
                if (l instanceof Number ln && r instanceof Number rn) {
                    return ln.doubleValue() - rn.doubleValue();
                }
                return null;
            }
            if (expr instanceof Multiplication mul) {
                Object l = literalValue(mul.getLeftExpression());
                Object r = literalValue(mul.getRightExpression());
                if (l instanceof Long ll && r instanceof Long rl) {
                    return ll * rl;
                }
                if (l instanceof Number ln && r instanceof Number rn) {
                    return ln.doubleValue() * rn.doubleValue();
                }
                return null;
            }
            return null;
        }

        private Metrics toMetrics(Set<String> tables) {
            while (!scopes.isEmpty()) {
                resolveAndPopScope();
            }
            Set<String> mergedTables;
            if (discoveredBaseTables.isEmpty()) {
                mergedTables = tables;
            } else {
                mergedTables = new HashSet<>(tables);
                mergedTables.addAll(discoveredBaseTables);
            }
            QueryComplexity complexity = new QueryComplexity(
                    maxLimit,
                    hasParameterizedLimit,
                    outerLimit,
                    outerHasParameterizedLimit,
                    hasUnboundedOrDynamicLimit,
                    joinCount,
                    hasCartesianJoin,
                    maxSubqueryDepth,
                    visitedWithItems.size(),
                    hasRecursiveCte,
                    hasRowLock,
                    hasNowaitOrSkipLocked,
                    hasAmplifyingFunction,
                    setOperationCount,
                    invokedFunctions,
                    hasDynamicOrUnboundedOffset,
                    invokedFunctionsOverflow,
                    unionDistinctCount,
                    correlatedSubqueryCount,
                    materializedCteCount);
            return new Metrics(
                    mergedTables,
                    modifiedTables,
                    unscopedModifiedTables,
                    resolvedColumns,
                    resolvedFunctions,
                    selectsAllColumns,
                    hasLeadingWildcardLike,
                    likeParamIndexes,
                    hasUnsafeWrite,
                    maxOffset,
                    offsetParamIndexes,
                    resolvedFilterColumns,
                    resolvedComparisons,
                    hasAggregateOrGroupBy,
                    maxInListSize,
                    orderByColumns,
                    collectedScopes,
                    complexity.isEmpty() ? QueryComplexity.EMPTY : complexity,
                    resolvedValueReturningColumns,
                    hasReturning,
                    hasMySqlSelectInto,
                    optimizerFlags,
                    resolvedNotInSubqueries == null ? List.of() : resolvedNotInSubqueries,
                    resolvedNegativeFilterColumns == null ? Set.of() : resolvedNegativeFilterColumns,
                    resolvedOrPredicateColumns == null ? Set.of() : resolvedOrPredicateColumns,
                    resolvedIlikeColumns == null ? Set.of() : resolvedIlikeColumns);
        }

        private static String normalize(String identifier) {
            String trimmed = identifier.trim();
            if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed = trimmed.substring(1, trimmed.length() - 1);
            }
            return trimmed.toLowerCase(Locale.ROOT);
        }
    }
}
