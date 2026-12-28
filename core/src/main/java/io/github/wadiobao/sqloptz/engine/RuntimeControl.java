package io.github.wadiobao.sqloptz.engine;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.SqlRule;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free runtime kill-switch and live mode override controller for {@link RuleEngine}.
 *
 * <p>Allows operators (for example via Spring Boot Actuator {@code /actuator/sqloptz}) to
 * immediately disable enforcement, switch to {@code dryRun}, or downgrade a single noisy rule to
 * {@link Mode#OBSERVE} without restarting the JVM.
 *
 * <p>Instances are thread-safe and optimised for the hot path ({@link AtomicBoolean} reads and
 * zero-allocation empty-map fast paths).
 *
 * @since 0.2.0
 */
public final class RuntimeControl {

    /** Hard cap on distinct runtime mode overrides to prevent unbounded heap growth. */
    public static final int MAX_MODE_OVERRIDES = 256;

    private final AtomicBoolean enabled;
    private final AtomicBoolean dryRun;
    private final ConcurrentHashMap<String, Mode> modeOverrides = new ConcurrentHashMap<>();

    /**
     * Creates a runtime controller with initial {@code enabled} and {@code dryRun} flags.
     *
     * @param enabled initial enabled state
     * @param dryRun  initial dry-run state
     */
    public RuntimeControl(boolean enabled, boolean dryRun) {
        this.enabled = new AtomicBoolean(enabled);
        this.dryRun = new AtomicBoolean(dryRun);
    }

    /** Creates an enabled controller with the given {@code dryRun} flag. */
    public static RuntimeControl defaultControl(boolean dryRun) {
        return new RuntimeControl(true, dryRun);
    }

    /** Returns {@code true} if {@code sql-optz} evaluation is active. */
    public boolean isEnabled() {
        return enabled.get();
    }

    /**
     * Sets the global kill-switch. When {@code false}, {@link RuleEngine} bypasses all checks
     * immediately without restarting the application.
     */
    public void setEnabled(boolean enabled) {
        this.enabled.set(enabled);
    }

    /** Returns {@code true} if blocking decisions are downgraded to dry-run notices. */
    public boolean isDryRun() {
        return dryRun.get();
    }

    /** Updates the live {@code dryRun} flag. */
    public void setDryRun(boolean dryRun) {
        this.dryRun.set(dryRun);
    }

    /**
     * Overrides the {@link Mode} of a single rule at runtime, or clears the override when
     * {@code mode} is {@code null}.
     *
     * @param ruleId rule identifier; never {@code null} or blank
     * @param mode   override mode, or {@code null} to restore configured mode
     * @throws IllegalStateException if adding a new override exceeds {@link #MAX_MODE_OVERRIDES}
     */
    public void overrideRuleMode(String ruleId, Mode mode) {
        Objects.requireNonNull(ruleId, "ruleId");
        String key = ruleId.trim().toUpperCase(Locale.ROOT);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("ruleId must not be blank");
        }
        if (mode == null) {
            modeOverrides.remove(key);
        } else {
            if (!modeOverrides.containsKey(key) && modeOverrides.size() >= MAX_MODE_OVERRIDES) {
                throw new IllegalStateException(
                        "runtime mode override limit reached (" + MAX_MODE_OVERRIDES + ")");
            }
            modeOverrides.put(key, mode);
        }
    }

    /** Clears all runtime per-rule mode overrides. */
    public void clearModeOverrides() {
        modeOverrides.clear();
    }

    /** Returns {@code true} if any per-rule runtime override is currently active. */
    public boolean hasOverrides() {
        return !modeOverrides.isEmpty();
    }

    /**
     * Zero-allocation lookup of a runtime override by already-normalised uppercase rule ID.
     *
     * @param normalizedUpperRuleId uppercase rule identifier
     * @return active runtime override, or {@code null}
     * @since 0.3.0
     */
    public Mode overrideFor(String normalizedUpperRuleId) {
        if (modeOverrides.isEmpty()) {
            return null;
        }
        return modeOverrides.get(normalizedUpperRuleId);
    }

    /** Returns an immutable snapshot of active runtime per-rule mode overrides (for inspection UIs). */
    public Map<String, Mode> modeOverrides() {
        if (modeOverrides.isEmpty()) {
            return Map.of();
        }
        return Map.copyOf(modeOverrides);
    }

    /**
     * Resolves the effective mode of {@code rule}, preferring any runtime override over the
     * statically configured {@link ModeResolver}.
     */
    public Mode effectiveMode(SqlRule rule, ModeResolver baseResolver) {
        if (modeOverrides.isEmpty()) {
            return baseResolver.modeOf(rule);
        }
        String id = rule.id();
        Mode override = modeOverrides.get(id);
        if (override == null && hasLowerAscii(id)) {
            override = modeOverrides.get(id.toUpperCase(Locale.ROOT));
        }
        return override != null ? override : baseResolver.modeOf(rule);
    }

    private static boolean hasLowerAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return true;
            }
        }
        return false;
    }
}
