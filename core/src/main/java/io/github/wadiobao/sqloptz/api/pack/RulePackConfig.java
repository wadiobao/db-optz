package io.github.wadiobao.sqloptz.api.pack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-JDK typed configuration view passed to {@link RulePack#createRules(RulePackConfig)}.
 *
 * <p>Normalises keys so both kebab-case ({@code tenant-column}) and camelCase
 * ({@code tenantColumn}) or snake_case ({@code tenant_column}) keys resolve identically regardless
 * of whether configuration comes from Spring Boot YAML, HOCON, JSON, or plain Java maps.
 *
 * @since 0.4.0
 */
public final class RulePackConfig {

    /** Empty configuration with no keys set. */
    public static final RulePackConfig EMPTY = new RulePackConfig(Map.of());

    private final Map<String, Object> normalizedValues;

    /**
     * Creates a pack configuration view from raw key-value entries.
     *
     * @param raw raw properties map; {@code null} treated as empty
     */
    public RulePackConfig(Map<String, ?> raw) {
        if (raw == null || raw.isEmpty()) {
            this.normalizedValues = Map.of();
        } else {
            Map<String, Object> copy = new LinkedHashMap<>(raw.size());
            for (Map.Entry<String, ?> entry : raw.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    copy.put(normalizeKey(entry.getKey()), entry.getValue());
                }
            }
            this.normalizedValues = Collections.unmodifiableMap(copy);
        }
    }

    /** Returns {@code true} if no properties were supplied for this pack. */
    public boolean isEmpty() {
        return normalizedValues.isEmpty();
    }

    /** Tells whether {@code key} (ignoring case, hyphens, and underscores) is present. */
    public boolean containsKey(String key) {
        return key != null && normalizedValues.containsKey(normalizeKey(key));
    }

    /**
     * Returns the boolean value for {@code key}, or {@code defaultValue} when absent.
     *
     * <p>Strictly requires {@code "true"} or {@code "false"} (case-insensitive) for string values
     * so typos such as {@code "yes"}, {@code "1"}, or {@code "ture"} fail fast at startup instead
     * of silently resolving to {@code false} (fail-open).
     *
     * @throws IllegalArgumentException if a non-boolean value is configured
     */
    public boolean getBoolean(String key, boolean defaultValue) {
        Object val = lookup(key);
        if (val == null) {
            return defaultValue;
        }
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) {
                return defaultValue;
            }
            if ("true".equalsIgnoreCase(trimmed)) {
                return true;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return false;
            }
        }
        throw new IllegalArgumentException(
                "Invalid boolean value for sql-optz pack property '" + key + "': expected true or false");
    }

    /** Returns the integer value for {@code key}, or {@code defaultValue} when absent/unparseable. */
    public int getInt(String key, int defaultValue) {
        Object val = lookup(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /** Returns the long value for {@code key}, or {@code defaultValue} when absent/unparseable. */
    public long getLong(String key, long defaultValue) {
        Object val = lookup(key);
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /** Returns the trimmed string value for {@code key}, or {@code defaultValue} when absent/blank. */
    public String getString(String key, String defaultValue) {
        Object val = lookup(key);
        if (val == null) {
            return defaultValue;
        }
        String str = val.toString().trim();
        return str.isEmpty() ? defaultValue : str;
    }

    /**
     * Returns a list of trimmed non-blank strings for {@code key}. Accepts {@link Collection},
     * Spring indexed {@link Map} bindings (e.g. {@code {0=a, 1=b}}), or comma-separated strings.
     *
     * @param key property name
     * @return immutable list of strings; never {@code null}
     */
    public List<String> getStringList(String key) {
        Object val = lookup(key);
        if (val == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (val instanceof Collection<?> coll) {
            for (Object item : coll) {
                addIfNonBlank(out, item);
            }
        } else if (val instanceof Map<?, ?> map) {
            // Spring Boot binds YAML lists inside Map<String, Object> as LinkedHashMap("0" -> ..., "1" -> ...)
            for (Object item : map.values()) {
                addIfNonBlank(out, item);
            }
        } else if (val instanceof String s) {
            for (String part : s.split(",")) {
                addIfNonBlank(out, part);
            }
        } else {
            addIfNonBlank(out, val);
        }
        return List.copyOf(out);
    }

    private Object lookup(String key) {
        Objects.requireNonNull(key, "key");
        return normalizedValues.get(normalizeKey(key));
    }

    private static void addIfNonBlank(List<String> target, Object item) {
        if (item == null) {
            return;
        }
        String s = item.toString().trim();
        if (!s.isEmpty()) {
            target.add(s);
        }
    }

    /** Strips hyphens and underscores and lowercases so kebab-case and camelCase always match. */
    static String normalizeKey(String key) {
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c != '-' && c != '_' && c != ' ') {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }
}
