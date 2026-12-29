package io.github.wadiobao.dboptz.sql.internal.parse;

import io.github.wadiobao.dboptz.sql.api.ColumnComparisonRef;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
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
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.operators.arithmetic.Concat;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.ReturningClause;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.StatementFeatures;
import net.sf.jsqlparser.statement.StmtFeature;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.insert.ConflictActionType;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.Fetch;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableStatement;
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
                effectsOf(s),
                metrics.filterColumns,
                metrics.columnComparisons,
                metrics.hasAggregateOrGroupBy,
                metrics.maxInListSize,
                metrics.orderByColumns,
                metrics.queryScopes,
                metrics.complexity,
                metrics.valueReturningColumns);
    }

    /**
     * Asks the parser what the statement may do. If the analysis itself fails, the answer is the
     * most pessimistic one, so a guard blocks rather than lets the statement through.
     */
    private Effects effectsOf(Statement s) {
        try {
            StatementFeatures f = s.getFeatures(pure);
            Set<String> unresolved = f.getUnresolvedReferences() == null
                    ? Set.of() : new HashSet<>(f.getUnresolvedReferences());
            return new Effects(
                    f.may(StmtFeature.READS_DATA),
                    f.returnsResultSet(),
                    f.mayModifyData(),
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
            Set<ColumnRef> valueReturningColumns) {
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
                "generate_series", "generate_subscripts", "unnest", "repeat", "lpad", "rpad",
                "regexp_matches", "regexp_split_to_table", "jsonb_array_elements", "jsonb_each", "xmlparse");

        private static final int MAX_TRACKED_FUNCTIONS = 64;

        /** PostgreSQL whole-row composite serialization functions (e.g. row_to_json(u)). */
        private static final Set<String> WHOLE_ROW_FUNCTIONS = Set.of(
                "row_to_json", "to_json", "to_jsonb", "hstore");

        private static final String AMBIGUOUS_KEY = "<AMBIGUOUS>";

        private final Statement rootStatement;
        private final Set<String> modifiedTables = new HashSet<>();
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
        private boolean hasRowLock;
        private boolean hasNowaitOrSkipLocked;
        private boolean hasAmplifyingFunction;
        private int setOperationCount;
        private final Set<String> invokedFunctions = new HashSet<>();
        private boolean selectsAllColumns;
        private boolean hasLeadingWildcardLike;
        private boolean hasUnsafeWrite;
        private boolean hasAggregateOrGroupBy;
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

        private record RawLeftJoinBound(RawColumn column, String rightInstanceKey, boolean multiValue) {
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
            final List<RawColumn> rawUpdateTargetColumns = new ArrayList<>();
            final List<RawColumn> rawSelfReferencingUpdateColumns = new ArrayList<>();
            final List<RawJoinEquality> innerJoinEqualities = new ArrayList<>();
            final List<RawLeftJoinEquality> leftJoinEqualities = new ArrayList<>();
            final List<RawLeftJoinBound> leftJoinBoundColumns = new ArrayList<>();
            final Set<String> insertTargetColumns = new HashSet<>();
            final Set<String> insertNullColumns = new HashSet<>();
            final Set<String> projectedBareNames = new HashSet<>();
            boolean hasExplicitInsertColumns;
            boolean hasOuterJoin;
            final List<RawComparison> rawComparisons = new ArrayList<>();
            final List<RawFunctionOnColumn> rawFunctions = new ArrayList<>();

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
                return;
            }
            scope.directTables.add(fullName);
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
            if (withItem.isRecursive()) {
                hasRecursiveCte = true;
            }
            if (withItem.getAliasName() != null) {
                scopes.peek().cteNames.add(normalize(withItem.getAliasName()));
            }
            return super.visit(withItem, context);
        }

        @Override
        public <S> Void visit(Function function, S context) {
            if (function.getName() != null) {
                String lower = function.getName().toLowerCase(Locale.ROOT);
                if (invokedFunctions.size() < MAX_TRACKED_FUNCTIONS) {
                    invokedFunctions.add(lower);
                }
                if (AMPLIFYING_FUNCTIONS.contains(lower)) {
                    hasAmplifyingFunction = true;
                }
                if (WHOLE_ROW_FUNCTIONS.contains(lower) && function.getParameters() != null) {
                    for (Object arg : function.getParameters()) {
                        if (arg instanceof Column col && col.getTable() == null && col.getColumnName() != null) {
                            scopes.peek().projectedBareNames.add(normalize(col.getColumnName()));
                        }
                    }
                }
            }
            return super.visit(function, context);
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
            if (plainSelect.getIntoTables() != null) {
                for (Table t : plainSelect.getIntoTables()) {
                    recordModifiedTable(t);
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
                if (plainSelect.getSelectItems() != null) {
                    for (SelectItem<?> item : plainSelect.getSelectItems()) {
                        if (item == null) {
                            continue;
                        }
                        Expression expr = item.getExpression();
                        if (expr instanceof AllColumns) {
                            selectsAllColumns = true;
                        } else {
                            if (expr instanceof Column col && col.getTable() == null
                                    && col.getColumnName() != null) {
                                scope.projectedBareNames.add(normalize(col.getColumnName()));
                            }
                            collectValueReturningColumns(expr, scope);
                        }
                        if (selectDepth == 1 && containsAggregate(expr)) {
                            hasAggregateOrGroupBy = true;
                        }
                    }
                }
                if (plainSelect.getWhere() != null) {
                    collectPredicateFunctions(plainSelect.getWhere(), true);
                }
                if (plainSelect.getJoins() != null) {
                    for (Join join : plainSelect.getJoins()) {
                        joinCount++;
                        boolean isOuter = join.isLeft() || join.isRight() || join.isFull() || join.isOuter();
                        if (isOuter) {
                            scope.hasOuterJoin = true;
                        }
                        boolean hasOn = join.getOnExpressions() != null && !join.getOnExpressions().isEmpty();
                        boolean hasUsing = join.getUsingColumns() != null && !join.getUsingColumns().isEmpty();
                        if (join.isCross() || join.isSimple() || (!join.isNatural() && !hasOn && !hasUsing)) {
                            hasCartesianJoin = true;
                        }
                        if (hasOn) {
                            String leftJoinRightKey = (join.isLeft() && !join.isRight() && !join.isFull()
                                    && join.getFromItem() instanceof Table rightTbl)
                                    ? instanceKeyOf(rightTbl)
                                    : null;
                            for (Expression onExpr : join.getOnExpressions()) {
                                if (isAlwaysTrue(onExpr)) {
                                    hasCartesianJoin = true;
                                }
                                collectPredicateFunctions(onExpr, false);
                                if (!isOuter) {
                                    collectInnerJoinEqualities(onExpr, scope);
                                } else if (leftJoinRightKey != null) {
                                    collectLeftJoinConstraints(onExpr, leftJoinRightKey, scope);
                                }
                            }
                        }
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
            return super.visit(setOpList, context);
        }

        private void inspectReturningClause(ReturningClause returningClause) {
            if (returningClause == null) {
                return;
            }
            for (SelectItem<?> item : returningClause) {
                if (item == null) {
                    continue;
                }
                if (item.getExpression() instanceof AllColumns) {
                    selectsAllColumns = true;
                } else {
                    collectValueReturningColumns(item.getExpression(), scopes.peek());
                }
            }
        }

        private static void collectValueReturningColumns(Expression expr, Scope scope) {
            if (expr == null || scope == null) {
                return;
            }
            if (expr instanceof Column col && isRegularColumn(col)) {
                scope.rawValueReturningColumns.add(new RawColumn(qualifierOf(col), col.getColumnName()));
                return;
            }
            if (expr instanceof Function fn) {
                String fnName = fn.getName() != null ? fn.getName().toLowerCase(Locale.ROOT) : "";
                // Plain COUNT(*) / COUNT(1) / COUNT(col) only returns row cardinality, never raw values;
                // complex expressions like COUNT(CASE WHEN cccd LIKE '0%' THEN 1 END) remain inspected.
                if ("count".equals(fnName)) {
                    if (fn.getParameters() == null || fn.getParameters().isEmpty()) {
                        return;
                    }
                    if (fn.getParameters().size() == 1) {
                        Object onlyArg = fn.getParameters().get(0);
                        if (onlyArg instanceof AllColumns
                                || onlyArg instanceof Column
                                || onlyArg instanceof LongValue) {
                            return;
                        }
                    }
                }
                if (fn.getParameters() != null) {
                    for (Object arg : fn.getParameters()) {
                        if (arg instanceof Expression child) {
                            collectValueReturningColumns(child, scope);
                        }
                    }
                }
                return;
            }
            if (expr instanceof net.sf.jsqlparser.expression.BinaryExpression bin) {
                collectValueReturningColumns(bin.getLeftExpression(), scope);
                collectValueReturningColumns(bin.getRightExpression(), scope);
                return;
            }
            if (expr instanceof CastExpression cast) {
                collectValueReturningColumns(cast.getLeftExpression(), scope);
                return;
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child) {
                        collectValueReturningColumns(child, scope);
                    }
                }
                return;
            }
            if (expr instanceof net.sf.jsqlparser.expression.CaseExpression caseExpr) {
                collectValueReturningColumns(caseExpr.getSwitchExpression(), scope);
                if (caseExpr.getWhenClauses() != null) {
                    for (var wc : caseExpr.getWhenClauses()) {
                        collectValueReturningColumns(wc.getWhenExpression(), scope);
                        collectValueReturningColumns(wc.getThenExpression(), scope);
                    }
                }
                collectValueReturningColumns(caseExpr.getElseExpression(), scope);
            }
        }

        private static boolean expressionReferencesColumn(Expression expr, String normalizedColName) {
            if (expr == null || normalizedColName == null) {
                return false;
            }
            if (expr instanceof Column col && col.getColumnName() != null) {
                return normalizedColName.equals(normalize(col.getColumnName()));
            }
            if (expr instanceof net.sf.jsqlparser.expression.BinaryExpression bin) {
                return expressionReferencesColumn(bin.getLeftExpression(), normalizedColName)
                        || expressionReferencesColumn(bin.getRightExpression(), normalizedColName);
            }
            if (expr instanceof CastExpression cast) {
                return expressionReferencesColumn(cast.getLeftExpression(), normalizedColName);
            }
            if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child && expressionReferencesColumn(child, normalizedColName)) {
                        return true;
                    }
                }
            }
            if (expr instanceof Function fn && fn.getParameters() != null) {
                for (Object arg : fn.getParameters()) {
                    if (arg instanceof Expression child && expressionReferencesColumn(child, normalizedColName)) {
                        return true;
                    }
                }
            }
            return false;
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
                recordModifiedTable(insert.getTable());
            }
            Scope scope = new Scope(StatementKind.INSERT);
            scopes.push(scope);
            try {
                // DML target is always a base table, never a CTE.
                registerTableInScope(scope, insert.getTable(), true);
                inspectReturningClause(insert.getReturningClause());
                if (insert.getColumns() != null && !insert.getColumns().isEmpty()) {
                    scope.hasExplicitInsertColumns = true;
                    String tableName = insert.getTable() != null ? insert.getTable().getFullyQualifiedName() : null;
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
                    collectInsertNullColumns(insert.getValues(), orderedCols, scope);
                }
                return super.visit(insert, context);
            } finally {
                resolveAndPopScope();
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
                if (val instanceof Expression expr && isNullLiteral(expr)) {
                    scope.insertNullColumns.add(col);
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
                                    scope.rawColumns.add(new RawColumn(qualifier, col.getColumnName()));
                                    scope.rawUpdateTargetColumns.add(new RawColumn(targetInstanceKey, normCol));
                                    if (vals != null && i < vals.size()
                                            && expressionReferencesColumn(vals.get(i), normCol)) {
                                        scope.rawSelfReferencingUpdateColumns.add(
                                                new RawColumn(targetInstanceKey, normCol));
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
                }
                return super.visit(delete, context);
            } finally {
                resolveAndPopScope();
            }
        }

        @Override
        public <S> Void visit(Truncate truncate, S context) {
            recordModifiedTable(truncate.getTable());
            if (truncate.getTables() != null) {
                for (Table t : truncate.getTables()) {
                    recordModifiedTable(t);
                }
            }
            return super.visit(truncate, context);
        }

        @Override
        public <S> Void visit(Merge merge, S context) {
            recordModifiedTable(merge.getTable());
            return super.visit(merge, context);
        }

        @Override
        public <S> Void visit(Drop drop, S context) {
            recordModifiedTable(drop.getName());
            return super.visit(drop, context);
        }

        @Override
        public <S> Void visit(Alter alter, S context) {
            recordModifiedTable(alter.getTable());
            return super.visit(alter, context);
        }

        @Override
        public <S> Void visit(CreateTable createTable, S context) {
            recordModifiedTable(createTable.getTable());
            return super.visit(createTable, context);
        }

        private void recordModifiedTable(Table table) {
            if (table != null && table.getFullyQualifiedName() != null && !table.getFullyQualifiedName().isBlank()) {
                modifiedTables.add(table.getFullyQualifiedName());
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
                if (lhs instanceof Column col && isRegularColumn(col)) {
                    String qual = qualifierOf(col);
                    String normCol = normalize(col.getColumnName());
                    RawColumn raw = new RawColumn(qual, normCol);
                    scopes.peek().rawFilterColumns.add(raw);
                    Expression rhs = inExpr.getRightExpression();
                    if (rhs instanceof ExpressionList<?> list && !(rhs instanceof ParenthesedSelect)) {
                        if (topLevelConjunctive && !inExpr.isNot() && !list.isEmpty()) {
                            scopes.peek().rawConjunctiveFilterColumns.add(raw);
                            if (allBoundScalarValues(list)) {
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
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
                    }
                    recordColumnComparison(col, between.getBetweenExpressionStart(), false);
                    recordColumnComparison(col, between.getBetweenExpressionEnd(), false);
                } else {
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
                if (bin instanceof ComparisonOperator) {
                    boolean eq = topLevelConjunctive && (bin instanceof EqualsTo);
                    if (left instanceof Column leftCol && isRegularColumn(leftCol)
                            && right instanceof Column rightCol && isRegularColumn(rightCol)) {
                        // Column-to-column equality in WHERE only propagates an already-bound value,
                        // never originates a bound tenant constraint on its own.
                        if (eq && !isSameColumnSelfComparison(leftCol, rightCol)) {
                            scopes.peek().innerJoinEqualities.add(new RawJoinEquality(
                                    new RawColumn(qualifierOf(leftCol), normalize(leftCol.getColumnName())),
                                    new RawColumn(qualifierOf(rightCol), normalize(rightCol.getColumnName()))));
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
                                }
                            } else if (eq && isBoundAnyArrayValue(right)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                scopes.peek().rawMultiValueEqualityColumns.add(raw);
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
                                }
                            } else if (eq && isBoundAnyArrayValue(left)) {
                                scopes.peek().rawConjunctiveFilterColumns.add(raw);
                                scopes.peek().rawConjunctiveEqualityColumns.add(raw);
                                scopes.peek().rawMultiValueEqualityColumns.add(raw);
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
            if (expr instanceof Function fn && fn.getName() != null) {
                if (AGGREGATE_FUNCTIONS.contains(fn.getName().toLowerCase(Locale.ROOT))) {
                    return true;
                }
                if (fn.getParameters() != null) {
                    for (Object arg : fn.getParameters()) {
                        if (arg instanceof Expression child && containsAggregate(child)) {
                            return true;
                        }
                    }
                }
            } else if (expr instanceof net.sf.jsqlparser.expression.BinaryExpression bin) {
                return containsAggregate(bin.getLeftExpression()) || containsAggregate(bin.getRightExpression());
            } else if (expr instanceof ParenthesedExpressionList<?> pel) {
                for (Object item : pel) {
                    if (item instanceof Expression child && containsAggregate(child)) {
                        return true;
                    }
                }
            }
            return false;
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

        private void resolveAndPopScope() {
            Scope closed = scopes.pop();
            // Whole-row table alias reference (e.g., SELECT u FROM users u or SELECT row_to_json(u))
            for (String bare : closed.projectedBareNames) {
                if (closed.explicitAliases.contains(bare)) {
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
            if (closed.kind != null) {
                String singleInstanceKey = closed.tableInstances.size() == 1
                        ? closed.tableInstances.keySet().iterator().next()
                        : null;
                Set<ColumnRef> scopeEq = new HashSet<>();
                Set<ColumnRef> singleValEq = new HashSet<>();
                Set<ColumnRef> multiValSeeds = new HashSet<>();
                for (RawColumn raw : closed.rawConjunctiveEqualityColumns) {
                    ColumnRef ref = resolveLocalInstanceColumn(closed, raw, singleInstanceKey);
                    if (ref != null) {
                        scopeEq.add(ref);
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
                            List<ColumnRef> neighbors = adj.get(cur);
                            if (neighbors != null) {
                                for (ColumnRef next : neighbors) {
                                    if (scopeEq.add(next)) {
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
                        selfRefUpdates));
            }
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
                                rightInstanceKey, false));
                    } else if (isBoundAnyArrayValue(right)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, true));
                    }
                } else if (right instanceof Column col && isRegularColumn(col)) {
                    if (isBoundScalarValue(left)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, false));
                    } else if (isBoundAnyArrayValue(left)) {
                        scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                                new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                                rightInstanceKey, true));
                    }
                }
            } else if (expr instanceof InExpression inExpr && !inExpr.isNot()
                    && inExpr.getLeftExpression() instanceof Column col && isRegularColumn(col)
                    && inExpr.getRightExpression() instanceof ExpressionList<?> list
                    && !(inExpr.getRightExpression() instanceof ParenthesedSelect)
                    && !list.isEmpty() && allBoundScalarValues(list)) {
                scope.leftJoinBoundColumns.add(new RawLeftJoinBound(
                        new RawColumn(qualifierOf(col), normalize(col.getColumnName())),
                        rightInstanceKey, list.size() > 1));
            }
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
            if (expr instanceof LongValue lv) {
                long value = lv.getValue();
                if (maxOffset == null || value > maxOffset) {
                    maxOffset = value;
                }
            } else if (expr instanceof JdbcParameter jp && jp.getIndex() != null) {
                offsetParamIndexes.add(jp.getIndex());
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
         * Detects constant always-true WHERE predicates such as {@code 1 = 1}, {@code true},
         * {@code NOT false}, {@code 1 < 2}, {@code 1 IS NOT NULL}, {@code true::boolean},
         * {@code 1 <> 2}, or {@code cond OR 1 = 1}.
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
                Object left = literalValue(eq.getLeftExpression());
                Object right = literalValue(eq.getRightExpression());
                return left != null && Objects.equals(left, right);
            }
            if (expr instanceof NotEqualsTo neq) {
                Object left = literalValue(neq.getLeftExpression());
                Object right = literalValue(neq.getRightExpression());
                return left != null && right != null && !Objects.equals(left, right);
            }
            if (expr instanceof MinorThan lt) {
                return compareNumericLiterals(lt.getLeftExpression(), lt.getRightExpression(), -1, false);
            }
            if (expr instanceof MinorThanEquals lte) {
                return compareNumericLiterals(lte.getLeftExpression(), lte.getRightExpression(), -1, true);
            }
            if (expr instanceof GreaterThan gt) {
                return compareNumericLiterals(gt.getLeftExpression(), gt.getRightExpression(), 1, false);
            }
            if (expr instanceof GreaterThanEquals gte) {
                return compareNumericLiterals(gte.getLeftExpression(), gte.getRightExpression(), 1, true);
            }
            if (expr instanceof IsNullExpression isNull && isNull.isNot()) {
                return literalValue(isNull.getLeftExpression()) != null;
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
            if (expr instanceof EqualsTo eq) {
                Object left = literalValue(eq.getLeftExpression());
                Object right = literalValue(eq.getRightExpression());
                return left != null && right != null && !Objects.equals(left, right);
            }
            return false;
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
            if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
                return literalValue(pel.get(0));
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
            return null;
        }

        private Metrics toMetrics(Set<String> tables) {
            while (!scopes.isEmpty()) {
                resolveAndPopScope();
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
                    invokedFunctions);
            return new Metrics(
                    tables,
                    modifiedTables,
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
                    resolvedValueReturningColumns);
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
