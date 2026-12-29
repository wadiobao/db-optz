package io.github.wadiobao.dboptz.kernel.engine;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Decides which {@link Mode} applies to any {@link OptzRule} (SQL or NoSQL): a per-rule override
 * if configured, otherwise the default mode.
 *
 * <p>Override keys are normalised to trimmed uppercase so configuration casing mismatches never
 * silently fail open.
 */
public final class ModeResolver {

    private final Mode defaultMode;
    private final Map<String, Mode> overrides;

    /** Creates a resolver mapping per-rule overrides with a global default fallback. */
    public ModeResolver(Mode defaultMode, Map<String, Mode> overrides) {
        this.defaultMode = Objects.requireNonNull(defaultMode, "defaultMode");
        Objects.requireNonNull(overrides, "overrides");
        Map<String, Mode> normalized = new HashMap<>(overrides.size());
        for (Map.Entry<String, Mode> entry : overrides.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                normalized.put(entry.getKey().trim().toUpperCase(Locale.ROOT), entry.getValue());
            }
        }
        this.overrides = Map.copyOf(normalized);
    }

    /**
     * Creates a validated {@link ModeResolver}, failing fast at startup if any override key refers
     * to a rule identifier not in {@code knownRuleIds}.
     *
     * @param defaultMode  fallback mode when no override exists
     * @param overrides    per-rule mode overrides
     * @param knownRuleIds valid rule identifiers registered in the engine
     * @return validated resolver
     * @throws IllegalArgumentException if any override key is unknown
     */
    public static ModeResolver of(
            Mode defaultMode,
            Map<String, Mode> overrides,
            java.util.Set<String> knownRuleIds) {
        Objects.requireNonNull(defaultMode, "defaultMode");
        Objects.requireNonNull(overrides, "overrides");
        Objects.requireNonNull(knownRuleIds, "knownRuleIds");
        java.util.Set<String> unknown = new java.util.TreeSet<>();
        for (String key : overrides.keySet()) {
            if (key != null) {
                String norm = key.trim().toUpperCase(Locale.ROOT);
                if (!knownRuleIds.contains(norm)) {
                    unknown.add(norm);
                }
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(
                    "Unknown rule id(s) in configuration: " + unknown
                            + ". Known rules: " + new java.util.TreeSet<>(knownRuleIds));
        }
        return new ModeResolver(defaultMode, overrides);
    }

    /** Returns the mode that applies to {@code rule}. */
    public Mode modeOf(OptzRule rule) {
        return modeOfId(rule.id());
    }

    /** Returns the mode that applies to a rule identifier string. */
    public Mode modeOfId(String id) {
        if (overrides.isEmpty() || id == null) {
            return defaultMode;
        }
        Mode m = overrides.get(id);
        if (m != null) {
            return m;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return overrides.getOrDefault(id.toUpperCase(Locale.ROOT), defaultMode);
            }
        }
        return defaultMode;
    }

    /** Returns the default mode fallback. */
    public Mode defaultMode() {
        return defaultMode;
    }

    /** Returns an immutable view of statically configured per-rule mode overrides (uppercase keys). */
    public Map<String, Mode> configuredOverrides() {
        return overrides;
    }
}
