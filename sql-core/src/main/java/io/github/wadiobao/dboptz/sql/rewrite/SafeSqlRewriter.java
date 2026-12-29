package io.github.wadiobao.dboptz.sql.rewrite;

import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import io.github.wadiobao.dboptz.sql.api.rewrite.SqlRewriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.AbstractJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.SelectItem;

/**
 * Provably-safe, fail-safe SQL rewriter supporting:
 * <ul>
 *   <li><b>{@value #REWRITE_SELECT_STAR}:</b> Expands {@code SELECT *} and {@code SELECT alias.*}
 *       into explicit column lists preserving PostgreSQL {@code attnum} column order when all
 *       referenced base tables are known in {@link SchemaMetadata} and no {@code NATURAL} or
 *       {@code USING} join alters column merging.</li>
 *   <li><b>{@value #REWRITE_NOT_IN_TO_NOT_EXISTS}:</b> Rewrites {@code lhs NOT IN (SELECT rhs FROM
 *       sub ...)} into {@code NOT EXISTS (SELECT 1 FROM sub WHERE ... AND sub.rhs = outer.lhs)}
 *       <em>only</em> when both {@code lhs} and {@code rhs} are proven {@code NOT NULL} in
 *       {@link SchemaMetadata}, preserving SQL three-valued {@code NULL} semantics.</li>
 *   <li><b>{@value #REWRITE_OR_CHAIN_TO_IN}:</b> Collapses {@code col = v1 OR col = v2 ...}
 *       chains on the exact same column against non-null constants or {@code ?} placeholders into
 *       {@code col IN (v1, v2, ...)} (100% three-valued {@code NULL} equivalent).</li>
 *   <li><b>{@value #REWRITE_REDUNDANT_SUBQUERY_ORDER_BY}:</b> Removes redundant {@code ORDER BY}
 *       clauses inside subqueries lacking {@code LIMIT}/{@code OFFSET}/{@code FETCH} and
 *       {@code DISTINCT}/{@code DISTINCT ON}, skipping {@code FROM}/{@code JOIN} subqueries when
 *       the outer query uses PostgreSQL order-sensitive aggregates ({@code string_agg},
 *       {@code array_agg}, {@code json_agg}, {@code jsonb_agg}, {@code xmlagg}).</li>
 * </ul>
 *
 * <p>Always parses a fresh AST copy and returns the original SQL verbatim whenever safety cannot
 * be proven.
 *
 * @since 0.1.0
 */
public final class SafeSqlRewriter implements SqlRewriter {

    public static final String REWRITE_SELECT_STAR = "SELECT_STAR_EXPANSION";
    public static final String REWRITE_NOT_IN_TO_NOT_EXISTS = "NOT_IN_TO_NOT_EXISTS";
    public static final String REWRITE_OR_CHAIN_TO_IN = "OR_CHAIN_TO_IN";
    public static final String REWRITE_REDUNDANT_SUBQUERY_ORDER_BY = "REDUNDANT_SUBQUERY_ORDER_BY";

    private static final int MAX_SQL_LENGTH = 100_000;
    private static final long PARSE_TIMEOUT_MS = 2_000L;

    private static final Set<String> RESERVED_KEYWORDS = Set.of(
            "select", "from", "where", "order", "group", "table", "user", "default",
            "limit", "offset", "join", "on", "as", "and", "or", "not", "in", "is", "null");

    private final SqlDialect dialect;

    /** Creates a rewriter using the default discovered {@link SqlDialect}. */
    public SafeSqlRewriter() {
        this(SqlDialectLoader.defaultDialect());
    }

    /** Creates a rewriter configured for a specific {@link SqlDialect}. */
    public SafeSqlRewriter(SqlDialect dialect) {
        this.dialect = dialect == null ? SqlDialectLoader.defaultDialect() : dialect;
    }

