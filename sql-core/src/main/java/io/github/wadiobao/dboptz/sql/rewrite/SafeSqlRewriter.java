package io.github.wadiobao.dboptz.sql.rewrite;

import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import io.github.wadiobao.dboptz.sql.api.rewrite.SqlRewriter;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.AnyComparisonExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo;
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
import net.sf.jsqlparser.parser.AbstractJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperation;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.UnionOp;

/**
 * Provably-safe, fail-safe SQL rewriter preserving SQL three-valued {@code NULL} semantics, bag
 * cardinality, output ordering, output column labels, and JDBC {@code ?} parameter ordering across:
 * <ul>
 *   <li><b>{@value #REWRITE_SELECT_STAR}:</b> Expands {@code SELECT *} and {@code SELECT alias.*}
 *       in PostgreSQL {@code attnum} column order when all base tables are known and no
 *       {@code NATURAL}/{@code USING} join alters column merging.</li>
 *   <li><b>{@value #REWRITE_NOT_IN_TO_NOT_EXISTS}:</b> Rewrites {@code lhs NOT IN (SELECT rhs ...)}
 *       into {@code NOT EXISTS (SELECT 1 ...)} only when both columns are proven {@code NOT NULL}
 *       and no outer join can synthesize {@code NULL}.</li>
 *   <li><b>{@value #REWRITE_OR_CHAIN_TO_IN}:</b> Collapses {@code col = v1 OR col = v2 ...}
 *       chains on the exact same column into {@code col IN (v1, v2, ...)}.</li>
 *   <li><b>{@value #REWRITE_REDUNDANT_SUBQUERY_ORDER_BY}:</b> Removes redundant {@code ORDER BY}
 *       inside subqueries lacking {@code LIMIT}/{@code OFFSET}/{@code FETCH}/{@code DISTINCT}/
 *       {@code FOR UPDATE}/JDBC parameters when the outer query is order-insensitive.</li>
 *   <li><b>{@value #REWRITE_SCALAR_COUNT_TO_EXISTS}:</b> Rewrites scalar
 *       {@code (SELECT COUNT(*) FROM ...) > 0} / {@code = 0} (without {@code GROUP BY}/{@code HAVING})
 *       into {@code [NOT] EXISTS (SELECT 1 FROM ...)}.</li>
 *   <li><b>{@value #REWRITE_COALESCE_NOT_NULL_ELIMINATION}:</b> Simplifies
 *       {@code COALESCE(col, fallback...)} to {@code col} when {@code col} is proven {@code NOT NULL},
 *       not on the nullable side of an outer join, and fallbacks contain no JDBC {@code ?}
 *       parameters or type-widening expressions.</li>
 *   <li><b>{@value #REWRITE_SARGABLE_DATE_FUNC}:</b> Rewrites {@code EXTRACT(YEAR FROM d) = YYYY}
 *       and {@code DATE_TRUNC('day'|'month'|'year', d) = literal} into half-open range predicates
 *       strictly on {@code date} or {@code timestamp without time zone} (never {@code timestamptz}).</li>
 *   <li><b>{@value #REWRITE_REDUNDANT_DISTINCT}:</b> Removes {@code SELECT DISTINCT} when projected
 *       columns cover a guaranteed-unique {@code PRIMARY KEY} or non-null / {@code NULLS NOT DISTINCT}
 *       {@code UNIQUE} key across a single base table or 1:1/N:1 unique equi-join chain.</li>
 *   <li><b>{@value #REWRITE_UNION_TO_UNION_ALL_DISJOINT}:</b> Converts {@code UNION} to
 *       {@code UNION ALL} only when both intra-branch uniqueness and inter-branch disjointness are
 *       mathematically proven.</li>
 *   <li><b>{@value #REWRITE_HAVING_PUSHDOWN_TO_WHERE}:</b> Pushes literal-only non-aggregate
 *       {@code HAVING} conjuncts on plain {@code GROUP BY} columns into {@code WHERE} (skipping
 *       {@code GROUPING SETS}/{@code ROLLUP}/{@code CUBE} and any JDBC {@code ?} parameter).</li>
 *   <li><b>{@value #REWRITE_LEFT_JOIN_TO_INNER_JOIN}:</b> Converts {@code LEFT JOIN} to
 *       {@code INNER JOIN} when a top-level {@code AND} predicate in {@code WHERE} strictly rejects
 *       {@code NULL} on the right-hand table.</li>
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
    /** @since 0.6.0 */
    public static final String REWRITE_SCALAR_COUNT_TO_EXISTS = "SCALAR_COUNT_TO_EXISTS";
    /** @since 0.6.0 */
    public static final String REWRITE_COALESCE_NOT_NULL_ELIMINATION = "COALESCE_NOT_NULL_ELIMINATION";
    /** @since 0.6.0 */
    public static final String REWRITE_SARGABLE_DATE_FUNC = "SARGABLE_DATE_FUNC_REWRITE";
    /** @since 0.6.0 */
    public static final String REWRITE_REDUNDANT_DISTINCT = "REDUNDANT_DISTINCT_ELIMINATION";
    /** @since 0.6.0 */
    public static final String REWRITE_UNION_TO_UNION_ALL_DISJOINT = "UNION_TO_UNION_ALL_DISJOINT";
    /** @since 0.6.0 */
    public static final String REWRITE_HAVING_PUSHDOWN_TO_WHERE = "HAVING_PUSHDOWN_TO_WHERE";
    /** @since 0.6.0 */
    public static final String REWRITE_LEFT_JOIN_TO_INNER_JOIN = "LEFT_JOIN_TO_INNER_JOIN";

    private static final int MAX_SQL_LENGTH = 100_000;
    private static final long PARSE_TIMEOUT_MS = 2_000L;
    private static final int MAX_RECURSION_DEPTH = 64;

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})$");
    private static final Pattern ISO_MIDNIGHT_TS_PATTERN = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2})[ T]00:00:00(?:\\.0+)?$");

    private static final Set<String> RESERVED_KEYWORDS = Set.of(
            "select", "from", "where", "order", "group", "table", "user", "default",
            "limit", "offset", "join", "on", "as", "and", "or", "not", "in", "is", "null");

    private static final Set<String> SET_RETURNING_FUNCTIONS = Set.of(
            "unnest", "generate_series", "generate_subscripts",
            "json_array_elements", "json_array_elements_text", "json_each", "json_each_text", "json_object_keys",
            "jsonb_array_elements", "jsonb_array_elements_text", "jsonb_each", "jsonb_each_text", "jsonb_object_keys",
            "jsonb_path_query", "regexp_matches", "regexp_split_to_table", "string_to_table");

    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "count", "sum", "avg", "min", "max", "bool_and", "bool_or", "every",
            "string_agg", "array_agg", "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg",
            "xmlagg", "bit_and", "bit_or", "bit_xor", "stddev", "stddev_pop", "stddev_samp",
            "variance", "var_pop", "var_samp", "percentile_cont", "percentile_disc", "mode", "grouping");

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
        if (!options.anyEnabled()) {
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

        try {
            if (stmt instanceof SetOperationList sol) {
                return rewriteSetOperation(originalSql, sol, schema, options);
            }
            if (!(stmt instanceof PlainSelect ps)) {
                return RewriteResult.unchanged(originalSql, "only plain SELECT or UNION statements are supported");
            }
            return rewritePlainSelect(originalSql, ps, schema, options);
        } catch (StackOverflowError | RuntimeException e) {
            return RewriteResult.unchanged(originalSql, "rewrite aborted safely");
        }
    }

    private RewriteResult rewritePlainSelect(
            String originalSql,
            PlainSelect ps,
            SchemaMetadata schema,
            RewriteOptions options) {
        if (ps.getWithItemsList() != null && !ps.getWithItemsList().isEmpty()) {
            return RewriteResult.unchanged(originalSql, "CTEs are skipped for conservative safety");
        }
        if (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty()) {
            return RewriteResult.unchanged(originalSql, "SELECT INTO statements are not rewritten");
        }

        List<String> applied = new ArrayList<>();
        String lastSkipReason = null;

        // 1. LEFT JOIN -> INNER JOIN first so downstream nullability/NOT IN proofs see updated join kinds.
        if (options.rewriteLeftJoinToInnerJoin() && ps.getWhere() != null && ps.getJoins() != null) {
            if (tryRewriteLeftJoinToInnerJoin(ps)) {
                applied.add(REWRITE_LEFT_JOIN_TO_INNER_JOIN);
            }
        }

        // 2. HAVING pushdown to WHERE (literal-only on plain GROUP BY columns).
        if (options.pushdownHavingToWhere() && ps.getHaving() != null) {
            String havingOutcome = tryPushdownHavingToWhere(ps);
            if ("APPLIED".equals(havingOutcome)) {
                applied.add(REWRITE_HAVING_PUSHDOWN_TO_WHERE);
            } else if (havingOutcome != null) {
                lastSkipReason = havingOutcome;
            }
        }

        boolean hasGroupByOrHaving = ps.getGroupBy() != null || ps.getHaving() != null;
        boolean needBindings = options.expandSelectStar()
                || options.rewriteNotInToNotExists()
                || options.eliminateNotNullCoalesce()
                || options.rewriteSargableDateFunc()
                || options.eliminateRedundantDistinct();
        Map<String, TableBinding> bindings = needBindings ? resolveBaseTables(ps, schema) : null;

        // 3. SELECT * expansion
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

        // 4. NOT IN -> NOT EXISTS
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

        // 5. Scalar COUNT(*) > 0 / = 0 -> [NOT] EXISTS
        if (options.rewriteScalarCountToExists() && ps.getWhere() != null) {
            ExprRewriteOutcome countOutcome = rewriteScalarCountExpressions(ps.getWhere());
            if (countOutcome.rewritten) {
                ps.setWhere(countOutcome.expression);
                applied.add(REWRITE_SCALAR_COUNT_TO_EXISTS);
            } else if (countOutcome.skipReason != null) {
                lastSkipReason = countOutcome.skipReason;
            }
        }

        // 6. COALESCE(not_null_col, fallback) -> not_null_col
        if (options.eliminateNotNullCoalesce()) {
            if (hasGroupingSetsOrRollup(ps)) {
                lastSkipReason = "GROUPING SETS / ROLLUP / CUBE can synthesize NULLs; COALESCE rewrite skipped";
            } else if (bindings != null) {
                Set<String> nullableAliases = computeNullableAliases(ps);
                String coalesceOutcome = tryEliminateNotNullCoalesce(ps, bindings, nullableAliases);
                if ("APPLIED".equals(coalesceOutcome)) {
                    applied.add(REWRITE_COALESCE_NOT_NULL_ELIMINATION);
                } else if (coalesceOutcome != null) {
                    lastSkipReason = coalesceOutcome;
                }
            }
        }

        // 7. Sargable EXTRACT(YEAR FROM d) / DATE_TRUNC(...) -> half-open range (never timestamptz)
        if (options.rewriteSargableDateFunc() && ps.getWhere() != null) {
            if (bindings != null) {
                ExprRewriteOutcome dateOutcome = rewriteSargableDateExpressions(ps.getWhere(), bindings);
                if (dateOutcome.rewritten) {
                    ps.setWhere(dateOutcome.expression);
                    applied.add(REWRITE_SARGABLE_DATE_FUNC);
                } else if (dateOutcome.skipReason != null) {
                    lastSkipReason = dateOutcome.skipReason;
                }
            }
        }

        // 8. Redundant SELECT DISTINCT elimination
        if (options.eliminateRedundantDistinct() && ps.getDistinct() != null) {
            String distinctOutcome = tryEliminateRedundantDistinct(ps, bindings);
            if ("APPLIED".equals(distinctOutcome)) {
                applied.add(REWRITE_REDUNDANT_DISTINCT);
            } else if (distinctOutcome != null) {
                lastSkipReason = distinctOutcome;
            }
        }

        // 9. OR chain -> IN
        if (options.collapseOrToIn() && ps.getWhere() != null) {
            OrCollapseOutcome orOutcome = collapseOrChains(ps.getWhere());
            if (orOutcome.rewritten) {
                ps.setWhere(orOutcome.expression);
                applied.add(REWRITE_OR_CHAIN_TO_IN);
            }
        }

        // 10. Redundant subquery ORDER BY stripping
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

    // -------------------------------------------------------------------------
    // Rewrite 5 (Phase 3): UNION -> UNION ALL when intra-branch unique & disjoint
    // -------------------------------------------------------------------------

    private RewriteResult rewriteSetOperation(
            String originalSql,
            SetOperationList sol,
            SchemaMetadata schema,
            RewriteOptions options) {
        if (!options.rewriteDisjointUnionToUnionAll()) {
            return RewriteResult.unchanged(originalSql, "UNION rewrite is disabled");
        }
        if (sol.getWithItemsList() != null && !sol.getWithItemsList().isEmpty()) {
            return RewriteResult.unchanged(originalSql, "CTEs are skipped for conservative safety");
        }
        List<Select> selects = sol.getSelects();
        List<SetOperation> ops = sol.getOperations();
        if (selects == null || ops == null || selects.size() < 2 || ops.size() != selects.size() - 1) {
            return RewriteResult.unchanged(originalSql, "unsupported set operation shape");
        }

        boolean hasPlainUnion = false;
        for (SetOperation op : ops) {
            if (!(op instanceof UnionOp unionOp)) {
                return RewriteResult.unchanged(originalSql, "mixed set operations (INTERSECT/EXCEPT) are skipped");
            }
            if (!unionOp.isAll()) {
                hasPlainUnion = true;
            }
        }
        if (!hasPlainUnion) {
            return RewriteResult.unchanged(originalSql, "already UNION ALL");
        }

        List<PlainSelect> branches = new ArrayList<>(selects.size());
        List<Map<String, TableBinding>> branchBindings = new ArrayList<>(selects.size());
        int expectedCols = -1;
        for (Select s : selects) {
            PlainSelect branch = unwrapPlainSelect(s);
            if (branch == null
                    || (branch.getWithItemsList() != null && !branch.getWithItemsList().isEmpty())
                    || (branch.getIntoTables() != null && !branch.getIntoTables().isEmpty())) {
                return RewriteResult.unchanged(originalSql, "non-plain UNION branch skipped");
            }
            if (branch.getSelectItems() == null || branch.getSelectItems().isEmpty()) {
                return RewriteResult.unchanged(originalSql, "empty SELECT list in UNION branch");
            }
            for (SelectItem<?> item : branch.getSelectItems()) {
                if (item == null || item.getExpression() instanceof AllColumns) {
                    return RewriteResult.unchanged(originalSql, "wildcard projection in UNION branch skipped");
                }
            }
            if (expectedCols < 0) {
                expectedCols = branch.getSelectItems().size();
            } else if (branch.getSelectItems().size() != expectedCols) {
                return RewriteResult.unchanged(originalSql, "mismatched UNION branch column counts");
            }

            Map<String, TableBinding> bindings = resolveBaseTables(branch, schema);
            // Condition 1: Intra-branch uniqueness MUST hold for every branch.
            if (!isBranchProvablyUnique(branch, bindings)) {
                return RewriteResult.unchanged(originalSql,
                        "UNION branch is not provably duplicate-free; UNION ALL would change cardinality");
            }
            branches.add(branch);
            branchBindings.add(bindings);
        }

        // Condition 2: Inter-branch disjointness MUST hold across all branch pairs.
        StringDialectMode stringMode = resolveStringDialectMode();
        if (!areBranchesProvablyDisjoint(branches, branchBindings, expectedCols, stringMode)) {
            return RewriteResult.unchanged(originalSql,
                    "UNION branches are not provably mutually disjoint");
        }

        for (SetOperation op : ops) {
            UnionOp unionOp = (UnionOp) op;
            if (!unionOp.isAll()) {
                // JSqlParser 5.4 stores ALL/DISTINCT in a single modifier string;
                // setAll(true) sets modifier = "ALL" (calling setDistinct(false) would clear it).
                unionOp.setAll(true);
            }
        }
        return RewriteResult.applied(sol.toString(), List.of(REWRITE_UNION_TO_UNION_ALL_DISJOINT));
    }

    private static PlainSelect unwrapPlainSelect(Select s) {
        if (s instanceof PlainSelect ps) {
            return ps;
        }
        if (s instanceof ParenthesedSelect ps && ps.getSelect() instanceof PlainSelect inner) {
            return inner;
        }
        return null;
    }

    private static boolean isBranchProvablyUnique(PlainSelect branch, Map<String, TableBinding> bindings) {
        if (branch.getDistinct() != null
                && (branch.getDistinct().getOnSelectItems() == null
                        || branch.getDistinct().getOnSelectItems().isEmpty())) {
            return true;
        }
        return isProjectionGuaranteedUnique(branch, bindings);
    }

    private enum StringDialectMode {
        /** PostgreSQL / Oracle: binary/case-sensitive text equality (never pads varchar/text). */
        EXACT_CASE_SENSITIVE,
        /** Generic fallback dialect: requires string literals to differ even case-insensitively & trimmed. */
        CONSERVATIVE_CASE_INSENSITIVE,
        /** MySQL / MariaDB / SQL Server: default *_ci / trailing-space collations can equate distinct strings. */
        DISALLOW_STRINGS
    }

    private StringDialectMode resolveStringDialectMode() {
        String key = dialect.parserDialectKey();
        if (key == null || "postgresql".equalsIgnoreCase(key) || "postgres".equalsIgnoreCase(key)
                || "oracle".equalsIgnoreCase(key)) {
            return StringDialectMode.EXACT_CASE_SENSITIVE;
        }
        if ("mysql".equalsIgnoreCase(key) || "mariadb".equalsIgnoreCase(key)
                || "sqlserver".equalsIgnoreCase(key) || "mssql".equalsIgnoreCase(key)) {
            return StringDialectMode.DISALLOW_STRINGS;
        }
        return StringDialectMode.CONSERVATIVE_CASE_INSENSITIVE;
    }

    private static TypedLiteral canonicalKeyForDisjoint(TypedLiteral lit, StringDialectMode stringMode) {
        if (lit.kind == LiteralKind.STRING && stringMode == StringDialectMode.CONSERVATIVE_CASE_INSENSITIVE) {
            return new TypedLiteral(LiteralKind.STRING, lit.value.trim().toLowerCase(Locale.ROOT));
        }
        return lit;
    }

    private static boolean areBranchesProvablyDisjoint(
            List<PlainSelect> branches,
            List<Map<String, TableBinding>> branchBindings,
            int colCount,
            StringDialectMode stringMode) {
        // Method A: Constant discriminator literal at the same projection position across all branches.
        for (int pos = 0; pos < colCount; pos++) {
            if (hasMutuallyDistinctLiteralsAtPosition(branches, pos, stringMode)) {
                return true;
            }
        }

        // Collect top-level conjunctive column = literal constraints for every branch.
        List<Map<String, TypedLiteral>> branchEqConstraints = new ArrayList<>(branches.size());
        for (int i = 0; i < branches.size(); i++) {
            branchEqConstraints.add(extractTopLevelEqualityLiterals(branches.get(i), branchBindings.get(i)));
        }

        // Method B1: Projected column at position pos has mutually distinct top-level WHERE equality literals.
        for (int pos = 0; pos < colCount; pos++) {
            if (hasDisjointProjectedColumnConstraints(branches, branchBindings, branchEqConstraints, pos, stringMode)) {
                return true;
            }
        }

        // Method B2: All branches query the exact same single base table, project the EXACT SAME
        // guaranteed-unique key columns at the EXACT SAME 0-based SELECT positions (so distinct
        // source rows cannot collide via column swapping across branches), and constrain the same
        // strictly-typed column to mutually distinct literal values.
        TableMetadata commonTable = null;
        List<Map<String, Integer>> branchKeyPosMaps = new ArrayList<>(branches.size());
        for (int i = 0; i < branches.size(); i++) {
            Map<String, TableBinding> b = branchBindings.get(i);
            if (b == null || b.size() != 1 || !isProjectionGuaranteedUnique(branches.get(i), b)) {
                return false;
            }
            TableMetadata tm = b.values().iterator().next().metadata;
            if (commonTable == null) {
                commonTable = tm;
            } else if (!commonTable.schema().equalsIgnoreCase(tm.schema())
                    || !commonTable.tableName().equalsIgnoreCase(tm.tableName())) {
                return false;
            }
            branchKeyPosMaps.add(extractProjectedColumnPositions(branches.get(i), b));
        }
        if (commonTable == null || branchEqConstraints.isEmpty()
                || !hasPositionAlignedUniqueKey(commonTable, branchKeyPosMaps)) {
            return false;
        }
        for (String colKey : branchEqConstraints.get(0).keySet()) {
            ColumnMetadata cm = commonTable.columns().get(colKey);
            if (cm == null) {
                continue;
            }
            Set<TypedLiteral> seen = new HashSet<>();
            LiteralKind expectedKind = null;
            boolean allPresentAndDistinct = true;
            for (Map<String, TypedLiteral> map : branchEqConstraints) {
                TypedLiteral lit = map.get(colKey);
                if (lit == null || !isSafeExactDisjointType(cm.dataType(), lit.kind, stringMode)) {
                    allPresentAndDistinct = false;
                    break;
                }
                if (expectedKind == null) {
                    expectedKind = lit.kind;
                } else if (expectedKind != lit.kind) {
                    allPresentAndDistinct = false;
                    break;
                }
                if (!seen.add(canonicalKeyForDisjoint(lit, stringMode))) {
                    allPresentAndDistinct = false;
                    break;
                }
            }
            if (allPresentAndDistinct && seen.size() == branches.size()) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Integer> extractProjectedColumnPositions(
            PlainSelect branch, Map<String, TableBinding> bindings) {
        Map<String, Integer> colToPos = new HashMap<>();
        List<SelectItem<?>> items = branch.getSelectItems();
        if (items == null) {
            return colToPos;
        }
        for (int pos = 0; pos < items.size(); pos++) {
            Expression expr = unwrapParens(items.get(pos).getExpression());
            if (expr instanceof Column col) {
                ColumnResolution res = resolveColumn(col, bindings);
                if (res != null) {
                    colToPos.putIfAbsent(res.columnMetadata.name(), pos);
                }
            }
        }
        return colToPos;
    }

    private static boolean hasPositionAlignedUniqueKey(
            TableMetadata table, List<Map<String, Integer>> branchKeyPosMaps) {
        if (branchKeyPosMaps.isEmpty()) {
            return false;
        }
        for (IndexMetadata idx : table.indexes()) {
            if (!(idx.primaryKey() || idx.unique())
                    || idx.partial()
                    || !idx.expressions().isEmpty()
                    || idx.columns().isEmpty()) {
                continue;
            }
            if (!idx.primaryKey() && !idx.nullsNotDistinct()) {
                boolean allNotNull = true;
                for (String colName : idx.columns()) {
                    ColumnMetadata cm = table.columns().get(colName);
                    if (cm == null || cm.nullable()) {
                        allNotNull = false;
                        break;
                    }
                }
                if (!allNotNull) {
                    continue;
                }
            }
            boolean alignedAcrossAllBranches = true;
            for (String keyCol : idx.columns()) {
                Integer expectedPos = branchKeyPosMaps.get(0).get(keyCol);
                if (expectedPos == null) {
                    alignedAcrossAllBranches = false;
                    break;
                }
                for (int i = 1; i < branchKeyPosMaps.size(); i++) {
                    if (!expectedPos.equals(branchKeyPosMaps.get(i).get(keyCol))) {
                        alignedAcrossAllBranches = false;
                        break;
                    }
                }
                if (!alignedAcrossAllBranches) {
                    break;
                }
            }
            if (alignedAcrossAllBranches) {
                return true;
            }
        }
        return false;
    }

    private enum LiteralKind {
        STRING,
        LONG
    }

    private record TypedLiteral(LiteralKind kind, String value) {
    }

    private static TypedLiteral extractSimpleLiteral(Expression expr) {
        Expression e = unwrapParens(expr);
        if (e instanceof StringValue sv) {
            return new TypedLiteral(LiteralKind.STRING, sv.getValue());
        }
        if (e instanceof LongValue lv) {
            return new TypedLiteral(LiteralKind.LONG, Long.toString(lv.getValue()));
        }
        if (e instanceof SignedExpression se && se.getExpression() instanceof LongValue lv) {
            long val = se.getSign() == '-' ? -lv.getValue() : lv.getValue();
            return new TypedLiteral(LiteralKind.LONG, Long.toString(val));
        }
        return null;
    }

    private static boolean hasMutuallyDistinctLiteralsAtPosition(
            List<PlainSelect> branches, int pos, StringDialectMode stringMode) {
        Set<TypedLiteral> seen = new HashSet<>();
        LiteralKind kind = null;
        for (PlainSelect branch : branches) {
            TypedLiteral lit = extractSimpleLiteral(branch.getSelectItems().get(pos).getExpression());
            if (lit == null) {
                return false;
            }
            if (lit.kind == LiteralKind.STRING && stringMode == StringDialectMode.DISALLOW_STRINGS) {
                return false;
            }
            if (kind == null) {
                kind = lit.kind;
            } else if (kind != lit.kind) {
                return false;
            }
            if (!seen.add(canonicalKeyForDisjoint(lit, stringMode))) {
                return false;
            }
        }
        return seen.size() == branches.size();
    }

    private static boolean hasDisjointProjectedColumnConstraints(
            List<PlainSelect> branches,
            List<Map<String, TableBinding>> branchBindings,
            List<Map<String, TypedLiteral>> branchEqConstraints,
            int pos,
            StringDialectMode stringMode) {
        Set<TypedLiteral> seen = new HashSet<>();
        LiteralKind kind = null;
        for (int i = 0; i < branches.size(); i++) {
            Expression expr = unwrapParens(branches.get(i).getSelectItems().get(pos).getExpression());
            if (!(expr instanceof Column col)) {
                return false;
            }
            Map<String, TableBinding> bindings = branchBindings.get(i);
            if (bindings == null) {
                return false;
            }
            ColumnResolution res = resolveColumn(col, bindings);
            if (res == null) {
                return false;
            }
            String key = bindings.size() == 1
                    ? res.columnMetadata.name()
                    : res.binding.qualifier.toLowerCase(Locale.ROOT) + "." + res.columnMetadata.name();
            TypedLiteral lit = branchEqConstraints.get(i).get(key);
            if (lit == null || !isSafeExactDisjointType(res.columnMetadata.dataType(), lit.kind, stringMode)) {
                return false;
            }
            if (kind == null) {
                kind = lit.kind;
            } else if (kind != lit.kind) {
                return false;
            }
            if (!seen.add(canonicalKeyForDisjoint(lit, stringMode))) {
                return false;
            }
        }
        return seen.size() == branches.size();
    }

    /**
     * Strict allowlist for provably-disjoint equality literal comparisons: refuses string coercion
     * into non-text types (e.g. {@code uuid}, {@code numeric}, {@code boolean}, {@code timestamp},
     * {@code inet}, {@code jsonb}) where syntactically distinct string literals can parse to the
     * exact same PostgreSQL value, as well as padded {@code char}/{@code bpchar}, {@code citext},
     * and non-PostgreSQL case-insensitive collations.
     */
    private static boolean isSafeExactDisjointType(
            String dataType, LiteralKind kind, StringDialectMode stringMode) {
        if (dataType == null || kind == null) {
            return false;
        }
        String t = dataType.toLowerCase(Locale.ROOT).trim();
        if (kind == LiteralKind.STRING) {
            if (stringMode == StringDialectMode.DISALLOW_STRINGS) {
                return false;
            }
            return t.equals("text")
                    || t.equals("varchar")
                    || t.equals("character varying")
                    || t.startsWith("varchar(")
                    || t.startsWith("character varying(");
        }
        return t.equals("smallint") || t.equals("int2")
                || t.equals("integer") || t.equals("int4") || t.equals("int")
                || t.equals("bigint") || t.equals("int8");
    }

    private static Map<String, TypedLiteral> extractTopLevelEqualityLiterals(
            PlainSelect ps, Map<String, TableBinding> bindings) {
        if (ps.getWhere() == null || bindings == null) {
            return Map.of();
        }
        List<Expression> conjuncts = new ArrayList<>();
        flattenAnd(ps.getWhere(), conjuncts);
        Map<String, TypedLiteral> out = new HashMap<>();
        for (Expression conj : conjuncts) {
            Expression e = unwrapParens(conj);
            if (!(e instanceof EqualsTo eq)) {
                continue;
            }
            Column col = null;
            TypedLiteral lit = null;
            if (unwrapParens(eq.getLeftExpression()) instanceof Column c) {
                lit = extractSimpleLiteral(eq.getRightExpression());
                col = c;
            } else if (unwrapParens(eq.getRightExpression()) instanceof Column c) {
                lit = extractSimpleLiteral(eq.getLeftExpression());
                col = c;
            }
            if (col == null || lit == null) {
                continue;
            }
            ColumnResolution res = resolveColumn(col, bindings);
            if (res == null) {
                continue;
            }
            String key = bindings.size() == 1
                    ? res.columnMetadata.name()
                    : res.binding.qualifier.toLowerCase(Locale.ROOT) + "." + res.columnMetadata.name();
            out.putIfAbsent(key, lit);
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Rewrite 1 (Phase 3): SCALAR_COUNT_TO_EXISTS
    // -------------------------------------------------------------------------

    private record ExprRewriteOutcome(boolean rewritten, Expression expression, String skipReason) {
    }

    private static ExprRewriteOutcome rewriteScalarCountExpressions(Expression expr) {
        return rewriteScalarCountExpressions(expr, 0);
    }

    private static ExprRewriteOutcome rewriteScalarCountExpressions(Expression expr, int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return new ExprRewriteOutcome(false, expr, null);
        }
        if (expr instanceof AndExpression and) {
            ExprRewriteOutcome left = rewriteScalarCountExpressions(and.getLeftExpression(), depth + 1);
            ExprRewriteOutcome right = rewriteScalarCountExpressions(and.getRightExpression(), depth + 1);
            if (left.rewritten || right.rewritten) {
                and.setLeftExpression(left.expression);
                and.setRightExpression(right.expression);
                return new ExprRewriteOutcome(true, and, null);
            }
            return new ExprRewriteOutcome(false, expr, left.skipReason != null ? left.skipReason : right.skipReason);
        }
        if (expr instanceof OrExpression or) {
            ExprRewriteOutcome left = rewriteScalarCountExpressions(or.getLeftExpression(), depth + 1);
            ExprRewriteOutcome right = rewriteScalarCountExpressions(or.getRightExpression(), depth + 1);
            if (left.rewritten || right.rewritten) {
                or.setLeftExpression(left.expression);
                or.setRightExpression(right.expression);
                return new ExprRewriteOutcome(true, or, null);
            }
            return new ExprRewriteOutcome(false, expr, left.skipReason != null ? left.skipReason : right.skipReason);
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            ExprRewriteOutcome sub = rewriteScalarCountExpressions(pel.get(0), depth + 1);
            if (sub.rewritten) {
                return new ExprRewriteOutcome(true, new ParenthesedExpressionList<>(sub.expression), null);
            }
            return new ExprRewriteOutcome(false, expr, sub.skipReason);
        }
        if (expr instanceof ComparisonOperator cmp) {
            return tryRewriteScalarCountComparison(cmp);
        }
        return new ExprRewriteOutcome(false, expr, null);
    }

    private static ExprRewriteOutcome tryRewriteScalarCountComparison(ComparisonOperator cmp) {
        Expression lhs = cmp.getLeftExpression();
        Expression rhs = cmp.getRightExpression();

        ParenthesedSelect subWrapper;
        Long literalVal;
        boolean subOnLeft;

        if (lhs instanceof ParenthesedSelect ps && extractLongLiteral(rhs) != null) {
            subWrapper = ps;
            literalVal = extractLongLiteral(rhs);
            subOnLeft = true;
        } else if (rhs instanceof ParenthesedSelect ps && extractLongLiteral(lhs) != null) {
            subWrapper = ps;
            literalVal = extractLongLiteral(lhs);
            subOnLeft = false;
        } else {
            return new ExprRewriteOutcome(false, cmp, null);
        }

        if (!(subWrapper.getSelect() instanceof PlainSelect sub)) {
            return new ExprRewriteOutcome(false, cmp, null);
        }
        if (!isUnfilteredCountStarOrOne(sub)) {
            return new ExprRewriteOutcome(false, cmp, null);
        }
        if (sub.getGroupBy() != null || sub.getHaving() != null) {
            return new ExprRewriteOutcome(false, cmp,
                    "scalar COUNT subquery has GROUP BY / HAVING; EXISTS rewrite skipped");
        }
        if (sub.getFromItem() == null
                || sub.getLimit() != null
                || sub.getOffset() != null
                || sub.getFetch() != null
                || sub.getForMode() != null
                || (sub.getWithItemsList() != null && !sub.getWithItemsList().isEmpty())) {
            return new ExprRewriteOutcome(false, cmp,
                    "scalar COUNT subquery shape is not provably rewrite-safe");
        }
        if (sub.getOrderByElements() != null && orderByContainsParameter(sub.getOrderByElements())) {
            return new ExprRewriteOutcome(false, cmp,
                    "scalar COUNT subquery ORDER BY contains JDBC parameter");
        }

        // Determine whether the comparison means EXISTS (count >= 1) or NOT EXISTS (count == 0).
        // Because COUNT(*) is always a non-negative integer >= 0:
        //   count > 0, count >= 1, count != 0  <=>  EXISTS
        //   count = 0, count <= 0, count < 1   <=>  NOT EXISTS
        Boolean isExists = classifyCountComparison(cmp, literalVal, subOnLeft);
        if (isExists == null) {
            return new ExprRewriteOutcome(false, cmp, null);
        }

        sub.setSelectItems(List.of(new SelectItem<>(new LongValue(1))));
        sub.setDistinct(null);
        sub.setOrderByElements(null);

        ExistsExpression exists = new ExistsExpression();
        exists.setRightExpression(subWrapper);
        exists.setNot(!isExists);
        return new ExprRewriteOutcome(true, exists, null);
    }

    private static Boolean classifyCountComparison(ComparisonOperator cmp, long lit, boolean subOnLeft) {
        if (cmp instanceof EqualsTo) {
            return lit == 0L ? Boolean.FALSE : null;
        }
        if (cmp instanceof NotEqualsTo) {
            return lit == 0L ? Boolean.TRUE : null;
        }
        if (cmp instanceof GreaterThan) {
            if (subOnLeft) {
                return lit == 0L ? Boolean.TRUE : null; // count > 0
            }
            return lit == 1L ? Boolean.FALSE : null; // 1 > count <=> count < 1
        }
        if (cmp instanceof GreaterThanEquals) {
            if (subOnLeft) {
                return lit == 1L ? Boolean.TRUE : null; // count >= 1
            }
            return lit == 0L ? Boolean.FALSE : null; // 0 >= count <=> count <= 0
        }
        if (cmp instanceof MinorThan) {
            if (subOnLeft) {
                return lit == 1L ? Boolean.FALSE : null; // count < 1
            }
            return lit == 0L ? Boolean.TRUE : null; // 0 < count <=> count > 0
        }
        if (cmp instanceof MinorThanEquals) {
            if (subOnLeft) {
                return lit == 0L ? Boolean.FALSE : null; // count <= 0
            }
            return lit == 1L ? Boolean.TRUE : null; // 1 <= count <=> count >= 1
        }
        return null;
    }

    private static boolean isUnfilteredCountStarOrOne(PlainSelect sub) {
        if (sub.getSelectItems() == null || sub.getSelectItems().size() != 1) {
            return false;
        }
        Expression expr = unwrapParens(sub.getSelectItems().get(0).getExpression());
        if (!(expr instanceof Function fn)) {
            return false;
        }
        if (fn.getName() == null || !"count".equalsIgnoreCase(fn.getName())) {
            return false;
        }
        if (fn.isDistinct() || fn.isUnique() || fn.getKeep() != null) {
            return false;
        }
        ExpressionList<?> params = fn.getParameters();
        if (params == null || params.isEmpty()) {
            return fn.isAllColumns();
        }
        if (params.size() != 1) {
            return false;
        }
        Expression arg = unwrapParens(params.get(0));
        return arg instanceof AllColumns || arg instanceof LongValue || arg instanceof StringValue;
    }

    private static Long extractLongLiteral(Expression expr) {
        Expression e = unwrapParens(expr);
        if (e instanceof LongValue lv) {
            return lv.getValue();
        }
        if (e instanceof SignedExpression se && se.getExpression() instanceof LongValue lv) {
            return se.getSign() == '-' ? -lv.getValue() : lv.getValue();
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Rewrite 2 (Phase 3): COALESCE_NOT_NULL_ELIMINATION
    // -------------------------------------------------------------------------

    private static Set<String> computeNullableAliases(PlainSelect ps) {
        Set<String> nullable = new HashSet<>();
        List<String> seen = new ArrayList<>();
        if (ps.getFromItem() instanceof Table fromTable) {
            seen.add(tableQualifier(fromTable).toLowerCase(Locale.ROOT));
        }
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                String rightQual = join.getFromItem() instanceof Table t
                        ? tableQualifier(t).toLowerCase(Locale.ROOT) : null;
                if (join.isFull()) {
                    nullable.addAll(seen);
                    if (rightQual != null) {
                        nullable.add(rightQual);
                    }
                } else if (join.isRight()) {
                    nullable.addAll(seen);
                } else if (join.isLeft()) {
                    if (rightQual != null) {
                        nullable.add(rightQual);
                    }
                }
                if (rightQual != null) {
                    seen.add(rightQual);
                }
            }
        }
        return nullable;
    }

    private static String tryEliminateNotNullCoalesce(
            PlainSelect ps,
            Map<String, TableBinding> bindings,
            Set<String> nullableAliases) {
        boolean changed = false;
        String skipReason = null;

        if (ps.getWhere() != null) {
            ExprRewriteOutcome whereOut = rewriteCoalesceInExpr(ps.getWhere(), bindings, nullableAliases);
            if (whereOut.rewritten) {
                ps.setWhere(whereOut.expression);
                changed = true;
            } else if (whereOut.skipReason != null) {
                skipReason = whereOut.skipReason;
            }
        }

        // When GROUP BY is present, rewriting SELECT or ORDER BY without matching GROUP BY
        // expressions produces invalid SQL (column must appear in GROUP BY clause).
        boolean hasGroupBy = ps.getGroupBy() != null;
        if (!hasGroupBy && ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item == null || item.getExpression() == null) {
                    continue;
                }
                Expression expr = item.getExpression();
                Expression unwrapped = unwrapParens(expr);
                // Preserve exact output column label: bare or parenthesized unaliased
                // `SELECT (COALESCE(col, ...))` has PostgreSQL label `coalesce`, whereas `col` changes it.
                if (unwrapped instanceof Function fn
                        && fn.getName() != null
                        && "coalesce".equalsIgnoreCase(fn.getName())
                        && item.getAlias() == null) {
                    skipReason = "unaliased top-level SELECT COALESCE skipped to preserve column label";
                    continue;
                }
                ExprRewriteOutcome out = rewriteCoalesceInExpr(expr, bindings, nullableAliases);
                if (out.rewritten) {
                    @SuppressWarnings("unchecked")
                    SelectItem<Expression> typedItem = (SelectItem<Expression>) item;
                    typedItem.setExpression(out.expression);
                    changed = true;
                } else if (out.skipReason != null && skipReason == null) {
                    skipReason = out.skipReason;
                }
            }
        }

        // With SELECT DISTINCT, ORDER BY expressions must match the SELECT list verbatim;
        // skipping ORDER BY avoids breaking DISTINCT when an unaliased SELECT COALESCE was kept.
        if (!hasGroupBy && ps.getDistinct() == null && ps.getOrderByElements() != null) {
            for (OrderByElement elem : ps.getOrderByElements()) {
                if (elem != null && elem.getExpression() != null) {
                    ExprRewriteOutcome out = rewriteCoalesceInExpr(elem.getExpression(), bindings, nullableAliases);
                    if (out.rewritten) {
                        elem.setExpression(out.expression);
                        changed = true;
                    } else if (out.skipReason != null && skipReason == null) {
                        skipReason = out.skipReason;
                    }
                }
            }
        }

        return changed ? "APPLIED" : skipReason;
    }

    private static ExprRewriteOutcome rewriteCoalesceInExpr(
            Expression expr,
            Map<String, TableBinding> bindings,
            Set<String> nullableAliases) {
        return rewriteCoalesceInExpr(expr, bindings, nullableAliases, 0);
    }

    private static ExprRewriteOutcome rewriteCoalesceInExpr(
            Expression expr,
            Map<String, TableBinding> bindings,
            Set<String> nullableAliases,
            int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return new ExprRewriteOutcome(false, expr, null);
        }
        if (expr instanceof Function fn && fn.getName() != null && "coalesce".equalsIgnoreCase(fn.getName())) {
            return trySimplifyCoalesce(fn, bindings, nullableAliases);
        }
        if (expr instanceof BinaryExpression bin) {
            ExprRewriteOutcome left = rewriteCoalesceInExpr(bin.getLeftExpression(), bindings, nullableAliases, depth + 1);
            ExprRewriteOutcome right = rewriteCoalesceInExpr(bin.getRightExpression(), bindings, nullableAliases, depth + 1);
            if (left.rewritten || right.rewritten) {
                bin.setLeftExpression(left.expression);
                bin.setRightExpression(right.expression);
                return new ExprRewriteOutcome(true, bin, null);
            }
            return new ExprRewriteOutcome(false, expr, left.skipReason != null ? left.skipReason : right.skipReason);
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            ExprRewriteOutcome sub = rewriteCoalesceInExpr(pel.get(0), bindings, nullableAliases, depth + 1);
            if (sub.rewritten) {
                return new ExprRewriteOutcome(true, new ParenthesedExpressionList<>(sub.expression), null);
            }
            return new ExprRewriteOutcome(false, expr, sub.skipReason);
        }
        if (expr instanceof Function fn && fn.getParameters() != null && !fn.getParameters().isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Expression> params = (List<Expression>) fn.getParameters();
            boolean anyChanged = false;
            String skip = null;
            List<Expression> updated = new ArrayList<>(params.size());
            for (Expression arg : params) {
                ExprRewriteOutcome sub = rewriteCoalesceInExpr(arg, bindings, nullableAliases, depth + 1);
                if (sub.rewritten) {
                    anyChanged = true;
                    updated.add(sub.expression);
                } else {
                    if (sub.skipReason != null && skip == null) {
                        skip = sub.skipReason;
                    }
                    updated.add(arg);
                }
            }
            if (anyChanged) {
                fn.setParameters(new ExpressionList<>(updated));
                return new ExprRewriteOutcome(true, fn, null);
            }
            return new ExprRewriteOutcome(false, expr, skip);
        }
        return new ExprRewriteOutcome(false, expr, null);
    }

    private static ExprRewriteOutcome trySimplifyCoalesce(
            Function fn,
            Map<String, TableBinding> bindings,
            Set<String> nullableAliases) {
        ExpressionList<?> params = fn.getParameters();
        if (params == null || params.size() < 2) {
            return new ExprRewriteOutcome(false, fn, null);
        }
        Expression first = unwrapParens(params.get(0));
        if (!(first instanceof Column col)) {
            return new ExprRewriteOutcome(false, fn, null);
        }
        ColumnResolution res = resolveColumn(col, bindings);
        if (res == null) {
            return new ExprRewriteOutcome(false, fn, "COALESCE column metadata could not be resolved");
        }
        if (res.columnMetadata.nullable()) {
            return new ExprRewriteOutcome(false, fn, "COALESCE column is nullable; rewrite skipped");
        }
        if (nullableAliases.contains(res.binding.qualifier.toLowerCase(Locale.ROOT))) {
            return new ExprRewriteOutcome(false, fn,
                    "COALESCE column is on the nullable side of an OUTER JOIN; rewrite skipped");
        }

        // Every fallback argument MUST be side-effect-free, contain NO JDBC parameter (?),
        // and MUST NOT widen or alter PostgreSQL's COALESCE result type (e.g. COALESCE(bigint, 0.5) -> numeric).
        for (int i = 1; i < params.size(); i++) {
            Expression fallback = params.get(i);
            if (containsParameterOrSubqueryOrFunction(fallback)) {
                return new ExprRewriteOutcome(false, fn,
                        "COALESCE fallback contains parameter, function, or subquery; rewrite skipped");
            }
            if (!isTypeCompatibleFallback(res.columnMetadata.dataType(), fallback, bindings)) {
                return new ExprRewriteOutcome(false, fn,
                        "COALESCE fallback may alter expression data type; rewrite skipped");
            }
        }
        return new ExprRewriteOutcome(true, col, null);
    }

    private static boolean containsParameterOrSubqueryOrFunction(Expression expr) {
        if (expr == null) {
            return true;
        }
        AtomicBoolean unsafe = new AtomicBoolean(false);
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(JdbcParameter parameter, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(JdbcNamedParameter parameter, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Function function, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(ParenthesedSelect select, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Select select, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(CastExpression cast, S context) {
                // Pushing a cast ahead of existing WHERE filters can raise invalid-input-syntax errors.
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Division division, S context) {
                // Pushing division ahead of WHERE filters can raise division-by-zero errors.
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Modulo modulo, S context) {
                // Pushing modulo ahead of WHERE filters can raise division-by-zero errors.
                unsafe.set(true);
                return null;
            }
        }, null);
        return unsafe.get();
    }

    private static boolean isTypeCompatibleFallback(
            String colType, Expression fallback, Map<String, TableBinding> bindings) {
        Expression e = unwrapParens(fallback);
        if (e instanceof NullValue) {
            return true;
        }
        if (colType == null) {
            return false;
        }
        String t = colType.toLowerCase(Locale.ROOT).trim();
        if (t.equals("text") || t.startsWith("character") || t.startsWith("varchar") || t.startsWith("char")) {
            if (e instanceof StringValue) {
                return true;
            }
        } else if (t.equals("smallint") || t.equals("int2")) {
            Long val = extractLongLiteral(e);
            if (val != null && val >= Short.MIN_VALUE && val <= Short.MAX_VALUE) {
                return true;
            }
        } else if (t.equals("integer") || t.equals("int4") || t.equals("int")) {
            Long val = extractLongLiteral(e);
            if (val != null && val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) {
                return true;
            }
        } else if (t.equals("bigint") || t.equals("int8")) {
            if (extractLongLiteral(e) != null) {
                return true;
            }
        } else if (t.equals("real") || t.equals("float4")) {
            // PostgreSQL widens COALESCE(real, 0.5) to double precision (float8) and widens
            // out-of-int4 integer literals to bigint/double; only int4-range integer literals stay real.
            Long val = extractLongLiteral(e);
            if (val != null && val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) {
                return true;
            }
        } else if (t.startsWith("numeric") || t.startsWith("decimal")
                || t.equals("double precision") || t.equals("float8")) {
            if (extractLongLiteral(e) != null || e instanceof DoubleValue) {
                return true;
            }
        } else if (t.equals("boolean") || t.equals("bool")) {
            if (e instanceof BooleanValue
                    || (e instanceof Column c && c.getTable() == null
                            && ("true".equalsIgnoreCase(c.getColumnName())
                                    || "false".equalsIgnoreCase(c.getColumnName())))) {
                return true;
            }
        } else if (t.equals("date")) {
            if (e instanceof DateValue
                    || (e instanceof DateTimeLiteralExpression dt && dt.getType() == DateTimeLiteralExpression.DateTime.DATE)) {
                return true;
            }
        } else if (t.equals("timestamp") || t.equals("timestamp without time zone")) {
            if (e instanceof TimestampValue
                    || (e instanceof DateTimeLiteralExpression dt && dt.getType() == DateTimeLiteralExpression.DateTime.TIMESTAMP)) {
                return true;
            }
        } else if (t.equals("uuid")) {
            if (e instanceof StringValue) {
                return true;
            }
        }

        if (e instanceof Column otherCol) {
            ColumnResolution otherRes = resolveColumn(otherCol, bindings);
            if (otherRes != null && otherRes.columnMetadata.dataType().equalsIgnoreCase(colType)) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Rewrite 3 (Phase 3): SARGABLE_DATE_FUNC_REWRITE (date / timestamp ONLY!)
    // -------------------------------------------------------------------------

    private static ExprRewriteOutcome rewriteSargableDateExpressions(
            Expression expr, Map<String, TableBinding> bindings) {
        return rewriteSargableDateExpressions(expr, bindings, 0);
    }

    private static ExprRewriteOutcome rewriteSargableDateExpressions(
            Expression expr, Map<String, TableBinding> bindings, int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return new ExprRewriteOutcome(false, expr, null);
        }
        if (expr instanceof AndExpression and) {
            ExprRewriteOutcome left = rewriteSargableDateExpressions(and.getLeftExpression(), bindings, depth + 1);
            ExprRewriteOutcome right = rewriteSargableDateExpressions(and.getRightExpression(), bindings, depth + 1);
            if (left.rewritten || right.rewritten) {
                and.setLeftExpression(left.expression);
                and.setRightExpression(right.expression);
                return new ExprRewriteOutcome(true, and, null);
            }
            return new ExprRewriteOutcome(false, expr, left.skipReason != null ? left.skipReason : right.skipReason);
        }
        if (expr instanceof OrExpression or) {
            ExprRewriteOutcome left = rewriteSargableDateExpressions(or.getLeftExpression(), bindings, depth + 1);
            ExprRewriteOutcome right = rewriteSargableDateExpressions(or.getRightExpression(), bindings, depth + 1);
            if (left.rewritten || right.rewritten) {
                or.setLeftExpression(left.expression);
                or.setRightExpression(right.expression);
                return new ExprRewriteOutcome(true, or, null);
            }
            return new ExprRewriteOutcome(false, expr, left.skipReason != null ? left.skipReason : right.skipReason);
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            ExprRewriteOutcome sub = rewriteSargableDateExpressions(pel.get(0), bindings, depth + 1);
            if (sub.rewritten) {
                return new ExprRewriteOutcome(true, new ParenthesedExpressionList<>(sub.expression), null);
            }
            return new ExprRewriteOutcome(false, expr, sub.skipReason);
        }
        if (expr instanceof EqualsTo eq) {
            return tryRewriteDateFuncEquals(eq, bindings);
        }
        return new ExprRewriteOutcome(false, expr, null);
    }

    private static ExprRewriteOutcome tryRewriteDateFuncEquals(EqualsTo eq, Map<String, TableBinding> bindings) {
        ExprRewriteOutcome forward = tryRewriteDateFuncPair(eq, eq.getLeftExpression(), eq.getRightExpression(), bindings);
        if (forward != null) {
            return forward;
        }
        ExprRewriteOutcome reverse = tryRewriteDateFuncPair(eq, eq.getRightExpression(), eq.getLeftExpression(), bindings);
        if (reverse != null) {
            return reverse;
        }
        return new ExprRewriteOutcome(false, eq, null);
    }

    private static ExprRewriteOutcome tryRewriteDateFuncPair(
            EqualsTo originalEq, Expression funcSide, Expression literalSide, Map<String, TableBinding> bindings) {
        Expression fnExpr = unwrapParens(funcSide);

        // Pattern A: EXTRACT(YEAR FROM col) = YYYY  or  DATE_PART('year', col) = YYYY
        YearTarget yearTarget = extractYearTargetColumn(fnExpr);
        if (yearTarget != null) {
            Long year = extractLongLiteral(literalSide);
            if (year == null || year < 1 || year > 9998) {
                return null;
            }
            ColumnResolution res = resolveColumn(yearTarget.column, bindings);
            if (res == null) {
                return new ExprRewriteOutcome(false, originalEq, "date column metadata unavailable");
            }
            String temporalKind = classifySafeTemporalType(res.columnMetadata.dataType());
            // PostgreSQL has no date_part(text, date) overload and implicitly promotes `date` to
            // preferred `timestamptz`, whereas EXTRACT(YEAR FROM date) is direct and timezone-free.
            if (temporalKind == null || (!yearTarget.allowDateType && "date".equals(temporalKind))) {
                return new ExprRewriteOutcome(false, originalEq,
                        "timestamptz/implicit-tz column type cannot be safely rewritten to fixed date boundaries");
            }
            LocalDate start = LocalDate.of(year.intValue(), 1, 1);
            LocalDate end = start.plusYears(1);
            return new ExprRewriteOutcome(true, buildHalfOpenTemporalRange(yearTarget.column, temporalKind, start, end), null);
        }

        // Pattern B: DATE_TRUNC('day'|'month'|'year', col) = DATE/TIMESTAMP/ISO literal
        // Strictly restricted to `timestamp without time zone`: PostgreSQL has no date_trunc(text, date)
        // overload and promotes `date` to preferred `timestamptz` (session TimeZone / DST dependent).
        if (fnExpr instanceof Function fn
                && fn.getName() != null
                && "date_trunc".equalsIgnoreCase(fn.getName())
                && fn.getParameters() != null
                && fn.getParameters().size() == 2) {
            Expression unitExpr = unwrapParens(fn.getParameters().get(0));
            Expression colExpr = unwrapParens(fn.getParameters().get(1));
            if (!(unitExpr instanceof StringValue sv) || !(colExpr instanceof Column col)) {
                return null;
            }
            String unit = sv.getValue().toLowerCase(Locale.ROOT).trim();
            if (!"day".equals(unit) && !"month".equals(unit) && !"year".equals(unit)) {
                return null;
            }
            LocalDate start = extractMidnightDateLiteral(literalSide);
            if (start == null) {
                return null;
            }
            if ("month".equals(unit) && start.getDayOfMonth() != 1) {
                return null;
            }
            if ("year".equals(unit) && (start.getMonthValue() != 1 || start.getDayOfMonth() != 1)) {
                return null;
            }
            if (start.getYear() < 1 || start.getYear() > 9998) {
                return null;
            }
            ColumnResolution res = resolveColumn(col, bindings);
            if (res == null) {
                return new ExprRewriteOutcome(false, originalEq, "date column metadata unavailable");
            }
            String temporalKind = classifySafeTemporalType(res.columnMetadata.dataType());
            if (!"timestamp".equals(temporalKind)) {
                return new ExprRewriteOutcome(false, originalEq,
                        "DATE_TRUNC rewrite is only provably timezone-free on timestamp without time zone");
            }
            LocalDate end = switch (unit) {
                case "day" -> start.plusDays(1);
                case "month" -> start.plusMonths(1);
                default -> start.plusYears(1);
            };
            return new ExprRewriteOutcome(true, buildHalfOpenTemporalRange(col, temporalKind, start, end), null);
        }

        return null;
    }

    private record YearTarget(Column column, boolean allowDateType) {
    }

    private static YearTarget extractYearTargetColumn(Expression fnExpr) {
        if (fnExpr instanceof ExtractExpression extract
                && extract.getName() != null
                && "year".equalsIgnoreCase(extract.getName().trim())
                && unwrapParens(extract.getExpression()) instanceof Column col) {
            return new YearTarget(col, true);
        }
        if (fnExpr instanceof Function fn
                && fn.getName() != null
                && "date_part".equalsIgnoreCase(fn.getName())
                && fn.getParameters() != null
                && fn.getParameters().size() == 2
                && unwrapParens(fn.getParameters().get(0)) instanceof StringValue sv
                && "year".equalsIgnoreCase(sv.getValue().trim())
                && unwrapParens(fn.getParameters().get(1)) instanceof Column col) {
            return new YearTarget(col, false);
        }
        return null;
    }

    /**
     * Returns {@code "date"} or {@code "timestamp"} ONLY for timezone-naive temporal types.
     * Strictly returns {@code null} for {@code timestamptz} / {@code timestamp with time zone}
     * because session {@code TimeZone} and DST transitions invalidate fixed calendar boundaries.
     */
    private static String classifySafeTemporalType(String dataType) {
        if (dataType == null) {
            return null;
        }
        String t = dataType.toLowerCase(Locale.ROOT).trim();
        if (t.equals("date")) {
            return "date";
        }
        if (t.equals("timestamp")
                || t.equals("timestamp without time zone")
                || t.startsWith("timestamp(") && !t.contains("with time zone")) {
            return "timestamp";
        }
        return null;
    }

    private static LocalDate extractMidnightDateLiteral(Expression expr) {
        Expression e = unwrapParens(expr);
        String raw = null;
        if (e instanceof DateTimeLiteralExpression dt) {
            if (dt.getType() == DateTimeLiteralExpression.DateTime.TIMESTAMPTZ) {
                return null;
            }
            if (dt.getType() == DateTimeLiteralExpression.DateTime.DATE
                    || dt.getType() == DateTimeLiteralExpression.DateTime.TIMESTAMP) {
                raw = stripSingleQuotes(dt.getValue());
            }
        } else if (e instanceof StringValue sv) {
            raw = sv.getValue();
        } else if (e instanceof CastExpression cast && cast.getColDataType() != null) {
            String targetType = cast.getColDataType().getDataType();
            if (classifySafeTemporalType(targetType) != null
                    && unwrapParens(cast.getLeftExpression()) instanceof StringValue sv) {
                raw = sv.getValue();
            }
        }
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        Matcher dateMatcher = ISO_DATE_PATTERN.matcher(trimmed);
        if (dateMatcher.matches()) {
            return parseIsoDate(dateMatcher.group(1));
        }
        Matcher tsMatcher = ISO_MIDNIGHT_TS_PATTERN.matcher(trimmed);
        if (tsMatcher.matches()) {
            return parseIsoDate(tsMatcher.group(1));
        }
        return null;
    }

    private static LocalDate parseIsoDate(String iso) {
        try {
            return LocalDate.parse(iso, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String stripSingleQuotes(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static Expression buildHalfOpenTemporalRange(
            Column col, String temporalKind, LocalDate start, LocalDate end) {
        Expression startLit;
        Expression endLit;
        if ("date".equals(temporalKind)) {
            startLit = new DateTimeLiteralExpression()
                    .withType(DateTimeLiteralExpression.DateTime.DATE)
                    .withValue("'" + start.format(DateTimeFormatter.ISO_LOCAL_DATE) + "'");
            endLit = new DateTimeLiteralExpression()
                    .withType(DateTimeLiteralExpression.DateTime.DATE)
                    .withValue("'" + end.format(DateTimeFormatter.ISO_LOCAL_DATE) + "'");
        } else {
            startLit = new DateTimeLiteralExpression()
                    .withType(DateTimeLiteralExpression.DateTime.TIMESTAMP)
                    .withValue("'" + start.format(DateTimeFormatter.ISO_LOCAL_DATE) + " 00:00:00'");
            endLit = new DateTimeLiteralExpression()
                    .withType(DateTimeLiteralExpression.DateTime.TIMESTAMP)
                    .withValue("'" + end.format(DateTimeFormatter.ISO_LOCAL_DATE) + " 00:00:00'");
        }
        GreaterThanEquals lower = new GreaterThanEquals();
        lower.setLeftExpression(col);
        lower.setRightExpression(startLit);

        MinorThan upper = new MinorThan();
        upper.setLeftExpression(col);
        upper.setRightExpression(endLit);

        return new ParenthesedExpressionList<>(new AndExpression(lower, upper));
    }

    // -------------------------------------------------------------------------
    // Rewrite 4 (Phase 3): REDUNDANT_DISTINCT_ELIMINATION
    // -------------------------------------------------------------------------

    private static String tryEliminateRedundantDistinct(PlainSelect ps, Map<String, TableBinding> bindings) {
        if (ps.getDistinct() == null) {
            return null;
        }
        if (ps.getDistinct().getOnSelectItems() != null && !ps.getDistinct().getOnSelectItems().isEmpty()) {
            return "DISTINCT ON cannot be eliminated";
        }
        if (ps.getGroupBy() != null || ps.getHaving() != null) {
            return "GROUP BY / HAVING with DISTINCT skipped";
        }
        if (bindings == null) {
            return "could not resolve all base tables for DISTINCT uniqueness proof";
        }
        if (!isProjectionGuaranteedUnique(ps, bindings)) {
            return "SELECT list does not provably cover a guaranteed-unique key";
        }
        ps.setDistinct(null);
        return "APPLIED";
    }

    /**
     * Proves mathematically that every row emitted by {@code ps} is distinct (bag multiplicity = 1):
     * either on a single base table whose projected columns cover a {@code PRIMARY KEY} or
     * non-null / {@code NULLS NOT DISTINCT} {@code UNIQUE} key, or across an {@code INNER}/{@code LEFT}
     * join chain where every joined table is equi-joined on a full non-partial PK/UNIQUE key of the
     * right-hand table.
     */
    private static boolean isProjectionGuaranteedUnique(PlainSelect ps, Map<String, TableBinding> bindings) {
        if (bindings == null || bindings.isEmpty() || ps.getGroupBy() != null || ps.getHaving() != null) {
            return false;
        }
        if (ps.getSelectItems() == null || ps.getSelectItems().isEmpty()) {
            return false;
        }
        // Reject set-returning functions, window functions, aggregates, and LATERAL joins.
        for (SelectItem<?> item : ps.getSelectItems()) {
            if (item == null || containsSrfOrAggregateOrWindow(item.getExpression())) {
                return false;
            }
        }
        if (!(ps.getFromItem() instanceof Table fromTable)) {
            return false;
        }
        String rootAlias = tableQualifier(fromTable).toLowerCase(Locale.ROOT);
        TableBinding rootBinding = bindings.get(rootAlias);
        if (rootBinding == null) {
            return false;
        }

        // Collect projected simple columns per table alias.
        Map<String, Set<String>> projectedByAlias = new HashMap<>();
        for (SelectItem<?> item : ps.getSelectItems()) {
            Expression expr = unwrapParens(item.getExpression());
            if (expr instanceof AllTableColumns atc) {
                if (atc.getTable() == null) {
                    return false;
                }
                String q = stripQuotes(atc.getTable().getName()).toLowerCase(Locale.ROOT);
                TableBinding tb = bindings.get(q);
                if (tb == null) {
                    return false;
                }
                projectedByAlias.computeIfAbsent(q, k -> new HashSet<>()).addAll(tb.metadata.columnOrder());
            } else if (expr instanceof AllColumns) {
                for (Map.Entry<String, TableBinding> e : bindings.entrySet()) {
                    projectedByAlias.computeIfAbsent(e.getKey(), k -> new HashSet<>())
                            .addAll(e.getValue().metadata.columnOrder());
                }
            } else if (expr instanceof Column col) {
                ColumnResolution res = resolveColumn(col, bindings);
                if (res != null) {
                    projectedByAlias.computeIfAbsent(res.binding.qualifier.toLowerCase(Locale.ROOT),
                            k -> new HashSet<>()).add(res.columnMetadata.name());
                }
            }
        }

        // Root table's guaranteed-unique key must be fully covered by projected columns.
        Set<String> rootProjected = projectedByAlias.getOrDefault(rootAlias, Set.of());
        if (!hasGuaranteedUniqueKeyCovered(rootBinding.metadata, rootProjected)) {
            return false;
        }

        // If there are JOINs, prove every join is at-most-1:1 (does not duplicate root rows)
        // and does not make the root table nullable (so only INNER or LEFT joins allowed).
        if (ps.getJoins() != null && !ps.getJoins().isEmpty()) {
            Set<String> joinedAliases = new HashSet<>();
            joinedAliases.add(rootAlias);
            for (Join join : ps.getJoins()) {
                if (join.isRight() || join.isFull() || join.isCross() || join.isNatural()
                        || join.getFromItem() instanceof LateralSubSelect
                        || !(join.getFromItem() instanceof Table joinTable)) {
                    return false;
                }
                String rightAlias = tableQualifier(joinTable).toLowerCase(Locale.ROOT);
                TableBinding rightBinding = bindings.get(rightAlias);
                if (rightBinding == null) {
                    return false;
                }
                Set<String> equiJoinedRightCols = extractEquiJoinedRightColumns(
                        join, rightAlias, joinedAliases, bindings);
                if (!rightBinding.metadata.hasUniqueOrPrimaryKeyCoveredBy(equiJoinedRightCols)) {
                    return false;
                }
                joinedAliases.add(rightAlias);
            }
        }
        return true;
    }

    /**
     * Checks whether {@code projectedCols} covers a full non-partial, non-expression {@code PRIMARY KEY}
     * or {@code UNIQUE} index that cannot admit duplicate {@code NULL} tuples (i.e. PostgreSQL 15+
     * {@code UNIQUE NULLS NOT DISTINCT}, or every index key column has {@code nullable == false}).
     */
    private static boolean hasGuaranteedUniqueKeyCovered(TableMetadata table, Set<String> projectedCols) {
        if (projectedCols == null || projectedCols.isEmpty()) {
            return false;
        }
        for (IndexMetadata idx : table.indexes()) {
            if (!(idx.primaryKey() || idx.unique())
                    || idx.partial()
                    || !idx.expressions().isEmpty()
                    || idx.columns().isEmpty()) {
                continue;
            }
            if (!projectedCols.containsAll(idx.columns())) {
                continue;
            }
            if (idx.primaryKey() || idx.nullsNotDistinct()) {
                return true;
            }
            boolean allNotNull = true;
            for (String colName : idx.columns()) {
                ColumnMetadata cm = table.columns().get(colName);
                if (cm == null || cm.nullable()) {
                    allNotNull = false;
                    break;
                }
            }
            if (allNotNull) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> extractEquiJoinedRightColumns(
            Join join,
            String rightAlias,
            Set<String> priorAliases,
            Map<String, TableBinding> bindings) {
        if (join.getOnExpressions() == null || join.getOnExpressions().isEmpty()) {
            return Set.of();
        }
        Set<String> matched = new HashSet<>();
        List<Expression> conjuncts = new ArrayList<>();
        for (Expression on : join.getOnExpressions()) {
            flattenAnd(on, conjuncts);
        }
        for (Expression conj : conjuncts) {
            Expression e = unwrapParens(conj);
            if (!(e instanceof EqualsTo eq)) {
                continue;
            }
            if (unwrapParens(eq.getLeftExpression()) instanceof Column c1
                    && unwrapParens(eq.getRightExpression()) instanceof Column c2) {
                ColumnResolution r1 = resolveColumn(c1, bindings);
                ColumnResolution r2 = resolveColumn(c2, bindings);
                if (r1 == null || r2 == null) {
                    continue;
                }
                String a1 = r1.binding.qualifier.toLowerCase(Locale.ROOT);
                String a2 = r2.binding.qualifier.toLowerCase(Locale.ROOT);
                if (a1.equals(rightAlias) && priorAliases.contains(a2)) {
                    matched.add(r1.columnMetadata.name());
                } else if (a2.equals(rightAlias) && priorAliases.contains(a1)) {
                    matched.add(r2.columnMetadata.name());
                }
            }
        }
        return matched;
    }

    private static boolean containsSrfOrAggregateOrWindow(Expression expr) {
        if (expr == null) {
            return false;
        }
        AtomicBoolean unsafe = new AtomicBoolean(false);
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function fn, S context) {
                if (fn.getName() != null) {
                    String lower = fn.getName().toLowerCase(Locale.ROOT);
                    if (SET_RETURNING_FUNCTIONS.contains(lower) || AGGREGATE_FUNCTIONS.contains(lower)) {
                        unsafe.set(true);
                        return null;
                    }
                }
                return super.visit(fn, context);
            }

            @Override
            public <S> Void visit(AnalyticExpression analytic, S context) {
                unsafe.set(true);
                return null;
            }
        }, null);
        return unsafe.get();
    }

    // -------------------------------------------------------------------------
    // Rewrite 6 (Phase 3): HAVING_PUSHDOWN_TO_WHERE
    // -------------------------------------------------------------------------

    private static String tryPushdownHavingToWhere(PlainSelect ps) {
        GroupByElement gb = ps.getGroupBy();
        if (gb == null) {
            return "HAVING without GROUP BY cannot be pushed down (empty-table semantics)";
        }
        if (hasGroupingSetsOrRollup(ps)) {
            return "GROUPING SETS / ROLLUP / CUBE HAVING cannot be safely pushed down";
        }
        ExpressionList<?> gbExprs = gb.getGroupByExpressionList();
        if (gbExprs == null || gbExprs.isEmpty()) {
            return "empty GROUP BY cannot be pushed down";
        }

        // Collect SELECT aliases so we never push a predicate referencing a SELECT alias.
        Set<String> selectAliases = new HashSet<>();
        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item != null && item.getAlias() != null && item.getAlias().getName() != null) {
                    selectAliases.add(stripQuotes(item.getAlias().getName()).toLowerCase(Locale.ROOT));
                }
            }
        }

        // Collect normalized keys of plain GROUP BY columns (skip ordinals like GROUP BY 1).
        Set<String> groupByKeys = new HashSet<>();
        for (Object item : gbExprs) {
            if (item instanceof Column col) {
                String key = canonicalColumnKey(col);
                if (key != null) {
                    // If an unqualified GROUP BY column matches a SELECT alias that aliases a
                    // non-column expression, refuse conservatively.
                    if (col.getTable() == null
                            && selectAliases.contains(stripQuotes(col.getColumnName()).toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    groupByKeys.add(key);
                }
            }
        }
        if (groupByKeys.isEmpty()) {
            return null;
        }

        List<Expression> conjuncts = new ArrayList<>();
        flattenAnd(ps.getHaving(), conjuncts);
        List<Expression> toPush = new ArrayList<>();
        List<Expression> toKeep = new ArrayList<>();
        String skipReason = null;

        for (Expression conj : conjuncts) {
            if (isSafeHavingPushdownConjunct(conj, groupByKeys)) {
                toPush.add(conj);
            } else {
                toKeep.add(conj);
                if (containsJdbcParameter(conj)) {
                    skipReason = "HAVING conjunct contains JDBC parameter; skipped to preserve ? order";
                }
            }
        }

        if (toPush.isEmpty()) {
            return skipReason;
        }

        Expression pushedExpr = combineAnd(toPush);
        if (ps.getWhere() == null) {
            ps.setWhere(pushedExpr);
        } else {
            Expression existing = ps.getWhere();
            if (existing instanceof OrExpression) {
                existing = new ParenthesedExpressionList<>(existing);
            }
            // Wrap pushed OR expressions too so `WHERE a = 1` + `HAVING b = 1 OR b = 2`
            // becomes `WHERE a = 1 AND (b = 1 OR b = 2)`, never `WHERE a = 1 AND b = 1 OR b = 2`.
            if (pushedExpr instanceof OrExpression) {
                pushedExpr = new ParenthesedExpressionList<>(pushedExpr);
            }
            ps.setWhere(new AndExpression(existing, pushedExpr));
        }

        ps.setHaving(toKeep.isEmpty() ? null : combineAnd(toKeep));
        return "APPLIED";
    }

    private static boolean hasGroupingSetsOrRollup(PlainSelect ps) {
        GroupByElement gb = ps.getGroupBy();
        if (gb == null) {
            return false;
        }
        if (gb.isMysqlWithRollup()) {
            return true;
        }
        if (gb.getGroupingSets() != null && !gb.getGroupingSets().isEmpty()) {
            return true;
        }
        ExpressionList<?> gbExprs = gb.getGroupByExpressionList();
        if (gbExprs != null) {
            for (Object item : gbExprs) {
                if (item instanceof Function fn && fn.getName() != null) {
                    String name = fn.getName().toLowerCase(Locale.ROOT);
                    if (name.equals("rollup") || name.equals("cube") || name.equals("grouping sets")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * A {@code HAVING} conjunct is safe to push down into {@code WHERE} iff it contains zero
     * functions (ruling out aggregates and volatile functions), zero subqueries, zero window
     * expressions, zero JDBC {@code ?}/named parameters (preventing positional shifting), at least
     * one column reference, and every column reference appears verbatim in {@code groupByKeys}.
     */
    private static boolean isSafeHavingPushdownConjunct(Expression conj, Set<String> groupByKeys) {
        AtomicBoolean unsafe = new AtomicBoolean(false);
        AtomicBoolean hasCol = new AtomicBoolean(false);
        conj.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function function, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(AnalyticExpression analytic, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(JdbcParameter parameter, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(JdbcNamedParameter parameter, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(ParenthesedSelect select, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Select select, S context) {
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(CastExpression cast, S context) {
                // Pushing a cast ahead of existing WHERE filters can raise invalid-input-syntax errors.
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Division division, S context) {
                // Pushing division ahead of WHERE filters can raise division-by-zero errors.
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Modulo modulo, S context) {
                // Pushing modulo ahead of WHERE filters can raise division-by-zero errors.
                unsafe.set(true);
                return null;
            }

            @Override
            public <S> Void visit(Column column, S context) {
                String name = column.getColumnName();
                if (column.getTable() == null && name != null
                        && ("true".equalsIgnoreCase(name) || "false".equalsIgnoreCase(name))) {
                    return null;
                }
                hasCol.set(true);
                String key = canonicalColumnKey(column);
                if (key == null || !groupByKeys.contains(key)) {
                    unsafe.set(true);
                }
                return null;
            }
        }, null);
        return !unsafe.get() && hasCol.get();
    }

    // -------------------------------------------------------------------------
    // Rewrite 7 (Phase 3): LEFT_JOIN_TO_INNER_JOIN
    // -------------------------------------------------------------------------

    private static boolean tryRewriteLeftJoinToInnerJoin(PlainSelect ps) {
        List<Join> joins = ps.getJoins();
        if (joins == null || joins.isEmpty() || ps.getWhere() == null) {
            return false;
        }
        // Conservatively skip queries mixing RIGHT, FULL, NATURAL, or USING joins.
        for (Join j : joins) {
            if (j.isRight() || j.isFull() || j.isNatural()
                    || (j.getUsingColumns() != null && !j.getUsingColumns().isEmpty())) {
                return false;
            }
        }

        // Collect unique qualifiers across FROM + JOINs.
        Set<String> allQualifiers = new HashSet<>();
        String fromQual = fromItemQualifier(ps.getFromItem());
        if (fromQual == null) {
            return false;
        }
        allQualifiers.add(fromQual);
        List<String> joinQualifiers = new ArrayList<>(joins.size());
        for (Join j : joins) {
            String q = fromItemQualifier(j.getFromItem());
            if (q == null || !allQualifiers.add(q)) {
                return false;
            }
            joinQualifiers.add(q);
        }

        List<Expression> whereConjuncts = new ArrayList<>();
        flattenAnd(ps.getWhere(), whereConjuncts);

        boolean changed = false;
        boolean progress = true;
        while (progress) {
            progress = false;
            for (int i = 0; i < joins.size(); i++) {
                Join join = joins.get(i);
                if (!join.isLeft()) {
                    continue;
                }
                String rightQual = joinQualifiers.get(i);
                boolean nullRejected = hasNullRejectingConjunctFor(whereConjuncts, rightQual);
                // Fixed-point propagation: a subsequent INNER JOIN whose ON clause strictly rejects
                // NULL on rightQual also forces this LEFT JOIN to behave identically to INNER JOIN.
                if (!nullRejected) {
                    for (int k = i + 1; k < joins.size(); k++) {
                        Join later = joins.get(k);
                        if (!later.isLeft() && !later.isRight() && !later.isFull()
                                && later.getOnExpressions() != null) {
                            List<Expression> laterOn = new ArrayList<>();
                            for (Expression on : later.getOnExpressions()) {
                                flattenAnd(on, laterOn);
                            }
                            if (hasNullRejectingConjunctFor(laterOn, rightQual)) {
                                nullRejected = true;
                                break;
                            }
                        }
                    }
                }
                if (nullRejected) {
                    join.setLeft(false);
                    join.setOuter(false);
                    join.setInner(true);
                    changed = true;
                    progress = true;
                }
            }
        }
        return changed;
    }

    private static String fromItemQualifier(FromItem item) {
        if (item == null) {
            return null;
        }
        if (item.getAlias() != null && item.getAlias().getName() != null && !item.getAlias().getName().isBlank()) {
            return stripQuotes(item.getAlias().getName()).toLowerCase(Locale.ROOT);
        }
        if (item instanceof Table t && t.getName() != null && !t.getName().isBlank()) {
            return stripQuotes(t.getName()).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    /**
     * Checks whether any top-level {@code AND} conjunct strictly evaluates to {@code FALSE} or
     * {@code UNKNOWN} whenever all columns of {@code targetQualifier} are {@code NULL}.
     * Explicitly refuses {@code IS NULL}, {@code COALESCE}, {@code CASE}, {@code IS [NOT] DISTINCT FROM},
     * {@code OR}, {@code NOT}, and {@code NOT IN (SELECT ...)} (where {@code NULL NOT IN ()} is {@code TRUE}!).
     */
    private static boolean hasNullRejectingConjunctFor(List<Expression> conjuncts, String targetQualifier) {
        for (Expression raw : conjuncts) {
            Expression e = unwrapParens(raw);
            if (e instanceof IsDistinctExpression) {
                continue;
            }
            if (e instanceof IsNullExpression isNull) {
                if (isNull.isNot() && isColumnOfQualifier(isNull.getLeftExpression(), targetQualifier)) {
                    return true;
                }
                continue;
            }
            if (e instanceof ComparisonOperator cmp) {
                // 3VL guard: `NULL <> ALL (SELECT ... WHERE false)` and `NULL = ALL (ARRAY[]::text[])`
                // evaluate to TRUE (vacuous universal quantification) when the RHS is empty!
                if (isQuantifiedExpression(cmp.getLeftExpression())
                        || isQuantifiedExpression(cmp.getRightExpression())) {
                    continue;
                }
                if (isColumnOfQualifier(cmp.getLeftExpression(), targetQualifier)
                        || isColumnOfQualifier(cmp.getRightExpression(), targetQualifier)) {
                    return true;
                }
                continue;
            }
            if (e instanceof LikeExpression like) {
                if (isColumnOfQualifier(like.getLeftExpression(), targetQualifier)) {
                    return true;
                }
                continue;
            }
            if (e instanceof Between between) {
                if (isColumnOfQualifier(between.getLeftExpression(), targetQualifier)) {
                    return true;
                }
                continue;
            }
            if (e instanceof InExpression inExpr) {
                // CRITICAL 3VL guard: NULL NOT IN (SELECT ...) evaluates to TRUE when the subquery is empty!
                // Only treat non-empty non-subquery value ExpressionLists as strictly null-rejecting.
                if (isColumnOfQualifier(inExpr.getLeftExpression(), targetQualifier)
                        && isNonEmptyValueExpressionList(inExpr.getRightExpression())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isQuantifiedExpression(Expression expr) {
        Expression e = unwrapParens(expr);
        if (e instanceof AnyComparisonExpression) {
            return true;
        }
        if (e instanceof Function fn && fn.getName() != null) {
            String name = fn.getName().toLowerCase(Locale.ROOT);
            return "all".equals(name) || "any".equals(name) || "some".equals(name);
        }
        return false;
    }

    private static boolean isNonEmptyValueExpressionList(Expression rhs) {
        if (!(rhs instanceof ExpressionList<?> list) || list.isEmpty()) {
            return false;
        }
        for (Object item : list) {
            if (!(item instanceof Expression elem)) {
                return false;
            }
            Expression unwrapped = unwrapParens(elem);
            if (unwrapped instanceof Select || unwrapped instanceof ParenthesedSelect) {
                return false;
            }
        }
        return true;
    }

    private static boolean isColumnOfQualifier(Expression expr, String targetQualifier) {
        Expression e = unwrapParens(expr);
        if (!(e instanceof Column col)) {
            return false;
        }
        if (col.getTable() == null || col.getTable().getName() == null || col.getTable().getName().isBlank()) {
            return false;
        }
        return stripQuotes(col.getTable().getName()).toLowerCase(Locale.ROOT).equals(targetQualifier);
    }

    // -------------------------------------------------------------------------
    // Shared Expression Helpers
    // -------------------------------------------------------------------------

    private static Expression unwrapParens(Expression expr) {
        Expression cur = expr;
        int depth = 0;
        while (cur instanceof ParenthesedExpressionList<?> pel && pel.size() == 1 && depth++ < MAX_RECURSION_DEPTH) {
            cur = pel.get(0);
        }
        return cur;
    }

    private static void flattenAnd(Expression expr, List<Expression> out) {
        flattenAnd(expr, out, 0);
    }

    private static void flattenAnd(Expression expr, List<Expression> out, int depth) {
        if (expr == null) {
            return;
        }
        if (depth > MAX_RECURSION_DEPTH) {
            out.add(expr);
            return;
        }
        Expression e = unwrapParens(expr);
        if (e instanceof AndExpression and) {
            flattenAnd(and.getLeftExpression(), out, depth + 1);
            flattenAnd(and.getRightExpression(), out, depth + 1);
            return;
        }
        if (e != null) {
            out.add(e);
        }
    }

    private static Expression combineAnd(List<Expression> exprs) {
        Expression acc = exprs.get(0);
        if (acc instanceof OrExpression && exprs.size() > 1) {
            acc = new ParenthesedExpressionList<>(acc);
        }
        for (int i = 1; i < exprs.size(); i++) {
            Expression next = exprs.get(i);
            if (next instanceof OrExpression) {
                next = new ParenthesedExpressionList<>(next);
            }
            acc = new AndExpression(acc, next);
        }
        return acc;
    }

    private static boolean containsJdbcParameter(Expression expr) {
        if (expr == null) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean(false);
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(JdbcParameter parameter, S context) {
                found.set(true);
                return null;
            }

            @Override
            public <S> Void visit(JdbcNamedParameter parameter, S context) {
                found.set(true);
                return null;
            }
        }, null);
        return found.get();
    }

    // -------------------------------------------------------------------------
    // Existing Safe Rewrites (OR -> IN, Subquery ORDER BY, SELECT *, NOT IN)
    // -------------------------------------------------------------------------

    private record OrCollapseOutcome(boolean rewritten, Expression expression) {
    }

    private static OrCollapseOutcome collapseOrChains(Expression expr) {
        return collapseOrChains(expr, 0);
    }

    private static OrCollapseOutcome collapseOrChains(Expression expr, int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return new OrCollapseOutcome(false, expr);
        }
        if (expr instanceof AndExpression and) {
            OrCollapseOutcome left = collapseOrChains(and.getLeftExpression(), depth + 1);
            OrCollapseOutcome right = collapseOrChains(and.getRightExpression(), depth + 1);
            if (left.rewritten || right.rewritten) {
                and.setLeftExpression(left.expression);
                and.setRightExpression(right.expression);
                return new OrCollapseOutcome(true, and);
            }
            return new OrCollapseOutcome(false, expr);
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            Expression inner = pel.get(0);
            OrCollapseOutcome sub = collapseOrChains(inner, depth + 1);
            if (sub.rewritten) {
                return new OrCollapseOutcome(true, new ParenthesedExpressionList<>(sub.expression));
            }
            return new OrCollapseOutcome(false, expr);
        }
        if (expr instanceof OrExpression) {
            List<Expression> branches = new ArrayList<>();
            flattenOr(expr, branches, 0);
            if (branches.size() >= 2) {
                InExpression collapsed = tryCollapseBranches(branches);
                if (collapsed != null) {
                    return new OrCollapseOutcome(true, collapsed);
                }
            }
        }
        return new OrCollapseOutcome(false, expr);
    }

    private static void flattenOr(Expression expr, List<Expression> out, int depth) {
        if (depth > MAX_RECURSION_DEPTH) {
            out.add(expr);
            return;
        }
        if (expr instanceof ParenthesedExpressionList<?> pel && pel.size() == 1) {
            flattenOr(pel.get(0), out, depth + 1);
            return;
        }
        if (expr instanceof OrExpression or) {
            flattenOr(or.getLeftExpression(), out, depth + 1);
            flattenOr(or.getRightExpression(), out, depth + 1);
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
        return stripSubqueryOrderBy(outer, orderSensitiveAggregates, 0);
    }

    private static boolean stripSubqueryOrderBy(
            PlainSelect outer, Set<String> orderSensitiveAggregates, int depth) {
        if (outer == null || depth > MAX_RECURSION_DEPTH) {
            return false;
        }
        boolean changed = false;
        boolean outerDependsOnFromOrder = outerDependsOnInputOrder(outer, orderSensitiveAggregates);

        if (!outerDependsOnFromOrder) {
            if (outer.getFromItem() instanceof ParenthesedSelect ps
                    && ps.getSelect() instanceof PlainSelect sub) {
                changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates, depth + 1);
            }
            if (outer.getJoins() != null) {
                for (Join join : outer.getJoins()) {
                    if (join.getFromItem() instanceof ParenthesedSelect ps
                            && ps.getSelect() instanceof PlainSelect sub) {
                        changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates, depth + 1);
                    }
                }
            }
        }
        if (outer.getWhere() != null) {
            changed |= stripOrderByInPredicateSubqueries(outer.getWhere(), orderSensitiveAggregates, depth + 1);
        }
        return changed;
    }

    private static boolean stripOrderByInPredicateSubqueries(
            Expression expr, Set<String> orderSensitiveAggregates, int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return false;
        }
        boolean changed = false;
        if (expr instanceof AndExpression and) {
            changed |= stripOrderByInPredicateSubqueries(and.getLeftExpression(), orderSensitiveAggregates, depth + 1);
            changed |= stripOrderByInPredicateSubqueries(and.getRightExpression(), orderSensitiveAggregates, depth + 1);
        } else if (expr instanceof OrExpression or) {
            changed |= stripOrderByInPredicateSubqueries(or.getLeftExpression(), orderSensitiveAggregates, depth + 1);
            changed |= stripOrderByInPredicateSubqueries(or.getRightExpression(), orderSensitiveAggregates, depth + 1);
        } else if (expr instanceof ParenthesedExpressionList<?> pel) {
            for (Object item : pel) {
                if (item instanceof Expression child) {
                    changed |= stripOrderByInPredicateSubqueries(child, orderSensitiveAggregates, depth + 1);
                }
            }
        } else if (expr instanceof InExpression inExpr
                && inExpr.getRightExpression() instanceof ParenthesedSelect ps
                && ps.getSelect() instanceof PlainSelect sub) {
            changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates, depth + 1);
        } else if (expr instanceof ExistsExpression exists
                && exists.getRightExpression() instanceof ParenthesedSelect ps
                && ps.getSelect() instanceof PlainSelect sub) {
            changed |= stripOrderByInSubselect(sub, orderSensitiveAggregates, depth + 1);
        }
        return changed;
    }

    private static boolean stripOrderByInSubselect(
            PlainSelect sub, Set<String> orderSensitiveAggregates, int depth) {
        if (sub == null || depth > MAX_RECURSION_DEPTH) {
            return false;
        }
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
        changed |= stripSubqueryOrderBy(sub, orderSensitiveAggregates, depth + 1);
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

            @Override
            public <S> Void visit(JdbcNamedParameter parameter, S context) {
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
        String qualifier = tableQualifier(table);
        String key = qualifier.toLowerCase(Locale.ROOT);
        if (bindings.containsKey(key)) {
            return false;
        }
        bindings.put(key, new TableBinding(qualifier, table, metaOpt.get()));
        return true;
    }

    private static String tableQualifier(Table table) {
        return (table.getAlias() != null && table.getAlias().getName() != null)
                ? stripQuotes(table.getAlias().getName())
                : stripQuotes(table.getName());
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
        return rewriteNotInExpression(expr, outerBindings, schema, 0);
    }

    private static NotInOutcome rewriteNotInExpression(
            Expression expr,
            Map<String, TableBinding> outerBindings,
            SchemaMetadata schema,
            int depth) {
        if (expr == null || depth > MAX_RECURSION_DEPTH) {
            return new NotInOutcome(false, expr, null);
        }
        if (expr instanceof AndExpression and) {
            NotInOutcome left = rewriteNotInExpression(and.getLeftExpression(), outerBindings, schema, depth + 1);
            NotInOutcome right = rewriteNotInExpression(and.getRightExpression(), outerBindings, schema, depth + 1);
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
        boolean hasDistinctOn = subSelect.getDistinct() != null
                && subSelect.getDistinct().getOnSelectItems() != null
                && !subSelect.getDistinct().getOnSelectItems().isEmpty();
        if (subSelect.getGroupBy() != null
                || subSelect.getHaving() != null
                || subSelect.getLimit() != null
                || subSelect.getOffset() != null
                || subSelect.getFetch() != null
                || subSelect.getForMode() != null
                || subSelect.getForUpdateTable() != null
                || hasDistinctOn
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
