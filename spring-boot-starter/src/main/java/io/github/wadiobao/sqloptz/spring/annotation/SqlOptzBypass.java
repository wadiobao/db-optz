package io.github.wadiobao.sqloptz.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a method-level escape hatch bypassing {@code sql-optz} rules for trusted Spring-managed
 * methods (requires {@code spring-boot-starter-aop} on the classpath).
 *
 * <p>Every invocation emits an {@code ENGINE_BYPASS} finding with the mandatory {@link #reason()}
 * so audit logs maintain full traceability.
 *
 * @since 0.2.0
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface SqlOptzBypass {

    /**
     * Mandatory justification recorded in {@code ENGINE_BYPASS} findings and audit logs
     * (for example {@code "JIRA-421: pg_stat maintenance query"}).
     */
    String reason();

    /**
     * Specific rule IDs to suppress (for example {@code {"GUARD_READ_ONLY"}}). When empty,
     * bypasses all rules and fail-closed checks for the duration of the annotated method.
     */
    String[] rules() default {};
}