    private AbstractJSqlParser.Dialect resolveParserDialect() {
        String key = dialect.parserDialectKey();
        if (key == null) {
            return AbstractJSqlParser.Dialect.POSTGRESQL;
        }
        return switch (key.toLowerCase(Locale.ROOT)) {
            case "mysql", "mariadb" -> AbstractJSqlParser.Dialect.MYSQL;
            case "oracle" -> AbstractJSqlParser.Dialect.ORACLE;
            case "sqlserver", "mssql" -> AbstractJSqlParser.Dialect.SQLSERVER;
            default -> AbstractJSqlParser.Dialect.POSTGRESQL;
        };
    }

    @Override
    public RewriteResult rewrite(String originalSql, SchemaMetadata schema, RewriteOptions options) {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(options, "options");
        if (originalSql == null || originalSql.isBlank()) {
            return RewriteResult.unchanged(originalSql, "empty sql");
        }
        if (originalSql.length() > MAX_SQL_LENGTH) {
            return RewriteResult.unchanged(originalSql, "sql exceeds max rewrite length");
        }
        if (!options.expandSelectStar()
                && !options.rewriteNotInToNotExists()
                && !options.collapseOrToIn()
                && !options.stripRedundantSubqueryOrderBy()) {
            return RewriteResult.unchanged(originalSql, "no rewrites enabled");
        }

        Statement stmt;
        try {
            Statements parsed = CCJSqlParserUtil.parseStatements(originalSql, p -> p
                    .withDialect(resolveParserDialect())
                    .withBlankLinesAsSeparator(false)
                    .withTimeOut(PARSE_TIMEOUT_MS));
            if (parsed == null || parsed.size() != 1 || parsed.get(0) == null) {
                return RewriteResult.unchanged(originalSql, "only single parsed statements can be rewritten");
            }
            stmt = parsed.get(0);
        } catch (Exception | StackOverflowError e) {
            return RewriteResult.unchanged(originalSql, "statement could not be parsed");
        }

        if (!(stmt instanceof PlainSelect ps)) {
            return RewriteResult.unchanged(originalSql, "only plain SELECT statements are supported");
        }
        if (ps.getWithItemsList() != null && !ps.getWithItemsList().isEmpty()) {
            return RewriteResult.unchanged(originalSql, "CTEs are skipped for conservative safety");
        }
        if (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty()) {
            return RewriteResult.unchanged(originalSql, "SELECT INTO statements are not rewritten");
        }

        List<String> applied = new ArrayList<>();
        String lastSkipReason = null;

        boolean hasGroupByOrHaving = ps.getGroupBy() != null || ps.getHaving() != null;
        boolean needBindings = options.expandSelectStar() || options.rewriteNotInToNotExists();
        Map<String, TableBinding> bindings = (needBindings && !hasGroupByOrHaving)
                ? resolveBaseTables(ps, schema) : null;

        if (options.expandSelectStar()) {
            if (hasGroupByOrHaving) {
                lastSkipReason = "GROUP BY / HAVING statements are skipped for safety";
            } else if (bindings == null) {
                lastSkipReason = "could not unambiguously resolve all FROM/JOIN tables";
            } else {
                String starOutcome = tryExpandSelectStar(ps, bindings);
                if ("APPLIED".equals(starOutcome)) {
                    applied.add(REWRITE_SELECT_STAR);
                } else if (starOutcome != null) {
                    lastSkipReason = starOutcome;
                }
            }
        }

        if (options.rewriteNotInToNotExists() && ps.getWhere() != null) {
            if (hasGroupByOrHaving) {
                lastSkipReason = "GROUP BY / HAVING statements are skipped for safety";
            } else if (hasOuterJoin(ps)) {
                lastSkipReason = "OUTER JOIN can introduce NULLs on non-nullable columns; NOT IN rewrite skipped";
            } else if (bindings == null) {
                lastSkipReason = "could not unambiguously resolve all FROM/JOIN tables";
            } else {
                NotInOutcome notInOutcome = rewriteNotInExpression(ps.getWhere(), bindings, schema);
                if (notInOutcome.rewritten) {
                    ps.setWhere(notInOutcome.expression);
                    applied.add(REWRITE_NOT_IN_TO_NOT_EXISTS);
                } else if (notInOutcome.skipReason != null) {
                    lastSkipReason = notInOutcome.skipReason;
                }
            }
        }

        if (options.collapseOrToIn() && ps.getWhere() != null) {
            OrCollapseOutcome orOutcome = collapseOrChains(ps.getWhere());
            if (orOutcome.rewritten) {
                ps.setWhere(orOutcome.expression);
                applied.add(REWRITE_OR_CHAIN_TO_IN);
            }
        }

        if (options.stripRedundantSubqueryOrderBy()) {
            if (stripSubqueryOrderBy(ps, dialect.orderSensitiveAggregates())) {
                applied.add(REWRITE_REDUNDANT_SUBQUERY_ORDER_BY);
            }
        }

        if (applied.isEmpty()) {
            return RewriteResult.unchanged(originalSql, lastSkipReason != null ? lastSkipReason : "no applicable pattern");
        }
        return RewriteResult.applied(ps.toString(), applied);
    }

