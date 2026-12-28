package io.github.wadiobao.sqloptz.spring;

import io.github.wadiobao.sqloptz.spring.annotation.SqlOptzBypass;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;

/**
 * Spring AOP aspect activating {@link io.github.wadiobao.sqloptz.api.SqlOptzBypass} scopes around
 * methods annotated with {@link SqlOptzBypass}.
 *
 * @since 0.2.0
 */
@Aspect
public final class SqlOptzBypassAspect {

    @Around("@annotation(bypass)")
    public Object aroundBypassedMethod(ProceedingJoinPoint pjp, SqlOptzBypass bypass) throws Throwable {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        String[] rules = bypass.rules();

        Object result;
        if (rules.length == 0) {
            result = io.github.wadiobao.sqloptz.api.SqlOptzBypass.runUnchecked(
                    bypass.reason(), () -> proceedCapturing(pjp, thrown));
        } else {
            result = io.github.wadiobao.sqloptz.api.SqlOptzBypass.suppressRules(
                    List.of(rules), bypass.reason(), () -> proceedCapturing(pjp, thrown));
        }

        if (thrown.get() != null) {
            throw thrown.get();
        }
        return result;
    }

    private static Object proceedCapturing(ProceedingJoinPoint pjp, AtomicReference<Throwable> thrown) {
        try {
            return pjp.proceed();
        } catch (Throwable t) {
            thrown.set(t);
            return null;
        }
    }
}
