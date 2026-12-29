package io.github.wadiobao.dboptz.sql.api;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import java.util.List;
import java.util.Objects;

/**
 * Immutable result of parsing a SQL text, which may contain several statements.
 *
 * <p>When {@link #status()} is {@link ParseStatus#OK}, {@link #statements()} holds one entry per
 * statement, in the order they appear. For every other status the list is empty and nothing is
 * known about the text. A text is never reported as {@code OK} when only part of it could be
 * parsed.
 *
 * <p>Instances are safe to share between threads and may be returned for repeated calls with the
 * same text. When produced by {@code SqlParser}, {@link #fingerprint()} caches the SHA-256
 * statement ID so warm-cache evaluations perform zero cryptographic hashing.
 *
 * @param status            the outcome of parsing; never {@code null}
 * @param statements        the statements found, in order; never {@code null}, unmodifiable
 * @param errorMessage      short description of the failure, or {@code null}; never contains SQL
 * @param interiorSemicolon {@code true} if a semicolon appears before the final non-blank char
 * @param fingerprint       cached 12-char hex SHA-256 fingerprint, or {@code null} if not computed
 * @since 0.1.0
 */
public record SqlStatementInfo(
        ParseStatus status,
        List<StatementInfo> statements,
        String errorMessage,
        boolean interiorSemicolon,
        String fingerprint) {

    /**
     * Creates a result, making a defensive copy of {@code statements}.
     *
     * @throws NullPointerException if {@code status} or {@code statements}, or any element of
     *                              {@code statements}, is {@code null}
     */
    public SqlStatementInfo {
        Objects.requireNonNull(status, "status");
        statements = List.copyOf(statements);
    }

    /** Backward-compatible 4-arg constructor (v0.1.0). */
    public SqlStatementInfo(
            ParseStatus status,
            List<StatementInfo> statements,
            String errorMessage,
            boolean interiorSemicolon) {
        this(status, statements, errorMessage, interiorSemicolon, null);
    }

    /** Tells whether the text was parsed completely. */
    public boolean parsed() {
        return status == ParseStatus.OK;
    }

    /** Tells whether the text contains more than one statement, according to the parser. */
    public boolean multiStatement() {
        return statements.size() > 1;
    }

    /** Creates the result for a text that could not be analysed. */
    public static SqlStatementInfo failed(ParseStatus status, String message) {
        return new SqlStatementInfo(status, List.of(), message, false, null);
    }

    /** Creates a failed result carrying a pre-computed fingerprint. */
    public static SqlStatementInfo failed(ParseStatus status, String message, String fingerprint) {
        return new SqlStatementInfo(status, List.of(), message, false, fingerprint);
    }
}