    private record OrCollapseOutcome(boolean rewritten, Expression expression) {
    }

    private static OrCollapseOutcome collapseOrChains(Expression expr) {
        if (expr instanceof AndExpression and) {
            OrCollapseOutcome left = collapseOrChains(and.getLeftExpression());
            OrCollapseOutcome right = collapseOrChains(and.getRightExpression());
            if (left.rewritten || right.rewritten) {
                and.setLeftExpression(left.expression);
                and.setRightExpression(right.expression);
                return new OrCollapseOutcome(true, and);
            }
            return new OrCollapseOutcome(false, expr);
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            Expression inner = pel.get(0);
            OrCollapseOutcome sub = collapseOrChains(inner);
            if (sub.rewritten) {
                return new OrCollapseOutcome(true, new ParenthesedExpressionList<>(sub.expression));
            }
            return new OrCollapseOutcome(false, expr);
        }
        if (expr instanceof OrExpression) {
            List<Expression> branches = new ArrayList<>();
            flattenOr(expr, branches);
            if (branches.size() >= 2) {
                InExpression collapsed = tryCollapseBranches(branches);
                if (collapsed != null) {
                    return new OrCollapseOutcome(true, collapsed);
                }
            }
        }
        return new OrCollapseOutcome(false, expr);
    }

