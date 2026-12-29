package io.github.wadiobao.dboptz.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pure-JDK architectural boundary test enforcing that no public API surface in {@code sql-optz-core}
 * exposes third-party library types ({@code net.sf.jsqlparser.*}, {@code com.github.benmanes.caffeine.*},
 * {@code io.micrometer.*}, {@code org.springframework.*}, {@code org.postgresql.*}) or
 * {@code io.github.wadiobao.dboptz.sql.internal.*} types.
 */
class PublicApiBoundaryTest {

    private static final List<String> FORBIDDEN_PREFIXES = List.of(
            "net.sf.jsqlparser.",
            "com.github.benmanes.caffeine.",
            "io.micrometer.",
            "org.springframework.",
            "org.postgresql.",
            "com.mysql.",
            "oracle.",
            "com.microsoft.sqlserver.",
            "io.github.wadiobao.dboptz.sql.internal.");

    @Test
    void corePublicApiExposesOnlyJdkAndDbOptzPublicTypes() throws Exception {
        Path classesRoot = Path.of("target", "classes");
        assertThat(classesRoot).exists();

        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(classesRoot)) {
            List<Path> classFiles = walk
                    .filter(p -> p.toString().endsWith(".class"))
                    .toList();
            for (Path classFile : classFiles) {
                String className = classesRoot.relativize(classFile)
                        .toString()
                        .replace('\\', '.')
                        .replace('/', '.')
                        .replaceAll("\\.class$", "");
                if (!className.startsWith("io.github.wadiobao.dboptz.sql.")
                        || className.startsWith("io.github.wadiobao.dboptz.sql.internal.")
                        || className.endsWith(".package-info")) {
                    continue;
                }
                Class<?> clazz = Class.forName(className, false, getClass().getClassLoader());
                if (!Modifier.isPublic(clazz.getModifiers())) {
                    continue;
                }
                checkClassSurface(clazz, violations);
            }
        }
        assertThat(violations)
                .as("Public API boundary violations in db-optz-sql-core")
                .isEmpty();
    }

    private static void checkClassSurface(Class<?> clazz, List<String> violations) {
        checkType(clazz.getName() + " superclass", clazz.getGenericSuperclass(), violations);
        for (Type iface : clazz.getGenericInterfaces()) {
            checkType(clazz.getName() + " interface", iface, violations);
        }
        for (Field f : clazz.getDeclaredFields()) {
            if (Modifier.isPublic(f.getModifiers())) {
                checkType(clazz.getName() + "#" + f.getName(), f.getGenericType(), violations);
            }
        }
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            if (Modifier.isPublic(c.getModifiers())) {
                for (Type param : c.getGenericParameterTypes()) {
                    checkType(clazz.getName() + "<init>", param, violations);
                }
            }
        }
        for (Method m : clazz.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                checkType(clazz.getName() + "#" + m.getName() + " return", m.getGenericReturnType(), violations);
                for (Type param : m.getGenericParameterTypes()) {
                    checkType(clazz.getName() + "#" + m.getName() + " param", param, violations);
                }
            }
        }
    }

    private static void checkType(String location, Type type, List<String> violations) {
        if (type == null) {
            return;
        }
        if (type instanceof Class<?> c) {
            String name = c.isArray() ? c.getComponentType().getName() : c.getName();
            for (String prefix : FORBIDDEN_PREFIXES) {
                if (name.startsWith(prefix)) {
                    violations.add(location + " leaks forbidden type: " + name);
                }
            }
        } else if (type instanceof ParameterizedType pt) {
            checkType(location, pt.getRawType(), violations);
            for (Type arg : pt.getActualTypeArguments()) {
                checkType(location, arg, violations);
            }
        }
    }
}
