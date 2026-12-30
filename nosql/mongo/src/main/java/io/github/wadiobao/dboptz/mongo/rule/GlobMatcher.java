package io.github.wadiobao.dboptz.mongo.rule;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Linear-time wildcard matcher ({@code *} and {@code ?}) avoiding regex compilation and ReDoS on
 * collection/field pattern lists. Supports pre-normalized pattern lists so hot-path checks avoid
 * repeated {@code trim()}/{@code toLowerCase()} allocations.
 */
final class GlobMatcher {

    private GlobMatcher() {
    }

    /** Pre-normalizes patterns once in rule constructors. */
    static List<String> normalizePatterns(Collection<String> rawPatterns) {
        if (rawPatterns == null || rawPatterns.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(rawPatterns.size());
        for (String p : rawPatterns) {
            if (p != null && !p.isBlank()) {
                out.add(p.trim().toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(out);
    }

    /** Matches {@code value} against pre-normalized lowercase patterns. */
    static boolean matchesNormalized(String value, List<String> normalizedPatterns) {
        if (value == null || value.isEmpty() || normalizedPatterns == null || normalizedPatterns.isEmpty()) {
            return false;
        }
        String normVal = value.toLowerCase(Locale.ROOT);
        for (int i = 0; i < normalizedPatterns.size(); i++) {
            if (globMatch(normVal, normalizedPatterns.get(i))) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesAny(String value, Collection<String> patterns) {
        if (value == null || value.isEmpty() || patterns == null || patterns.isEmpty()) {
            return false;
        }
        String normVal = value.toLowerCase(Locale.ROOT);
        for (String pattern : patterns) {
            if (pattern != null && !pattern.isBlank()
                    && globMatch(normVal, pattern.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    static boolean globMatch(String text, String pattern) {
        int ti = 0;
        int pi = 0;
        int starIdx = -1;
        int matchIdx = 0;
        while (ti < text.length()) {
            if (pi < pattern.length() && (pattern.charAt(pi) == '?' || pattern.charAt(pi) == text.charAt(ti))) {
                ti++;
                pi++;
            } else if (pi < pattern.length() && pattern.charAt(pi) == '*') {
                starIdx = pi++;
                matchIdx = ti;
            } else if (starIdx != -1) {
                pi = starIdx + 1;
                ti = ++matchIdx;
            } else {
                return false;
            }
        }
        while (pi < pattern.length() && pattern.charAt(pi) == '*') {
            pi++;
        }
        return pi == pattern.length();
    }
}
