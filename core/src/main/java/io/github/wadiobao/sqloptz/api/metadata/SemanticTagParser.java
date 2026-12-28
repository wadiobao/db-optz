package io.github.wadiobao.sqloptz.api.metadata;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Linear-time, ReDoS-free parser for {@code @sqloptz:<tag>} and {@code @sqloptz:<tag>(<arg>)}
 * semantic annotations embedded in database table/column comments (such as PostgreSQL
 * {@code COMMENT ON TABLE / COLUMN} via {@code pg_description}).
 *
 * <h2>Supported syntax</h2>
 * <ul>
 *   <li>{@code @sqloptz:append-only} → key {@code "append-only"}, value {@code ""}</li>
 *   <li>{@code @sqloptz:tenant-scoped(org_id)} → key {@code "tenant-scoped"}, value {@code "org_id"}</li>
 *   <li>{@code @sqloptz:pii}, {@code @sqloptz:phi}, {@code @sqloptz:soft-delete-only},
 *       {@code @sqloptz:inventory}, {@code @sqloptz:global}</li>
 * </ul>
 *
 * @since 0.4.0
 */
public final class SemanticTagParser {

    /** Prefix marking semantic tags inside free-form schema comments. */
    public static final String PREFIX = "@sqloptz:";

    private static final int MAX_COMMENT_LENGTH = 4_096;
    private static final int MAX_TAG_LENGTH = 64;
    private static final int MAX_ARG_LENGTH = 128;

    private SemanticTagParser() {
    }

    /**
     * Extracts all {@code @sqloptz:*} semantic tags from a raw schema comment string.
     *
     * <p>Tag names and optional arguments are normalised to lowercase. Malformed tags are skipped
     * safely without throwing.
     *
     * @param comment raw table or column comment; may be {@code null} or blank
     * @return immutable map of {@code tagName -> optionalArg} (empty string when no argument)
     */
    public static Map<String, String> parse(String comment) {
        if (comment == null || comment.isBlank()) {
            return Map.of();
        }
        String text = comment.length() > MAX_COMMENT_LENGTH
                ? comment.substring(0, MAX_COMMENT_LENGTH)
                : comment;
        String lower = text.toLowerCase(Locale.ROOT);
        int pos = lower.indexOf(PREFIX);
        if (pos < 0) {
            return Map.of();
        }

        Map<String, String> tags = new LinkedHashMap<>();
        int len = lower.length();
        while (pos >= 0 && pos < len) {
            int tagStart = pos + PREFIX.length();
            int i = tagStart;
            while (i < len && isTagChar(lower.charAt(i)) && (i - tagStart) < MAX_TAG_LENGTH) {
                i++;
            }
            if (i > tagStart) {
                String tagName = lower.substring(tagStart, i);
                String arg = "";
                if (i < len && lower.charAt(i) == '(') {
                    int close = lower.indexOf(')', i + 1);
                    if (close > i + 1 && (close - i - 1) <= MAX_ARG_LENGTH) {
                        String rawArg = lower.substring(i + 1, close).trim();
                        if (isSafeArg(rawArg)) {
                            arg = rawArg;
                        }
                        i = close + 1;
                    }
                }
                tags.put(tagName, arg);
            }
            pos = lower.indexOf(PREFIX, Math.max(tagStart, i));
        }
        return tags.isEmpty() ? Map.of() : Map.copyOf(tags);
    }

    private static boolean isTagChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    private static boolean isSafeArg(String arg) {
        if (arg.isEmpty()) {
            return false;
        }
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.' || c == ',' || c == ' ';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
