package io.github.wadiobao.dboptz.sql.api;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;

/**
 * A SQL check applied to every statement that passes through the proxy.
 *
 * <h2>Contract for implementors</h2>
 * <ul>
 *   <li><b>Thread safety.</b> One instance is called concurrently from many threads; it must be
 *       stateless or thread-safe.</li>
 *   <li><b>Detect only.</b> A rule describes what it found. It does not decide whether the
 *       statement is blocked; that depends on the configured {@link Mode}.</li>
 *   <li><b>Read-only.</b> Do not modify anything reachable from the {@link RuleContext}.</li>
 *   <li><b>No side effects.</b> Do not touch the database, the network or the connection.</li>
 *   <li><b>No literals in messages.</b> Messages end up in logs; they must not contain values
 *       from the SQL text.</li>
 *   <li><b>Never return {@code null}.</b> Use {@link RuleResult#pass()} for "nothing found".</li>
 *   <li><b>Exceptions.</b> If a {@link RuleCategory#GUARD} rule throws while enforcing, the
 *       statement is blocked. If a {@link RuleCategory#LINT} rule throws, it is reported and the
 *       statement continues.</li>
 * </ul>
 *
 * @since 0.1.0
 */
public interface SqlRule extends OptzRule {

    /**
     * Looks for a problem in a statement that was parsed completely.
     *
     * @param context read-only view of the statement; never {@code null}
     * @return the outcome; never {@code null}
     */
    RuleResult detect(RuleContext context);
}
