package io.github.wadiobao.sqloptz.api;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Thread-scoped, programmatic escape hatch for bypassing {@code sql-optz} rules on trusted
 * application code paths (for example niche PostgreSQL syntax not yet supported by JSqlParser,
 * or controlled administrative maintenance).
 *
 * <p>Unlike SQL comment hints, this mechanism can only be invoked from Java application code and
 * cannot be injected through untrusted SQL inputs. Every bypass requires an explicit audit
 * {@code reason} and emits an {@code ENGINE_BYPASS} finding so security teams retain full
 * visibility. Nested scopes compose cleanly (uniting suppressed rule sets) and always restore
 * the enclosing scope in a {@code finally} block.
 *
 * @since 0.2.0
 */
public final class SqlOptzBypass {

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private SqlOptzBypass() {
    }

    /**
     * Immutable description of an active bypass scope on the current thread.
     *
     * @param suppressAll {@code true} if all rules and fail-closed checks are bypassed
     * @param ruleIds     uppercase rule IDs suppressed when {@code suppressAll} is {@code false}
     * @param reason      short justification recorded in audit logs; never {@code null} or blank
     */
    public record Scope(boolean suppressAll, Set<String> ruleIds, String reason) {
        public Scope {
            Objects.requireNonNull(ruleIds, "ruleIds");
            Objects.requireNonNull(reason, "reason");
            if (reason.isBlank()) {
                throw new IllegalArgumentException("bypass reason must not be blank");
            }
            Set<String> normalized = new HashSet<>(ruleIds.size());
            for (String id : ruleIds) {
                if (id == null || id.isBlank()) {
                    throw new IllegalArgumentException("bypass ruleId must not be null or blank");
                }
                normalized.add(id.trim().toUpperCase(Locale.ROOT));
            }
            ruleIds = Set.copyOf(normalized);
        }

        /** Tells whether the given rule ID is suppressed by this scope. */
        public boolean suppresses(String ruleId) {
            return suppressAll || (ruleId != null && ruleIds.contains(ruleId.toUpperCase(Locale.ROOT)));
        }

        private Scope mergeWith(Scope outer) {
            if (outer == null) {
                return this;
            }
            if (this.suppressAll || outer.suppressAll) {
                return new Scope(true, Set.of(), this.reason);
            }
            Set<String> merged = new HashSet<>(outer.ruleIds.size() + this.ruleIds.size());
            merged.addAll(outer.ruleIds);
            merged.addAll(this.ruleIds);
            return new Scope(false, merged, this.reason);
        }
    }

    /** Returns the active bypass scope for the current thread, or {@code null} if none is active. */
    public static Scope current() {
        return CURRENT.get();
    }

    /** Runs {@code action} with all {@code sql-optz} checks bypassed on the current thread. */
    public static <T> T runUnchecked(String reason, Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        return withScope(new Scope(true, Set.of(), reason), action);
    }

    /** Runs {@code action} with all {@code sql-optz} checks bypassed on the current thread. */
    public static void runUnchecked(String reason, Runnable action) {
        Objects.requireNonNull(action, "action");
        withScope(new Scope(true, Set.of(), reason), () -> {
            action.run();
            return null;
        });
    }

    /** Runs {@code action} with only the specified rule IDs suppressed on the current thread. */
    public static <T> T suppressRules(Collection<String> ruleIds, String reason, Supplier<T> action) {
        Objects.requireNonNull(ruleIds, "ruleIds");
        Objects.requireNonNull(action, "action");
        if (ruleIds.isEmpty()) {
            throw new IllegalArgumentException("ruleIds must not be empty");
        }
        Set<String> normalized = new HashSet<>(ruleIds.size());
        for (String id : ruleIds) {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("bypass ruleId must not be null or blank");
            }
            normalized.add(id.trim().toUpperCase(Locale.ROOT));
        }
        return withScope(new Scope(false, normalized, reason), action);
    }

    /** Runs {@code action} with only the specified rule IDs suppressed on the current thread. */
    public static void suppressRules(Collection<String> ruleIds, String reason, Runnable action) {
        Objects.requireNonNull(action, "action");
        suppressRules(ruleIds, reason, () -> {
            action.run();
            return null;
        });
    }

    private static <T> T withScope(Scope next, Supplier<T> action) {
        Scope previous = CURRENT.get();
        CURRENT.set(next.mergeWith(previous));
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
