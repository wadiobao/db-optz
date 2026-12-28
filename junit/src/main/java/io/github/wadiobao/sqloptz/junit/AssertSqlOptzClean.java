package io.github.wadiobao.sqloptz.junit;

import io.github.wadiobao.sqloptz.api.Severity;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Shift-left JUnit 5 annotation that asserts no disallowed {@code sql-optz} findings
 * ({@code GUARD_*}, {@code LINT_*}, {@code LINT_N_PLUS_ONE}, {@code EXPLAIN_*}) were emitted
 * during a test method or test class.
 *
 * <p>Works with both Spring Boot integration tests (automatically resolving a
 * {@link io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder} bean from the Spring
 * {@code ApplicationContext}) and plain JDBC tests (using
 * {@link io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder#setActive}).
 *
 * @since 0.3.0
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ExtendWith(SqlOptzCleanExtension.class)
public @interface AssertSqlOptzClean {

    /**
     * Minimum finding severity that fails the test (defaults to {@link Severity#WARN}, allowing
     * {@link Severity#INFO} findings unless explicitly listed in {@link #failOnRules()}).
     */
    Severity failAtOrAbove() default Severity.WARN;

    /**
     * Additional rule IDs that always fail the test regardless of {@link #failAtOrAbove()}
     * (for example {@code "LINT_SELECT_STAR"}).
     */
    String[] failOnRules() default {};

    /** Rule IDs to ignore for this test method or class. */
    String[] ignoreRules() default {};

    /**
     * When {@code false} (default), any {@code LINT_N_PLUS_ONE} finding fails the test even if
     * {@link #failAtOrAbove()} is set to {@link Severity#ERROR}.
     */
    boolean allowNPlusOne() default false;
}
