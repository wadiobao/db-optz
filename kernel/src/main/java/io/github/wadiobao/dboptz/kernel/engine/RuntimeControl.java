package io.github.wadiobao.dboptz.kernel.engine;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free runtime kill-switch and live mode override controller shared across all {@code db-optz}
 * database adapters (SQL and NoSQL).
 *
 * @since 0.2.0
 */
public final class RuntimeControl {

    /** Hard cap on distinct runtime mode overrides to prevent unbounded heap growth. */
    public static final int MAX_MODE_OVERRIDES = 256;

    private final AtomicBoolean enabled;
    private final AtomicBoolean dryRun;
    private final ConcurrentHashMap<String, Mode> modeOverrides = new ConcurrentHashMap<>();
    private final Object overrideWriteLock = new Object();
    private final AtomicLong configEpoch = new AtomicLong(0L);
    private volatile boolean hasOverrides;

    public RuntimeControl(boolean enabled, boolean dryRun) {
        this.enabled = new AtomicBoolean(enabled);
        this.dryRun = new AtomicBoolean(dryRun);
    }

    /** Creates an enabled controller with the given {@code dryRun} flag. */
    public static RuntimeControl defaultControl(boolean dryRun) {
        return new RuntimeControl(true, dryRun);
    }

    /**
     * Monotonically increasing counter bumped on every live control mutation (kill-switch,
     * dry-run, or mode override), enabling cheap validity checks on cached proxy decisions.
     *
     * @since 0.5.0
     */
    public long configEpoch() {
        return configEpoch.get();
    }

    /** Returns {@code true} if evaluation is active. */
    public boolean isEnabled() {
        return enabled.get();
    }

    /** Sets the global kill-switch without restarting the JVM. */
    public void setEnabled(boolean enabled) {
        this.enabled.set(enabled);
        this.configEpoch.incrementAndGet();
    }

    /** Returns {@code true} if blocking decisions are downgraded to dry-run notices. */
    public boolean isDryRun() {
        return dryRun.get();
    }

    /** Updates the live {@code dryRun} flag. */
    public void setDryRun(boolean dryRun) {
        this.dryRun.set(dryRun);
        this.configEpoch.incrementAndGet();
    }

    /** Overrides the {@link Mode} of a single rule at runtime, or clears it when {@code mode == null}. */
    public void overrideRuleMode(String ruleId, Mode mode) {
        Objects.requireNonNull(ruleId, "ruleId");
        String key = ruleId.trim().toUpperCase(Locale.ROOT);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("ruleId must not be blank");
        }
        synchronized (overrideWriteLock) {
            if (mode == null) {
                modeOverrides.remove(key);
                hasOverrides = !modeOverrides.isEmpty();
            } else {
                if (!modeOverrides.containsKey(key) && modeOverrides.size() >= MAX_MODE_OVERRIDES) {
                    throw new IllegalStateException(
                            "runtime mode override limit reached (" + MAX_MODE_OVERRIDES + ")");
                }
                modeOverrides.put(key, mode);
                hasOverrides = true;
            }
            configEpoch.incrementAndGet();
        }
    }

    /** Clears all runtime per-rule mode overrides. */
    public void clearModeOverrides() {
        synchronized (overrideWriteLock) {
            modeOverrides.clear();
            hasOverrides = false;
            configEpoch.incrementAndGet();
        }
    }

    /** Returns {@code true} if any per-rule runtime override is currently active. */
    public boolean hasOverrides() {
        return hasOverrides;
    }

    /** Zero-allocation lookup of a runtime override by already-normalised uppercase rule ID. */
    public Mode overrideFor(String normalizedUpperRuleId) {
        if (!hasOverrides) {
            return null;
        }
        return modeOverrides.get(normalizedUpperRuleId);
    }

    /** Returns an immutable snapshot of active runtime per-rule mode overrides. */
    public Map<String, Mode> modeOverrides() {
        if (!hasOverrides) {
            return Map.of();
        }
        return Map.copyOf(modeOverrides);
    }

    /** Resolves the effective mode of {@code rule}, preferring runtime overrides over static config. */
    public Mode effectiveMode(OptzRule rule, ModeResolver baseResolver) {
        if (!hasOverrides) {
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
