package io.github.wadiobao.sqloptz.engine;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.SqlRule;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Decides which {@link Mode} applies to a rule: a per-rule override if there is one, otherwise
 * the default.
 *
 * <p>Override keys are normalised to trimmed uppercase so configuration casing mismatches (for
 * example {@code guard_read_only} vs {@code GUARD_READ_ONLY}) never silently fail open.
 */
public final class ModeResolver {

    private final Mode defaultMode;
    private final Map<String, Mode> overrides;

    /**
     * Creates a resolver without checking that the overrides name real rules. Prefer
     * {@link #of(Mode, Map, RuleRegistry)} outside tests.
     *
     * @param defaultMode mode for rules without an override; never {@code null}
     * @param overrides   mode per rule identifier; never {@code null}
     */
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
     * Creates a resolver and verifies that every override refers to a registered rule.
     *
     * @throws IllegalArgumentException if an override names an unknown rule
     */
    public static ModeResolver of(Mode defaultMode, Map<String, Mode> overrides, RuleRegistry registry) {
        registry.requireKnown(overrides.keySet());
        return new ModeResolver(defaultMode, overrides);
    }

    /**
     * Returns the mode that applies to {@code rule}.
     *
     * @param rule the rule; never {@code null}
     * @return never {@code null}
     */
    public Mode modeOf(SqlRule rule) {
        if (overrides.isEmpty()) {
            return defaultMode;
        }
        String id = rule.id();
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

    /**
     * Returns an immutable view of statically configured per-rule mode overrides (uppercase keys).
     *
     * @return map of rule ID to mode; never {@code null}
     * @since 0.3.0
     */
    public Map<String, Mode> configuredOverrides() {
        return overrides;
    }
}