    private static void flattenOr(Expression expr, List<Expression> out) {
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            flattenOr(pel.get(0), out);
            return;
        }
        if (expr instanceof OrExpression or) {
            flattenOr(or.getLeftExpression(), out);
            flattenOr(or.getRightExpression(), out);
            return;
        }
        out.add(expr);
    }

    private static InExpression tryCollapseBranches(List<Expression> branches) {
        Column targetCol = null;
        String targetKey = null;
        List<Expression> rhsValues = new ArrayList<>(branches.size());

        for (Expression branch : branches) {
            if (!(branch instanceof EqualsTo eq)) {
                return null;
            }
            Column col;
            Expression val;
            if (eq.getLeftExpression() instanceof Column c && isSafeConstantOrParam(eq.getRightExpression())) {
                col = c;
                val = eq.getRightExpression();
            } else if (eq.getRightExpression() instanceof Column c && isSafeConstantOrParam(eq.getLeftExpression())) {
                col = c;
                val = eq.getLeftExpression();
            } else {
                return null;
            }
            String key = canonicalColumnKey(col);
            if (key == null) {
                return null;
            }
            if (targetKey == null) {
                targetKey = key;
                targetCol = col;
            } else if (!targetKey.equals(key)) {
                return null;
            }
            rhsValues.add(val);
        }

        if (targetCol == null || rhsValues.size() < 2) {
            return null;
        }
        InExpression in = new InExpression();
        in.setLeftExpression(targetCol);
        in.setRightExpression(new ParenthesedExpressionList<>(rhsValues));
        return in;
    }

    private static boolean isSafeConstantOrParam(Expression expr) {
        if (expr == null) {
            return false;
        }
        return expr instanceof LongValue
                || expr instanceof DoubleValue
                || expr instanceof StringValue
                || expr instanceof DateValue
                || expr instanceof TimeValue
                || expr instanceof TimestampValue
                || expr instanceof JdbcParameter;
    }

    private static String canonicalColumnKey(Column col) {
        if (col == null || col.getColumnName() == null || col.getColumnName().isBlank()) {
            return null;
        }
        // Preserve exact case for double-quoted PostgreSQL identifiers ("Status" != status).
        String colPart = normalizePreservingQuotedCase(col.getColumnName());
        if (col.getTable() != null && col.getTable().getFullyQualifiedName() != null
                && !col.getTable().getFullyQualifiedName().isBlank()) {
            return normalizePreservingQuotedCase(col.getTable().getFullyQualifiedName()) + "." + colPart;
        }
        return colPart;
    }

    private static String normalizePreservingQuotedCase(String ident) {
        String s = ident.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return "Q:" + s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        return "U:" + s.toLowerCase(Locale.ROOT);
    }

    private static boolean hasOuterJoin(PlainSelect ps) {
        if (ps.getJoins() == null) {
            return false;
        }
        for (Join join : ps.getJoins()) {
            if (join.isLeft() || join.isRight() || join.isFull() || join.isOuter()) {
                return true;
            }
        }
        return false;
    }

    private static boolean stripSubqueryOrderBy(PlainSelect outer, Set<String> orderSensitiveAggregates) {
        boolean changed = false;
        boolean outerDependsOnFromOrder = outerDependsOnInputOrder(outer, orderSensitiveAggregates);

        if (!outerDependsOnFromOrder) {
            if (outer.getFromItem() instanceof ParenthesedSelect ps
                    && ps.getSelect() instanceof PlainSelect sub) {
                changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates);
            }
            if (outer.getJoins() != null) {
                for (Join join : outer.getJoins()) {
                    if (join.getFromItem() instanceof ParenthesedSelect ps
                            && ps.getSelect() instanceof PlainSelect sub) {
                        changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates);
                    }
                }
            }
        }
        if (outer.getWhere() != null) {
            changed |= stripOrderByInPredicateSubqueries(outer.getWhere(), orderSensitiveAggregates);
        }
        return changed;
    }

    private static boolean stripOrderByInPredicateSubqueries(Expression expr, Set<String> orderSensitiveAggregates) {
        if (expr == null) {
            return false;
        }
        boolean changed = false;
        if (expr instanceof AndExpression and) {
            changed |= stripOrderByInPredicateSubqueries(and.getLeftExpression(), orderSensitiveAggregates);
            changed |= stripOrderByInPredicateSubqueries(and.getRightExpression(), orderSensitiveAggregates);
        } else if (expr instanceof OrExpression or) {
            changed |= stripOrderByInPredicateSubqueries(or.getLeftExpression(), orderSensitiveAggregates);
            changed |= stripOrderByInPredicateSubqueries(or.getRightExpression(), orderSensitiveAggregates);
        } else if (expr instanceof ParenthesedExpressionList<?> pel) {
            for (Object item : pel) {
                if (item instanceof Expression child) {
                    changed |= stripOrderByInPredicateSubqueries(child, orderSensitiveAggregates);
                }
            }
        } else if (expr instanceof InExpression inExpr
                && inExpr.getRightExpression() instanceof ParenthesedSelect ps
                && ps.getSelect() instanceof PlainSelect sub) {
            changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates);
        } else if (expr instanceof ExistsExpression exists
                && exists.getRightExpression() instanceof ParenthesedSelect ps
                && ps.getSelect() instanceof PlainSelect sub) {
            changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates);
        }
        return changed;
    }

    private static boolean stripOrderByInSubselect(PlainSelect sub, Set<String> orderSensitiveAggregates) {
        boolean changed = false;
        if (sub.getOrderByElements() != null
                && !sub.getOrderByElements().isEmpty()
                && sub.getLimit() == null
                && sub.getOffset() == null
                && sub.getFetch() == null
                && sub.getDistinct() == null
                && sub.getForMode() == null
                && !orderByContainsParameter(sub.getOrderByElements())) {
            sub.setOrderByElements(null);
            changed = true;
        }
        changed |= stripSubqueryOrderBy(sub, orderSensitiveAggregates);
        return changed;
    }

    private static boolean orderByContainsParameter(List<OrderByElement> elements) {
        AtomicBoolean hasParam = new AtomicBoolean(false);
        ExpressionVisitorAdapter<Void> finder = new ExpressionVisitorAdapter<>() {
            @Override
            public <S> Void visit(JdbcParameter parameter, S context) {
                hasParam.set(true);
                return null;
            }
        };
        for (OrderByElement elem : elements) {
            if (elem != null && elem.getExpression() != null) {
                elem.getExpression().accept(finder, null);
                if (hasParam.get()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean outerDependsOnInputOrder(PlainSelect ps, Set<String> orderSensitiveAggregates) {
        if (ps.getDistinct() != null) {
            return true;
        }
        boolean outerHasNoOrderBy = ps.getOrderByElements() == null || ps.getOrderByElements().isEmpty();
        if (outerHasNoOrderBy && (ps.getLimit() != null || ps.getOffset() != null || ps.getFetch() != null)) {
            return true;
        }
        if (ps.getHaving() != null && containsOrderSensitiveExpr(ps.getHaving(), orderSensitiveAggregates)) {
            return true;
        }
        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item != null && containsOrderSensitiveExpr(item.getExpression(), orderSensitiveAggregates)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsOrderSensitiveExpr(Expression expr, Set<String> orderSensitiveAggregates) {
        if (expr == null) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean(false);
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function fn, S context) {
                if (fn.getName() != null
                        && orderSensitiveAggregates.contains(fn.getName().toLowerCase(Locale.ROOT))) {
                    found.set(true);
                    return null;
                }
                return super.visit(fn, context);
            }

            @Override
            public <S> Void visit(AnalyticExpression analytic, S context) {
                found.set(true);
                return null;
            }
        }, null);
        return found.get();
    }

    private record TableBinding(String qualifier, Table tableNode, TableMetadata metadata) {
    }

    /**
     * Resolves every FROM and JOIN item strictly to a concrete base {@link Table} present in
     * {@link SchemaMetadata}. Returns {@code null} if any item is a subquery/function, uses
     * {@code NATURAL} or {@code USING}, has missing metadata, or has colliding qualifiers.
     */
    private static Map<String, TableBinding> resolveBaseTables(PlainSelect ps, SchemaMetadata schema) {
        Map<String, TableBinding> bindings = new LinkedHashMap<>();
        FromItem from = ps.getFromItem();
        if (!(from instanceof Table fromTable) || !registerTable(fromTable, schema, bindings)) {
            return null;
        }
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                if (join.isNatural() || (join.getUsingColumns() != null && !join.getUsingColumns().isEmpty())) {
                    return null;
                }
                if (!(join.getFromItem() instanceof Table joinTable)
                        || !registerTable(joinTable, schema, bindings)) {
                    return null;
                }
            }
        }
        return bindings;
    }

    private static boolean registerTable(Table table, SchemaMetadata schema, Map<String, TableBinding> bindings) {
        String fullName = table.getFullyQualifiedName();
        if (fullName == null || fullName.isBlank()) {
            return false;
        }
        Optional<TableMetadata> metaOpt = schema.findTable(fullName);
        if (metaOpt.isEmpty() || metaOpt.get().columnOrder().isEmpty()) {
            return false;
        }
        String qualifier = (table.getAlias() != null && table.getAlias().getName() != null)
                ? stripQuotes(table.getAlias().getName())
                : stripQuotes(table.getName());
        String key = qualifier.toLowerCase(Locale.ROOT);
        if (bindings.containsKey(key)) {
            return false;
        }
        bindings.put(key, new TableBinding(qualifier, table, metaOpt.get()));
        return true;
    }

    /**
     * Returns {@code "APPLIED"} if expanded, {@code null} if no wildcard existed, or a skip reason.
     */
    private static String tryExpandSelectStar(PlainSelect ps, Map<String, TableBinding> bindings) {
        List<SelectItem<?>> items = ps.getSelectItems();
        if (items == null || items.isEmpty()) {
            return null;
        }
        boolean hasWildcard = false;
        for (SelectItem<?> item : items) {
            if (item != null && item.getExpression() instanceof AllColumns) {
                hasWildcard = true;
                break;
            }
        }
        if (!hasWildcard) {
            return null;
        }
        for (TableBinding binding : bindings.values()) {
            for (String colName : binding.metadata.columnOrder()) {
                if (!isSimpleIdentifier(colName)) {
                    return "column name requires quoting and is skipped for safety";
                }
            }
        }

        boolean qualify = bindings.size() > 1;
        List<SelectItem<?>> expanded = new ArrayList<>();
        for (SelectItem<?> item : items) {
            Expression expr = item.getExpression();
            if (expr instanceof AllTableColumns atc) {
                String refName = atc.getTable() != null ? stripQuotes(atc.getTable().getName()) : null;
                if (refName == null) {
                    return "unresolvable table.* qualifier";
                }
                TableBinding binding = bindings.get(refName.toLowerCase(Locale.ROOT));
                if (binding == null) {
                    return "table.* qualifier not found in FROM/JOIN";
                }
                appendColumns(expanded, binding, true);
            } else if (expr instanceof AllColumns) {
                for (TableBinding binding : bindings.values()) {
                    appendColumns(expanded, binding, qualify);
                }
            } else {
                expanded.add(item);
            }
        }
        ps.setSelectItems(expanded);
        return "APPLIED";
    }

    private static void appendColumns(List<SelectItem<?>> out, TableBinding binding, boolean qualify) {
        Table qualifierTable = qualify ? new Table(binding.qualifier) : null;
        for (String colName : binding.metadata.columnOrder()) {
            Column col = qualifierTable != null ? new Column(qualifierTable, colName) : new Column(colName);
            out.add(new SelectItem<>(col));
        }
    }

    private record NotInOutcome(boolean rewritten, Expression expression, String skipReason) {
    }

    private static NotInOutcome rewriteNotInExpression(
            Expression expr,
            Map<String, TableBinding> outerBindings,
            SchemaMetadata schema) {
        if (expr instanceof AndExpression and) {
            NotInOutcome left = rewriteNotInExpression(and.getLeftExpression(), outerBindings, schema);
            NotInOutcome right = rewriteNotInExpression(and.getRightExpression(), outerBindings, schema);
            if (left.rewritten || right.rewritten) {
                and.setLeftExpression(left.expression);
                and.setRightExpression(right.expression);
                return new NotInOutcome(true, and, null);
            }
            String reason = left.skipReason != null ? left.skipReason : right.skipReason;
            return new NotInOutcome(false, expr, reason);
        }
        if (expr instanceof InExpression inExpr && inExpr.isNot()) {
            return tryRewriteSingleNotIn(inExpr, outerBindings, schema);
        }
        return new NotInOutcome(false, expr, null);
    }

    private static NotInOutcome tryRewriteSingleNotIn(
            InExpression inExpr,
            Map<String, TableBinding> outerBindings,
            SchemaMetadata schema) {
        if (!(inExpr.getLeftExpression() instanceof Column lhsCol)) {
            return new NotInOutcome(false, inExpr, "NOT IN left-hand side is not a simple column");
        }
        if (!(inExpr.getRightExpression() instanceof ParenthesedSelect parenthesed)
                || !(parenthesed.getSelect() instanceof PlainSelect subSelect)) {
            return new NotInOutcome(false, inExpr, "NOT IN right-hand side is not a plain SELECT subquery");
        }
        if (subSelect.getGroupBy() != null
                || subSelect.getHaving() != null
                || subSelect.getLimit() != null
                || subSelect.getOffset() != null
                || subSelect.getFetch() != null
                || (subSelect.getJoins() != null && !subSelect.getJoins().isEmpty())
                || subSelect.getSelectItems() == null
                || subSelect.getSelectItems().size() != 1
                || !(subSelect.getSelectItems().get(0).getExpression() instanceof Column rhsCol)) {
            return new NotInOutcome(false, inExpr, "NOT IN subquery shape is not provably rewrite-safe");
        }
        if (!(subSelect.getFromItem() instanceof Table subTable)) {
            return new NotInOutcome(false, inExpr, "NOT IN subquery FROM is not a base table");
        }

        ColumnResolution lhs = resolveColumn(lhsCol, outerBindings);
        if (lhs == null) {
            return new NotInOutcome(false, inExpr, "NOT IN outer column metadata could not be resolved");
        }
        Map<String, TableBinding> subBindings = new LinkedHashMap<>();
        if (!registerTable(subTable, schema, subBindings)) {
            return new NotInOutcome(false, inExpr, "NOT IN subquery table metadata missing");
        }
        ColumnResolution rhs = resolveColumn(rhsCol, subBindings);
        if (rhs == null) {
            return new NotInOutcome(false, inExpr, "NOT IN subquery column metadata could not be resolved");
        }

        if (lhs.columnMetadata.nullable() || rhs.columnMetadata.nullable()) {
            return new NotInOutcome(false, inExpr, "NOT IN columns are nullable; rewrite would change NULL semantics");
        }

        if (lhs.binding.qualifier.equalsIgnoreCase(rhs.binding.qualifier)) {
            return new NotInOutcome(false, inExpr, "inner and outer table qualifiers collide");
        }
        if (!isSimpleIdentifier(lhs.binding.qualifier.toLowerCase(Locale.ROOT))
                || !isSimpleIdentifier(rhs.binding.qualifier.toLowerCase(Locale.ROOT))
                || !isSimpleIdentifier(lhs.columnMetadata.name())
                || !isSimpleIdentifier(rhs.columnMetadata.name())) {
            return new NotInOutcome(false, inExpr, "identifier requires quoting and is skipped for safety");
        }

        Column qualifiedRhs = new Column(new Table(rhs.binding.qualifier), rhs.columnMetadata.name());
        Column qualifiedLhs = new Column(new Table(lhs.binding.qualifier), lhs.columnMetadata.name());
        EqualsTo correlation = new EqualsTo(qualifiedRhs, qualifiedLhs);

        Expression newWhere;
        if (subSelect.getWhere() != null) {
            ParenthesedExpressionList<Expression> wrapped = new ParenthesedExpressionList<>(subSelect.getWhere());
            newWhere = new AndExpression(wrapped, correlation);
        } else {
            newWhere = correlation;
        }

        subSelect.setSelectItems(List.of(new SelectItem<>(new LongValue(1))));
        subSelect.setDistinct(null);
        subSelect.setWhere(newWhere);

        ExistsExpression exists = new ExistsExpression();
        exists.setRightExpression(parenthesed);
        exists.setNot(true);
        return new NotInOutcome(true, exists, null);
    }

    private record ColumnResolution(TableBinding binding, ColumnMetadata columnMetadata) {
    }

    private static ColumnResolution resolveColumn(Column col, Map<String, TableBinding> bindings) {
        if (col.getColumnName() == null || col.getColumnName().isBlank()) {
            return null;
        }
        String normCol = stripQuotes(col.getColumnName()).toLowerCase(Locale.ROOT);
        if (col.getTable() != null && col.getTable().getName() != null && !col.getTable().getName().isBlank()) {
            String qual = stripQuotes(col.getTable().getName()).toLowerCase(Locale.ROOT);
            TableBinding binding = bindings.get(qual);
            if (binding == null) {
                return null;
            }
            ColumnMetadata meta = binding.metadata.columns().get(normCol);
            return meta != null ? new ColumnResolution(binding, meta) : null;
        }
        if (bindings.size() == 1) {
            TableBinding single = bindings.values().iterator().next();
            ColumnMetadata meta = single.metadata.columns().get(normCol);
            return meta != null ? new ColumnResolution(single, meta) : null;
        }
        return null;
    }

    private static boolean isSimpleIdentifier(String name) {
        if (name == null || name.isEmpty() || RESERVED_KEYWORDS.contains(name)) {
            return false;
        }
        char first = name.charAt(0);
        if (!((first >= 'a' && first <= 'z') || first == '_')) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static String stripQuotes(String name) {
        String s = name.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        return s;
    }
}
