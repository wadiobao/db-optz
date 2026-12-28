package io.github.wadiobao.sqloptz.junit;

import io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.BeforeTestExecutionCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;

/**
 * JUnit 5 extension backing {@link AssertSqlOptzClean}.
 *
 * <p>Uses {@link BeforeTestExecutionCallback} and {@link AfterTestExecutionCallback} so test
 * fixture seeding in {@code @BeforeEach} and cleanup in {@code @AfterEach} are excluded from the
 * test assertion window. Prefers a Spring {@code ApplicationContext}'s
 * {@link SqlOptzFindingRecorder} bean when the test class uses {@code SpringExtension}, preventing
 * any leaked {@link ThreadLocal} binding from causing silent false passes.
 *
 * @since 0.3.0
 */
public final class SqlOptzCleanExtension implements BeforeTestExecutionCallback, AfterTestExecutionCallback {

    private static final String SPRING_EXTENSION_CLASS =
            "org.springframework.test.context.junit.jupiter.SpringExtension";

    @Override
    public void beforeTestExecution(ExtensionContext context) {
        SqlOptzFindingRecorder recorder = resolveRecorder(context);
        if (recorder != null) {
            recorder.clear();
        }
    }

    @Override
    public void afterTestExecution(ExtensionContext context) {
        if (context.getExecutionException().isPresent()) {
            return;
        }
        Optional<AssertSqlOptzClean> annOpt = findAnnotation(context);
        if (annOpt.isEmpty()) {
            return;
        }
        SqlOptzFindingRecorder recorder = resolveRecorder(context);
        if (recorder == null) {
            throw new IllegalStateException(
                    "@AssertSqlOptzClean requires a SqlOptzFindingRecorder bean in the Spring "
                            + "ApplicationContext (enable sql-optz.testing.record-findings=true) "
                            + "or registered via SqlOptzFindingRecorder.bind(...)");
        }
        AssertSqlOptzClean ann = annOpt.get();
        recorder.assertClean(
                ann.failAtOrAbove(),
                Set.of(ann.failOnRules()),
                Set.of(ann.ignoreRules()),
                ann.allowNPlusOne());
    }

    private static Optional<AssertSqlOptzClean> findAnnotation(ExtensionContext context) {
        Optional<AssertSqlOptzClean> onMethod = context.getTestMethod()
                .flatMap(m -> AnnotationSupport.findAnnotation(m, AssertSqlOptzClean.class));
        if (onMethod.isPresent()) {
            return onMethod;
        }
        return context.getTestClass()
                .flatMap(c -> AnnotationSupport.findAnnotation(c, AssertSqlOptzClean.class));
    }

    private static SqlOptzFindingRecorder resolveRecorder(ExtensionContext context) {
        // Prefer Spring ApplicationContext when the test uses SpringExtension so a leaked
        // ThreadLocal from a prior plain-JDBC test cannot silently hijack @SpringBootTest assertions.
        if (usesSpringExtension(context)) {
            SqlOptzFindingRecorder springRecorder = tryResolveFromSpringContext(context);
            if (springRecorder != null) {
                return springRecorder;
            }
        }
        return SqlOptzFindingRecorder.active();
    }

    private static boolean usesSpringExtension(ExtensionContext context) {
        return context.getTestClass()
                .map(cls -> AnnotationSupport.findRepeatableAnnotations(cls, ExtendWith.class).stream()
                        .anyMatch(ew -> {
                            for (Class<?> ext : ew.value()) {
                                if (SPRING_EXTENSION_CLASS.equals(ext.getName())) {
                                    return true;
                                }
                            }
                            return false;
                        }))
                .orElse(false);
    }

    private static SqlOptzFindingRecorder tryResolveFromSpringContext(ExtensionContext context) {
        try {
            Class<?> springExt = Class.forName(
                    SPRING_EXTENSION_CLASS, false, SqlOptzCleanExtension.class.getClassLoader());
            Method getCtx = springExt.getMethod("getApplicationContext", ExtensionContext.class);
            Object appCtx = getCtx.invoke(null, context);
            if (appCtx == null) {
                return null;
            }
            Method getBean = appCtx.getClass().getMethod("getBean", Class.class);
            Object bean = getBean.invoke(appCtx, SqlOptzFindingRecorder.class);
            return bean instanceof SqlOptzFindingRecorder recorder ? recorder : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
