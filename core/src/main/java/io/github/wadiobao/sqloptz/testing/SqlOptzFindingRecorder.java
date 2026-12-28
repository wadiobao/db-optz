package io.github.wadiobao.sqloptz.testing;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Thread-safe, bounded {@link SqlGuardListener} that records {@code sql-optz} findings during
 * automated tests and asserts that no disallowed guard, lint, N+1, or explain findings were
 * emitted.
 *
 * <p>Uses a bounded {@link ConcurrentLinkedQueue} (capped at {@value #MAX_RECORDED_FINDINGS}) for
 * O(1) lock-free appends and OOM protection, and exposes a try-with-resources
 * {@link #bind(SqlOptzFindingRecorder)} scope to prevent {@link ThreadLocal} leaks across tests.
 *
 * @since 0.3.0
 */
public final class SqlOptzFindingRecorder implements SqlGuardListener {

    /** Maximum number of findings buffered before additional findings are dropped safely. */
    public static final int MAX_RECORDED_FINDINGS = 10_000;

    private static final ThreadLocal<SqlOptzFindingRecorder> ACTIVE = new ThreadLocal<>();

    private final ConcurrentLinkedQueue<Finding> findings = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger(0);

    /**
     * Binds {@code recorder} to the current thread and returns an {@link AutoCloseable} handle
     * that restores the previous binding on close.
     */
    public static Binding bind(SqlOptzFindingRecorder recorder) {
        SqlOptzFindingRecorder previous = ACTIVE.get();
        setActive(recorder);
        return () -> setActive(previous);
    }

    /** Auto-closeable thread binding returned by {@link #bind(SqlOptzFindingRecorder)}. */
    @FunctionalInterface
    public interface Binding extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Registers {@code recorder} as the active thread-local recorder (used by plain JDBC JUnit 5
     * tests when no Spring {@code ApplicationContext} is present).
     */
    public static void setActive(SqlOptzFindingRecorder recorder) {
        if (recorder == null) {
            ACTIVE.remove();
        } else {
            ACTIVE.set(recorder);
        }
    }

    /** Returns the active thread-local recorder, or {@code null} if none is bound. */
    public static SqlOptzFindingRecorder active() {
        return ACTIVE.get();
    }

    @Override
    public void onFinding(Finding finding) {
        if (finding == null) {
            return;
        }
        if (size.get() >= MAX_RECORDED_FINDINGS) {
            return;
        }
        if (size.incrementAndGet() <= MAX_RECORDED_FINDINGS) {
            findings.add(finding);
        } else {
            size.decrementAndGet();
        }
    }

    /** Clears all findings captured so far. */
    public void clear() {
        findings.clear();
        size.set(0);
    }

    /** Returns an immutable snapshot of all captured findings. */
    public List<Finding> findings() {
        return List.copyOf(findings);
    }

    /**
     * Verifies that no captured finding violates the given policy and throws an
     * {@link AssertionError} with a detailed summary if any violation is found.
     *
     * @param failAtOrAboveSeverity minimum severity that fails the assertion; never {@code null}
     * @param failOnRules           additional rule IDs that always fail regardless of severity
     * @param ignoreRules           rule IDs to ignore (for example {@code LINT_SELECT_STAR})
     * @param allowNPlusOne         if {@code false}, {@code LINT_N_PLUS_ONE} fails even if below severity
     */
    public void assertClean(
            Severity failAtOrAboveSeverity,
            Set<String> failOnRules,
            Set<String> ignoreRules,
            boolean allowNPlusOne) {
        Objects.requireNonNull(failAtOrAboveSeverity, "failAtOrAboveSeverity");
        Set<String> failSet = failOnRules == null ? Set.of()
                : failOnRules.stream().map(r -> r.toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        Set<String> ignoreSet = ignoreRules == null ? Set.of()
                : ignoreRules.stream().map(r -> r.toUpperCase(Locale.ROOT)).collect(Collectors.toSet());

        List<Finding> violations = new ArrayList<>();
        for (Finding f : findings) {
            String ruleId = f.ruleId().toUpperCase(Locale.ROOT);
            if (ignoreSet.contains(ruleId)) {
                continue;
            }
            boolean matchesSeverity = f.severity().isAtLeast(failAtOrAboveSeverity);
            boolean matchesExplicit = failSet.contains(ruleId);
            boolean matchesNPlusOne = !allowNPlusOne && "LINT_N_PLUS_ONE".equals(ruleId);
            if (matchesSeverity || matchesExplicit || matchesNPlusOne) {
                violations.add(f);
            }
        }
        if (!violations.isEmpty()) {
            throw new AssertionError(formatViolations(violations));
        }
    }

    private static String formatViolations(List<Finding> violations) {
        Map<String, List<Finding>> grouped = new LinkedHashMap<>();
        for (Finding f : violations) {
            grouped.computeIfAbsent(f.ruleId() + ":" + f.fingerprint(), k -> new ArrayList<>()).add(f);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("sql-optz detected ").append(violations.size())
                .append(" disallowed SQL finding(s) during test execution:\n");
        for (List<Finding> group : grouped.values()) {
            Finding first = group.get(0);
            sb.append("  - [").append(first.severity()).append("] ").append(first.ruleId())
                    .append(" (count=").append(group.size())
                    .append(", stmt=").append(first.fingerprint()).append("): ")
                    .append(first.message());
            if (first.suggestion() != null && !first.suggestion().isBlank()) {
                sb.append("\n      Suggestion: ").append(first.suggestion());
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
