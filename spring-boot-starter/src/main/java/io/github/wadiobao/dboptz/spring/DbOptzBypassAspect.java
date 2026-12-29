package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.spring.annotation.DbOptzBypass;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;

/**
 * Spring AOP aspect activating {@link OptzBypass} scopes around methods annotated with
 * {@link DbOptzBypass}.
 *
 * @since 0.2.0
 */
@Aspect
public final class DbOptzBypassAspect {

    @Around("@annotation(bypass)")
    public Object aroundBypassedMethod(ProceedingJoinPoint pjp, DbOptzBypass bypass) throws Throwable {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        String[] rules = bypass.rules();

        Object result;
        if (rules.length == 0) {
            result = OptzBypass.runUnchecked(bypass.reason(), () -> proceedCapturing(pjp, thrown));
        } else {
            result = OptzBypass.suppressRules(List.of(rules), bypass.reason(), () -> proceedCapturing(pjp, thrown));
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
