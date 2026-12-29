package io.github.wadiobao.dboptz.sql.api.pack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * Pure-JDK {@link ServiceLoader} discovery utility for {@link RulePack} implementations.
 *
 * <p>Allows plain Java, Quarkus, Micronaut, and Spring Boot applications to discover all
 * domain rule packs present on the classpath without hard-coding pack dependencies in
 * {@code sql-optz-core} or {@code sql-optz-spring-boot-starter}.
 *
 * @since 0.4.0
 */
public final class RulePackLoader {

    private RulePackLoader() {
    }

    /**
     * Discovers all {@link RulePack} providers registered via {@code META-INF/services} on the
     * current thread context class loader, deduplicated by {@link RulePack#id()} and sorted
     * deterministically by ID.
     *
     * @return immutable list of discovered rule packs
     */
    public static List<RulePack> discover() {
        return discover(Thread.currentThread().getContextClassLoader());
    }

    /**
     * Discovers all {@link RulePack} providers using the given class loader.
     *
     * @param classLoader class loader to scan; falls back to {@link RulePack}'s class loader if {@code null}
     * @return immutable list of discovered rule packs
     */
    public static List<RulePack> discover(ClassLoader classLoader) {
        ClassLoader effective = classLoader != null ? classLoader : RulePack.class.getClassLoader();
        Map<String, RulePack> byId = new LinkedHashMap<>();
        ServiceLoader<RulePack> loader = ServiceLoader.load(RulePack.class, effective);
        List<RulePack> found = new ArrayList<>();
        for (RulePack pack : loader) {
            if (pack != null && pack.id() != null && !pack.id().isBlank()) {
                found.add(pack);
            }
        }
        found.sort(Comparator.comparing(p -> p.id().toLowerCase(Locale.ROOT)));
        for (RulePack pack : found) {
            String id = pack.id().toLowerCase(Locale.ROOT);
            RulePack existing = byId.putIfAbsent(id, pack);
            if (existing != null && existing.getClass() != pack.getClass()) {
                throw new IllegalStateException(
                        "Duplicate RulePack ID '" + id + "' registered by both "
                                + existing.getClass().getName() + " and " + pack.getClass().getName());
            }
        }
        return List.copyOf(byId.values());
    }
}
