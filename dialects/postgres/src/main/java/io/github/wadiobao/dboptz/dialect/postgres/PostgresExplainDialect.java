package io.github.wadiobao.dboptz.dialect.postgres;

import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialect;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

/**
 * PostgreSQL {@link ExplainDialect} running planner-only {@code EXPLAIN (FORMAT JSON)} (and
 * {@code EXPLAIN (GENERIC_PLAN, FORMAT JSON)} on PostgreSQL 16+ for parameterised queries).
 *
 * @since 0.5.0
 */
public final class PostgresExplainDialect implements ExplainDialect {

    public static final PostgresExplainDialect INSTANCE = new PostgresExplainDialect();

    private volatile int cachedPgMajorVersion = -1;

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public PostgresExplainDialect() {
    }

    @Override
    public String dialectId() {
        return "postgresql";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public boolean matches(String databaseProductName) {
        return PostgresDialect.INSTANCE.matchesProductName(databaseProductName);
    }

    @Override
    public ExplainOutcome explain(Connection conn, String sql, int timeoutSeconds) throws SQLException {
        PlaceholderRewrite rewritten = rewriteJdbcPlaceholders(sql);
        String explainSql;
        if (rewritten.parameterCount > 0) {
            int majorVersion = cachedPgMajorVersion;
            if (majorVersion < 0) {
                majorVersion = conn.getMetaData().getDatabaseMajorVersion();
                cachedPgMajorVersion = majorVersion;
            }
            if (majorVersion < 16) {
                return ExplainOutcome.skippedParameterized();
            }
            explainSql = "EXPLAIN (GENERIC_PLAN, FORMAT JSON) " + rewritten.sql;
        } else {
            explainSql = "EXPLAIN (FORMAT JSON) " + sql;
        }

        String json = executeExplain(conn, explainSql, timeoutSeconds);
        Optional<PlanNode> planOpt = PostgresExplainJsonParser.parse(json);
        return planOpt.map(ExplainOutcome::ok).orElseGet(ExplainOutcome::error);
    }

    private static String executeExplain(Connection conn, String explainSql, int timeoutSeconds) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(Math.max(1, timeoutSeconds));
            try (ResultSet rs = stmt.executeQuery(explainSql)) {
                StringBuilder sb = new StringBuilder();
                while (rs.next()) {
                    sb.append(rs.getString(1));
                }
                return sb.toString();
            }
        }
    }

    public record PlaceholderRewrite(String sql, int parameterCount) {
    }

    /**
     * Rewrites unquoted JDBC {@code ?} placeholders outside string literals (including PostgreSQL
     * {@code E'...'} escape strings and {@code $tag$...$tag$} dollar-quoted strings), quoted
     * identifiers, comments, and {@code ??} JSONB escapes into PostgreSQL positional parameters
     * ({@code $1}, {@code $2}, ...) for {@code GENERIC_PLAN}.
     */
    public static PlaceholderRewrite rewriteJdbcPlaceholders(String sql) {
        if (sql.indexOf('?') < 0) {
            return new PlaceholderRewrite(sql, 0);
        }
        StringBuilder out = new StringBuilder(sql.length() + 16);
        int count = 0;
        boolean inSingleQuote = false;
        boolean escapeString = false;
        boolean inDoubleQuote = false;
        boolean inLineComment = false;
        int blockCommentDepth = 0;
        String dollarTag = null;

        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';

            if (inLineComment) {
                out.append(c);
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (blockCommentDepth > 0) {
                out.append(c);
                if (c == '/' && next == '*') {
                    out.append(next);
                    i++;
                    blockCommentDepth++;
                } else if (c == '*' && next == '/') {
                    out.append(next);
                    i++;
                    blockCommentDepth--;
                }
                continue;
            }
            if (dollarTag != null) {
                if (c == '$' && sql.startsWith(dollarTag, i)) {
                    out.append(dollarTag);
                    i += dollarTag.length() - 1;
                    dollarTag = null;
                } else {
                    out.append(c);
                }
                continue;
            }
            if (inSingleQuote) {
                out.append(c);
                if (escapeString && c == '\\' && i + 1 < sql.length()) {
                    out.append(next);
                    i++;
                } else if (c == '\'' && next == '\'') {
                    out.append(next);
                    i++;
                } else if (c == '\'') {
                    inSingleQuote = false;
                    escapeString = false;
                }
                continue;
            }
            if (inDoubleQuote) {
                out.append(c);
                if (c == '"' && next == '"') {
                    out.append(next);
                    i++;
                } else if (c == '"') {
                    inDoubleQuote = false;
                }
                continue;
            }

            if (c == '-' && next == '-') {
                inLineComment = true;
                out.append(c).append(next);
                i++;
            } else if (c == '/' && next == '*') {
                blockCommentDepth = 1;
                out.append(c).append(next);
                i++;
            } else if ((c == 'E' || c == 'e') && next == '\''
                    && (i == 0 || !isIdentifierPart(sql.charAt(i - 1)))) {
                inSingleQuote = true;
                escapeString = true;
                out.append(c).append(next);
                i++;
            } else if (c == '\'') {
                inSingleQuote = true;
                escapeString = false;
                out.append(c);
            } else if (c == '"') {
                inDoubleQuote = true;
                out.append(c);
            } else if (c == '$') {
                String tag = matchDollarTag(sql, i);
                if (tag != null) {
                    dollarTag = tag;
                    out.append(tag);
                    i += tag.length() - 1;
                } else {
                    out.append(c);
                }
            } else if (c == '?') {
                if (next == '?') {
                    // pgjdbc escaped literal '?' (used by PostgreSQL JSONB operators)
                    out.append("??");
                    i++;
                } else {
                    count++;
                    out.append('$').append(count);
                }
            } else {
                out.append(c);
            }
        }
        return new PlaceholderRewrite(out.toString(), count);
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String matchDollarTag(String sql, int start) {
        int j = start + 1;
        if (j < sql.length() && sql.charAt(j) == '$') {
            return "$$";
        }
        if (j < sql.length() && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
            while (j < sql.length() && isIdentifierPart(sql.charAt(j))) {
                j++;
            }
            if (j < sql.length() && sql.charAt(j) == '$') {
                return sql.substring(start, j + 1);
            }
        }
        return null;
    }
}
