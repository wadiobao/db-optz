package io.github.wadiobao.dboptz.sql.engine;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import java.util.List;

/**
 * Result of evaluating one SQL text.
 *
 * @param findings      everything the rules reported, in order; unmodifiable
 * @param violation     the exception to throw to block the statement, or
 *                      {@code null} to let it run
 * @param statementInfo optional parsed statement summary reused from evaluation to avoid
 *                      redundant cache lookups or parsing in callers such as {@code jdbc-proxy};
 *                      may be {@code null} when bypassed or when an error occurred before parsing
 */
public record Outcome(
        List<Finding> findings,
        SqlGuardViolationException violation,
        SqlStatementInfo statementInfo) {

    public Outcome {
        findings = List.copyOf(findings);
    }

    /** Backward-compatible 2-arg constructor when parsed statement info is not attached. */
    public Outcome(List<Finding> findings, SqlGuardViolationException violation) {
        this(findings, violation, null);
    }

    /** Returns {@code true} if the statement may proceed. */
    public boolean allowed() {
        return violation == null;
    }
}
