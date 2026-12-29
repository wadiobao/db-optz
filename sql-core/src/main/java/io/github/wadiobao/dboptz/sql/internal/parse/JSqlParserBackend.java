package io.github.wadiobao.dboptz.sql.internal.parse;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import java.util.ArrayList;
import java.util.List;
import net.sf.jsqlparser.parser.AbstractJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;

/**
 * Default {@link SqlParserBackend} backed by JSqlParser in PostgreSQL dialect mode.
 *
 * <p>AST nodes produced by JSqlParser are analysed in a single pass and immediately discarded so
 * only lightweight {@link SqlStatementInfo} summaries are retained in cache.
 */
public final class JSqlParserBackend implements SqlParserBackend {

    /** Shared stateless instance (reuses DEFAULT_ANALYZER when config uses DEFAULT_PURE_FUNCTIONS). */
    public static final JSqlParserBackend INSTANCE = new JSqlParserBackend();

    private static final StatementAnalyzer DEFAULT_ANALYZER =
            new StatementAnalyzer(ParserConfig.DEFAULT_PURE_FUNCTIONS);

    @Override
    public String name() {
        return "jsqlparser";
    }

    @Override
    public SqlStatementInfo parseUncached(String sql, String fingerprint, ParserConfig config) {
        StatementAnalyzer analyzer = config.pureFunctions() == ParserConfig.DEFAULT_PURE_FUNCTIONS
                ? DEFAULT_ANALYZER
                : new StatementAnalyzer(config.pureFunctions());
        long budgetNanos = config.parseTimeout().toNanos();
        long start = System.nanoTime();
        try {
            Statements statements;
            try {
                // Fast mode handles almost every statement with minimal backtracking.
                statements = parseStatements(sql, false, budgetNanos);
            } catch (Exception | StackOverflowError fast) {
                // Retry in complex mode only with whatever remains of the original time budget.
                long remaining = budgetNanos - (System.nanoTime() - start);
                if (remaining <= 0) {
                    return SqlStatementInfo.failed(
                            ParseStatus.TIMEOUT, "parsing exceeded the time limit", fingerprint);
                }
                statements = parseStatements(sql, true, remaining);
            }
            return toStatementInfo(statements, sql, fingerprint, analyzer);
        } catch (Exception | StackOverflowError e) {
            boolean timedOut = System.nanoTime() - start >= budgetNanos;
            return SqlStatementInfo.failed(
                    timedOut ? ParseStatus.TIMEOUT : ParseStatus.FAILED, shortMessage(e), fingerprint);
        }
    }

    private static Statements parseStatements(String sql, boolean complex, long budgetNanos) throws Exception {
        long timeoutMillis = Math.max(1L, budgetNanos / 1_000_000L);
        return CCJSqlParserUtil.parseStatements(sql, parser -> parser
                .withDialect(AbstractJSqlParser.Dialect.POSTGRESQL)
                .withBlankLinesAsSeparator(false)
                .withUnsupportedStatements()
                .withAllowComplexParsing(complex)
                .withTimeOut(timeoutMillis));
        // Deliberately NOT using withErrorRecovery(): skipping an unparseable statement breaks fail-closed.
    }

    private static SqlStatementInfo toStatementInfo(
            Statements statements,
            String sql,
            String fingerprint,
            StatementAnalyzer analyzer) {
        if (statements == null || statements.size() == 0) {
            return SqlStatementInfo.failed(ParseStatus.FAILED, "no statement parsed", fingerprint);
        }
        List<StatementInfo> infos = new ArrayList<>(statements.size());
        for (int i = 0; i < statements.size(); i++) {
            Statement statement = statements.get(i);
            if (statement == null) {
                return SqlStatementInfo.failed(
                        ParseStatus.FAILED, "statement " + i + " could not be parsed", fingerprint);
            }
            infos.add(analyzer.analyze(statement));
        }
        return new SqlStatementInfo(ParseStatus.OK, infos, null, hasInteriorSemicolon(sql), fingerprint);
    }

    /** True if a semicolon appears anywhere except as the last non-blank character (zero-copy). */
    static boolean hasInteriorSemicolon(String sql) {
        int end = sql.length();
        while (end > 0 && Character.isWhitespace(sql.charAt(end - 1))) {
            end--;
        }
        if (end > 0 && sql.charAt(end - 1) == ';') {
            end--;
        }
        int idx = sql.indexOf(';');
        return idx >= 0 && idx < end;
    }

    /** Returns only the exception simple class name so parser error messages never leak SQL literals. */
    private static String shortMessage(Throwable e) {
        return e == null ? "parse_error" : e.getClass().getSimpleName();
    }
}
