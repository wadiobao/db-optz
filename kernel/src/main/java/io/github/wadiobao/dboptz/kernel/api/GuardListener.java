package io.github.wadiobao.dboptz.kernel.api;

/**
 * Callback notified whenever {@code db-optz} emits a {@link Finding} that passes the publisher's
 * minimum severity threshold.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface GuardListener {

    /**
     * Handles a single finding. Implementations should be fast, non-blocking, and thread-safe.
     *
     * @param finding the emitted finding; never {@code null}
     */
    void onFinding(Finding finding);
}
