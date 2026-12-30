package io.github.wadiobao.dboptz.kernel.api;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Thread-scoped authenticated tenant context for runtime anti-IDOR (cross-tenant access)
 * verification across all {@code db-optz} database adapters (SQL and NoSQL).
 *
 * <p>Bind the active tenant once at request entry (for example in a Spring {@code OncePerRequestFilter}
 * or authentication interceptor) using try-with-resources:
 * <pre>{@code
 * try (OptzTenantContext.Scope ignored = OptzTenantContext.open(authenticatedTenantId)) {
 *     filterChain.doFilter(request, response);
 * }
 * }</pre>
 *
 * <p>Nested scopes compose cleanly and restore the enclosing tenant (or call
 * {@link ThreadLocal#remove()} when exiting the outermost scope) so pooled servlet threads never
 * leak tenant state across requests. Precomputes a SHA-256 fingerprint once per scope so rules and
 * JDBC proxies can verify SQL literals and bound parameters without retaining or logging raw
 * business values.
 *
 * @since 0.5.0
 */
public final class OptzTenantContext {

    private static final ThreadLocal<Binding> CURRENT = new ThreadLocal<>();

    private OptzTenantContext() {
    }

    private record Binding(String tenantId, String tenantHash) {
    }

    /**
     * Auto-closeable scope handle restoring the previous tenant context on {@link #close()}.
     * Closing is idempotent and always clears the underlying {@link ThreadLocal} when no enclosing
     * scope exists.
     */
    public static final class Scope implements AutoCloseable {

        private final Binding previous;
        private boolean closed;

        private Scope(Binding previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /**
     * Binds {@code tenantId} to the current thread until the returned {@link Scope} is closed.
     *
     * @param tenantId non-null, non-blank canonical tenant identifier
     * @return closeable scope handle; always use inside try-with-resources
     * @throws IllegalArgumentException if {@code tenantId} is {@code null} or blank
     */
    public static Scope open(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be null or blank");
        }
        String canonical = tenantId.trim();
        Binding previous = CURRENT.get();
        CURRENT.set(new Binding(canonical, Fingerprints.hash(canonical)));
        return new Scope(previous);
    }

    /**
     * Convenience overload binding a numeric tenant identifier to the current thread.
     *
     * @param tenantId numeric tenant identifier
     * @return closeable scope handle; always use inside try-with-resources
     */
    public static Scope open(long tenantId) {
        return open(Long.toString(tenantId));
    }

    /** Runs {@code action} with {@code tenantId} bound on the current thread. */
    public static <T> T runAs(String tenantId, Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        try (Scope ignored = open(tenantId)) {
            return action.get();
        }
    }

    /** Runs {@code action} with {@code tenantId} bound on the current thread. */
    public static void runAs(String tenantId, Runnable action) {
        Objects.requireNonNull(action, "action");
        try (Scope ignored = open(tenantId)) {
            action.run();
        }
    }

    /** Returns {@code true} if an active tenant context is bound on the current thread. */
    public static boolean isActive() {
        return CURRENT.get() != null;
    }

    /** Returns the active canonical tenant ID on the current thread, or {@code null} if unbound. */
    public static String currentTenant() {
        Binding b = CURRENT.get();
        return b != null ? b.tenantId : null;
    }

    /**
     * Returns the precomputed SHA-256 fingerprint of the active tenant ID on the current thread,
     * or {@code null} if unbound.
     */
    public static String currentTenantHash() {
        Binding b = CURRENT.get();
        return b != null ? b.tenantHash : null;
    }

    /**
     * Tells whether {@code candidate} matches the active tenant ID on the current thread.
     * Always returns {@code false} if no tenant context is active or {@code candidate} is {@code null}.
     */
    public static boolean matches(String candidate) {
        Binding b = CURRENT.get();
        return b != null && candidate != null && b.tenantId.equals(candidate);
    }

    /**
     * Tells whether a precomputed {@link Fingerprints#hash(String)} digest matches the active
     * tenant context on the current thread.
     */
    public static boolean matchesHash(String candidateHash) {
        Binding b = CURRENT.get();
        return b != null && candidateHash != null && b.tenantHash.equals(candidateHash);
    }
}
