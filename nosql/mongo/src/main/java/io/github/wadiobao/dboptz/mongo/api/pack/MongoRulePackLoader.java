package io.github.wadiobao.dboptz.mongo.api.pack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * Discovers {@link MongoRulePack} plugins on the classpath via {@link ServiceLoader}, failing fast
 * if two packs register the same identifier.
 *
 * @since 0.5.0
 */
public final class MongoRulePackLoader {

    private MongoRulePackLoader() {
    }

    /** Discovers all {@link MongoRulePack} implementations visible to the thread context classloader. */
    public static List<MongoRulePack> discover() {
        return discover(Thread.currentThread().getContextClassLoader());
    }

    /** Discovers all {@link MongoRulePack} implementations visible to {@code classLoader}. */
    public static List<MongoRulePack> discover(ClassLoader classLoader) {
        ClassLoader cl = classLoader != null ? classLoader : MongoRulePackLoader.class.getClassLoader();
        Map<String, MongoRulePack> byId = new LinkedHashMap<>();
        for (MongoRulePack pack : ServiceLoader.load(MongoRulePack.class, cl)) {
            if (pack == null || pack.id() == null || pack.id().isBlank()) {
                throw new IllegalStateException("MongoRulePack implementation returned a null or blank id: " + pack);
            }
            String normId = pack.id().trim().toLowerCase(Locale.ROOT);
            MongoRulePack existing = byId.putIfAbsent(normId, pack);
            if (existing != null) {
                throw new IllegalStateException(
                        "Duplicate MongoRulePack id '" + normId + "': "
                                + existing.getClass().getName() + " and " + pack.getClass().getName());
            }
        }
        List<MongoRulePack> sorted = new ArrayList<>(byId.values());
        sorted.sort(Comparator.comparing(p -> p.id().toLowerCase(Locale.ROOT)));
        return List.copyOf(sorted);
    }
}
