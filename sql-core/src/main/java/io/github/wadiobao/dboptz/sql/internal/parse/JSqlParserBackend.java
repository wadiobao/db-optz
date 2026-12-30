package io.github.wadiobao.dboptz.sql.internal.parse;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import net.sf.jsqlparser.parser.AbstractJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;

/**
 * Default {@link SqlParserBackend} backed by JSqlParser with dialect awareness and a shared
 * bounded daemon executor pool (preventing per-miss OS thread exhaustion).
 *
 * <p>AST nodes produced by JSqlParser are analysed in a single pass and immediately discarded so
 * only lightweight {@link SqlStatementInfo} summaries are retained in cache.
 */
public final class JSqlParserBackend implements SqlParserBackend {

    /** Shared stateless instance (reuses DEFAULT_ANALYZER when config uses DEFAULT_PURE_FUNCTIONS). */
    public static final JSqlParserBackend INSTANCE = new JSqlParserBackend();

    private static final StatementAnalyzer DEFAULT_ANALYZER =
            new StatementAnalyzer(ParserConfig.DEFAULT_PURE_FUNCTIONS);

    private static final ExecutorService PARSE_EXECUTOR = createBoundedDaemonExecutor();

    private static ExecutorService createBoundedDaemonExecutor() {
        int cpus = Math.max(2, Runtime.getRuntime().availableProcessors());
        int core = Math.min(8, cpus);
        int max = Math.max(core, Math.min(16, cpus * 2));
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "dboptz-sql-parser-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                core,
                max,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    @Override
    public String name() {
        return "jsqlparser";
    }

    @Override
    public SqlStatementInfo parseUncached(String sql, String fingerprint, ParserConfig config) {
        String dialectKey = config.dialectKey();
        boolean isPostgres = isPostgresFamily(dialectKey);
        // Fail closed on MySQL executable comments (/*! ... */) and optimizer hints (/*+ ... */)
        // on non-PostgreSQL / generic dialects because JSqlParser lexes them as plain comments.
        if (!isPostgres && containsExecutableOrHintComment(sql)) {
            return SqlStatementInfo.failed(
                    ParseStatus.FAILED,
                    "executable or hint comments are not permitted",
                    fingerprint);
        }

        StatementAnalyzer analyzer = config.pureFunctions() == ParserConfig.DEFAULT_PURE_FUNCTIONS
                ? DEFAULT_ANALYZER
                : new StatementAnalyzer(config.pureFunctions());
        AbstractJSqlParser.Dialect parserDialect = resolveDialect(dialectKey);
        long budgetNanos = config.parseTimeout().toNanos();
        long start = System.nanoTime();
        try {
            // Single invocation with shared bounded daemon executor: CCJSqlParserUtil internally
            // attempts fast mode first and falls back to complex mode on parse error.
            Statements statements = parseStatements(sql, parserDialect, budgetNanos);

            // On generic dialect, MySQL backslash-escaped quotes (\') can split statements
            // differently than ANSI/PostgreSQL lexing. If a backslash-quote and semicolon both
            // appear, verify MySQL dialect parsing too so smuggled statements never slip through.
            if (isGenericDialect(dialectKey) && sql.indexOf("\\'") >= 0 && sql.indexOf(';') >= 0) {
                long remaining = budgetNanos - (System.nanoTime() - start);
                if (remaining <= 0) {
                    return SqlStatementInfo.failed(
                            ParseStatus.TIMEOUT, "parsing exceeded the time limit", fingerprint);
                }
                Statements mysqlStatements = parseStatements(sql, AbstractJSqlParser.Dialect.MYSQL, remaining);
                if (mysqlStatements == null || mysqlStatements.size() != statements.size()) {
                    return SqlStatementInfo.failed(
                            ParseStatus.FAILED, "dialect_statement_boundary_mismatch", fingerprint);
                }
            }
            return toStatementInfo(statements, sql, fingerprint, analyzer);
        } catch (RejectedExecutionException e) {
            // Treat bounded pool saturation as transient TIMEOUT so CachingSqlParser does not cache it.
            return SqlStatementInfo.failed(
                    ParseStatus.TIMEOUT, "parser_pool_saturated", fingerprint);
        } catch (Exception | StackOverflowError e) {
            boolean timedOut = hasTimeoutCause(e) || (System.nanoTime() - start >= budgetNanos);
            return SqlStatementInfo.failed(
                    timedOut ? ParseStatus.TIMEOUT : ParseStatus.FAILED, shortMessage(e), fingerprint);
        }
    }

    private static Statements parseStatements(
            String sql, AbstractJSqlParser.Dialect dialect, long budgetNanos) throws Exception {
        long timeoutMillis = Math.max(1L, budgetNanos / 1_000_000L);
        return CCJSqlParserUtil.parseStatements(sql, PARSE_EXECUTOR, parser -> parser
                .withDialect(dialect)
                .withBlankLinesAsSeparator(false)
                .withUnsupportedStatements()
                .withAllowComplexParsing(true)
                .withTimeOut(timeoutMillis));
        // Deliberately NOT using withErrorRecovery(): skipping an unparseable statement breaks fail-closed.
    }

    static AbstractJSqlParser.Dialect resolveDialect(String dialectKey) {
        if (dialectKey == null || dialectKey.isBlank()) {
            return AbstractJSqlParser.Dialect.POSTGRESQL;
        }
        return switch (dialectKey.toLowerCase(Locale.ROOT)) {
            case "postgresql", "postgres", "pg" -> AbstractJSqlParser.Dialect.POSTGRESQL;
            case "cockroachdb", "cockroach" -> AbstractJSqlParser.Dialect.COCKROACHDB;
            case "mysql" -> AbstractJSqlParser.Dialect.MYSQL;
            case "mariadb" -> AbstractJSqlParser.Dialect.MARIADB;
            case "oracle" -> AbstractJSqlParser.Dialect.ORACLE;
            case "sqlserver", "mssql" -> AbstractJSqlParser.Dialect.SQLSERVER;
            case "h2" -> AbstractJSqlParser.Dialect.H2;
            case "sqlite" -> AbstractJSqlParser.Dialect.SQLITE;
            case "snowflake" -> AbstractJSqlParser.Dialect.SNOWFLAKE;
            case "bigquery" -> AbstractJSqlParser.Dialect.BIGQUERY;
            case "generic", "ansi", "ansi_sql" -> AbstractJSqlParser.Dialect.ANSI_SQL;
            default -> AbstractJSqlParser.Dialect.ANSI_SQL;
        };
    }

    private static boolean isPostgresFamily(String dialectKey) {
        return "postgresql".equals(dialectKey)
                || "postgres".equals(dialectKey)
                || "pg".equals(dialectKey)
                || "cockroachdb".equals(dialectKey)
                || "cockroach".equals(dialectKey);
    }

    private static boolean isGenericDialect(String dialectKey) {
        return "generic".equals(dialectKey) || "ansi".equals(dialectKey) || "ansi_sql".equals(dialectKey);
    }

    /**
     * Detects MySQL executable comments ({@code /*! ... *\/}) and optimizer hints
     * ({@code /*+ ... *\/}) outside quoted string literals under both standard SQL and
     * backslash-escape string rules so neither MySQL mode can smuggle hidden SQL.
     */
    static boolean containsExecutableOrHintComment(String sql) {
        if (sql == null || (sql.indexOf("/*!") < 0 && sql.indexOf("/*+") < 0)) {
            return false;
        }
        return scanForExecutableComment(sql, false) || scanForExecutableComment(sql, true);
    }

    private static boolean scanForExecutableComment(String sql, boolean backslashEscapes) {
        int len = sql.length();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inBacktick = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            char next = i + 1 < len ? sql.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n' || c == '\r') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inSingle) {
                if (backslashEscapes && c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == '\'') {
                    if (next == '\'') {
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                if (backslashEscapes && c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == '"') {
                    if (next == '"') {
                        i++;
                    } else {
                        inDouble = false;
                    }
                }
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    if (next == '`') {
                        i++;
                    } else {
                        inBacktick = false;
                    }
                }
                continue;
            }

            if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '`') {
                inBacktick = true;
            } else if (c == '-' && next == '-') {
                inLineComment = true;
                i++;
            } else if (c == '#') {
                inLineComment = true;
            } else if (c == '/' && next == '*') {
                char third = i + 2 < len ? sql.charAt(i + 2) : '\0';
                if (third == '!' || third == '+') {
                    return true;
                }
                inBlockComment = true;
                i++;
            }
        }
        return false;
    }

    private static boolean hasTimeoutCause(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof TimeoutException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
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
