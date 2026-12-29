package io.github.wadiobao.dboptz.kernel.api.metadata;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Linear-time, ReDoS-free parser for {@code @dboptz:<tag>} (and backward-compatible
 * {@code @sqloptz:<tag>}) semantic annotations embedded in database schema comments (PostgreSQL
 * {@code COMMENT ON}, MySQL {@code TABLE_COMMENT}/{@code COLUMN_COMMENT}, SQL Server
 * {@code MS_Description}, Oracle {@code COMMENT ON}).
 *
 * <h2>Supported syntax</h2>
 * <ul>
 *   <li>{@code @dboptz:append-only} / {@code @sqloptz:append-only}</li>
 *   <li>{@code @dboptz:tenant-scoped(org_id)} / {@code @sqloptz:tenant-scoped(org_id)}</li>
 *   <li>{@code @dboptz:pii}, {@code @dboptz:phi}, {@code @dboptz:global}</li>
 * </ul>
 *
 * @since 0.4.0
 */
public final class SemanticTagParser {

    /** Canonical prefix marking semantic tags inside free-form schema comments. */
    public static final String PREFIX = "@dboptz:";

    /** Legacy v0.4.0 prefix supported seamlessly so existing DB comments need no migration. */
    public static final String LEGACY_PREFIX = "@sqloptz:";

    private static final int MAX_COMMENT_LENGTH = 16_384;
    private static final int MAX_TAG_LENGTH = 64;
    private static final int MAX_ARG_LENGTH = 128;

    private SemanticTagParser() {
    }

    /**
     * Extracts all {@code @dboptz:*} and legacy {@code @sqloptz:*} semantic tags from a raw schema
     * comment string.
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
        int len = lower.length();
        int searchFrom = 0;

        Map<String, String> tags = null;
        while (searchFrom < len) {
            int nextDb = lower.indexOf(PREFIX, searchFrom);
            int nextSql = lower.indexOf(LEGACY_PREFIX, searchFrom);
            int pos;
            int prefixLen;
            if (nextDb < 0 && nextSql < 0) {
                break;
            } else if (nextDb >= 0 && (nextSql < 0 || nextDb <= nextSql)) {
                pos = nextDb;
                prefixLen = PREFIX.length();
            } else {
                pos = nextSql;
                prefixLen = LEGACY_PREFIX.length();
            }

            int tagStart = pos + prefixLen;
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
                if (tags == null) {
                    tags = new LinkedHashMap<>();
                }
                tags.put(tagName, arg);
            }
            searchFrom = Math.max(tagStart, i);
        }
        return tags == null ? Map.of() : Map.copyOf(tags);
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
                    || c == '_' || c == '-' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
