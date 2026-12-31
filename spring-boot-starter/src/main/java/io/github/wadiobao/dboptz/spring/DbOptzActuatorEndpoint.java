package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;

/**
 * Engine-agnostic Spring Boot Actuator endpoint ({@code /actuator/dboptz}) exposing live
 * {@code db-optz} status across all active database plugins and an emergency runtime kill-switch
 * (disable enforcement, enable {@code dryRun}, or override individual rules without restarting).
 *
 * <p>Uses only {@code db-optz-kernel} types so both SQL-only, MongoDB-only, and polyglot services
 * share a single Actuator surface with zero cross-engine classpath coupling.
 *
 * @since 0.2.0
 */
@Endpoint(id = "dboptz")
public final class DbOptzActuatorEndpoint {

    static final Set<String> LIFECYCLE_RULE_IDS = Set.of(
            "LINT_N_PLUS_ONE",
            "LINT_PLAN_CACHE_IN_LIST_THRASHING",
            "GUARD_LONG_TRANSACTION",
            "EXPLAIN_DISK_SPILL_RISK",
            "OPT_COVERING_INDEX_OPPORTUNITY",
            "MONGO_LINT_N_PLUS_ONE",
            "MONGO_LINT_COLLSCAN",
            "MONGO_LINT_IN_MEMORY_SORT",
            "MONGO_OPT_ESR_VIOLATION",
            "MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION");

    private static final Logger LOG = LoggerFactory.getLogger(DbOptzActuatorEndpoint.class);

    private final RuntimeControl runtimeControl;
    private final List<OptzRuleContributor> contributors;
    private final ModeResolver baseModeResolver;
    private final @Nullable CacheStatsProvider parserCacheStats;
    private final @Nullable FindingPublisher publisher;
    private final Set<String> allowedRuleIds;
    private final boolean allowWrite;

    /**
     * Polyglot constructor supporting any combination of SQL and NoSQL {@link OptzRuleContributor}
     * adapters (including MongoDB-only services without an SQL parser cache).
     *
     * @since 0.5.0
     */
    public DbOptzActuatorEndpoint(
            RuntimeControl runtimeControl,
            List<OptzRuleContributor> contributors,
            ModeResolver baseModeResolver,
            @Nullable CacheStatsProvider parserCacheStats,
            @Nullable FindingPublisher publisher,
            boolean allowWrite) {
        this.runtimeControl = Objects.requireNonNull(runtimeControl, "runtimeControl");
        this.contributors = contributors == null ? List.of() : List.copyOf(contributors);
        this.baseModeResolver = Objects.requireNonNull(baseModeResolver, "baseModeResolver");
        this.parserCacheStats = parserCacheStats;
        this.publisher = publisher;
        this.allowWrite = allowWrite;
        Set<String> known = new HashSet<>(LIFECYCLE_RULE_IDS);
        for (OptzRuleContributor contributor : this.contributors) {
            if (contributor == null) {
                continue;
            }
            for (OptzRule rule : contributor.rules()) {
                known.add(rule.id().toUpperCase(Locale.ROOT));
            }
        }
        this.allowedRuleIds = Set.copyOf(known);
    }

    /** Returns live status, effective per-rule modes across all active engines, and optional SQL parser cache stats. */
    @ReadOperation
    public Map<String, Object> status() {
        List<Map<String, Object>> rules = new ArrayList<>();
        for (OptzRuleContributor contributor : contributors) {
            if (contributor == null) {
                continue;
            }
            for (OptzRule rule : contributor.rules()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", rule.id());
                entry.put("engine", contributor.engine());
                entry.put("category", rule.category().name());
                entry.put("order", rule.order());
                entry.put("effectiveMode", runtimeControl.effectiveMode(rule, baseModeResolver).name());
                rules.add(entry);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", runtimeControl.isEnabled());
        out.put("dryRun", runtimeControl.isDryRun());
        out.put("allowWrite", allowWrite);
        out.put("modeOverrides", runtimeControl.modeOverrides());
        out.put("rules", rules);
        if (parserCacheStats != null) {
            CacheStatsSnapshot stats = parserCacheStats.cacheStats();
            if (stats != null) {
                Map<String, Object> cache = new LinkedHashMap<>();
                cache.put("hitCount", stats.hitCount());
                cache.put("missCount", stats.missCount());
                cache.put("evictionCount", stats.evictionCount());
                cache.put("hitRate", stats.hitRate());
                out.put("parserCache", cache);
            }
        }
        return out;
    }

    /** Live runtime control mutation (kill-switch, dry-run toggle, or per-rule mode override). */
    @WriteOperation
    public Map<String, Object> update(
            @Nullable Boolean enabled,
            @Nullable Boolean dryRun,
            @Nullable String ruleId,
            @Nullable Mode mode,
            @Nullable Boolean clearOverrides) {
        if (!allowWrite) {
            LOG.warn("db-optz Actuator write operation rejected because db-optz.actuator.allow-write=false");
            auditControlChange("Actuator write operation rejected: db-optz.actuator.allow-write=false");
            throw new IllegalStateException(
                    "db-optz Actuator write operations are disabled (set db-optz.actuator.allow-write=true to enable)");
        }

        // Validate ALL parameters before mutating any RuntimeControl state so rejected requests
        // never leave partial mutations behind.
        String normalizedRuleId = null;
        if (ruleId != null) {
            normalizedRuleId = sanitize(ruleId).trim().toUpperCase(Locale.ROOT);
            if (normalizedRuleId.isEmpty()) {
                throw new IllegalArgumentException("ruleId must not be blank");
            }
            if (!allowedRuleIds.contains(normalizedRuleId)) {
                throw new IllegalArgumentException("Unknown ruleId: " + normalizedRuleId);
            }
        } else if (mode != null) {
            throw new IllegalArgumentException("mode requires ruleId to be specified");
        }
        if (normalizedRuleId != null && mode != null && !Boolean.TRUE.equals(clearOverrides)) {
            Map<String, Mode> currentOverrides = runtimeControl.modeOverrides();
            if (!currentOverrides.containsKey(normalizedRuleId)
                    && currentOverrides.size() >= RuntimeControl.MAX_MODE_OVERRIDES) {
                throw new IllegalStateException(
                        "runtime mode override limit reached (" + RuntimeControl.MAX_MODE_OVERRIDES + ")");
            }
        }

        if (enabled != null) {
            runtimeControl.setEnabled(enabled);
            LOG.warn("db-optz runtime kill-switch updated via Actuator: enabled={}", enabled);
            auditControlChange("kill-switch updated via Actuator: enabled=" + enabled);
        }
        if (dryRun != null) {
            runtimeControl.setDryRun(dryRun);
            LOG.warn("db-optz runtime dryRun updated via Actuator: dryRun={}", dryRun);
            auditControlChange("dryRun updated via Actuator: dryRun=" + dryRun);
        }
        if (Boolean.TRUE.equals(clearOverrides)) {
            runtimeControl.clearModeOverrides();
            LOG.warn("db-optz runtime per-rule mode overrides cleared via Actuator");
            auditControlChange("per-rule mode overrides cleared via Actuator");
        }
        if (normalizedRuleId != null) {
            runtimeControl.overrideRuleMode(normalizedRuleId, mode);
            LOG.warn("db-optz runtime rule mode updated via Actuator: ruleId={} mode={}", normalizedRuleId, mode);
            auditControlChange("rule mode updated via Actuator: ruleId=" + normalizedRuleId + " mode=" + mode);
        }
        return status();
    }

    private void auditControlChange(String message) {
        if (publisher != null) {
            publisher.publish(List.of(new Finding(
                    "ENGINE_CONTROL_CHANGE",
                    Severity.ERROR,
                    Mode.ENFORCE,
                    "actuator",
                    message,
                    null,
                    null,
                    Instant.now(),
                    "kernel")));
        }
    }

    private static String sanitize(String raw) {
        int max = Math.min(raw.length(), 120);
        StringBuilder sb = new StringBuilder(max);
        for (int i = 0; i < max; i++) {
            char c = raw.charAt(i);
            sb.append((Character.isISOControl(c) || c == '\u2028' || c == '\u2029') ? ' ' : c);
        }
        return sb.toString();
    }
}
