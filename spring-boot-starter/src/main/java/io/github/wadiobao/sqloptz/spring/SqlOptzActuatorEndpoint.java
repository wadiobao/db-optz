package io.github.wadiobao.sqloptz.spring;

import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.engine.RuntimeControl;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;

/**
 * Spring Boot Actuator endpoint ({@code /actuator/sqloptz}) exposing live {@code sql-optz} status
 * and an emergency runtime kill-switch (disable enforcement, enable {@code dryRun}, or downgrade
 * individual rules without restarting the application).
 *
 * @since 0.2.0
 */
@Endpoint(id = "sqloptz")
public final class SqlOptzActuatorEndpoint {

    private static final Logger LOG = LoggerFactory.getLogger(SqlOptzActuatorEndpoint.class);

    private final RuntimeControl runtimeControl;
    private final RuleRegistry registry;
    private final ModeResolver baseModeResolver;
    private final SqlParser parser;

    public SqlOptzActuatorEndpoint(
            RuntimeControl runtimeControl,
            RuleRegistry registry,
            ModeResolver baseModeResolver,
            SqlParser parser) {
        this.runtimeControl = Objects.requireNonNull(runtimeControl, "runtimeControl");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.baseModeResolver = Objects.requireNonNull(baseModeResolver, "baseModeResolver");
        this.parser = Objects.requireNonNull(parser, "parser");
    }

    /** Returns live status, effective per-rule modes, and parser cache statistics. */
    @ReadOperation
    public Map<String, Object> status() {
        List<Map<String, Object>> rules = new ArrayList<>();
        for (SqlRule rule : registry.rules()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", rule.id());
            entry.put("category", rule.category().name());
            entry.put("order", rule.order());
            entry.put("effectiveMode", runtimeControl.effectiveMode(rule, baseModeResolver).name());
            rules.add(entry);
        }

        CacheStats stats = parser.cacheStats();
        Map<String, Object> cache = new LinkedHashMap<>();
        cache.put("hitCount", stats.hitCount());
        cache.put("missCount", stats.missCount());
        cache.put("evictionCount", stats.evictionCount());
        cache.put("hitRate", stats.hitRate());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", runtimeControl.isEnabled());
        out.put("dryRun", runtimeControl.isDryRun());
        out.put("modeOverrides", runtimeControl.modeOverrides());
        out.put("rules", rules);
        out.put("parserCache", cache);
        return out;
    }

    /**
     * Live runtime control mutation (kill-switch, dry-run toggle, or per-rule mode override).
     *
     * <p>Example POST body:
     * <pre>{@code
     * { "enabled": false }
     * { "dryRun": true }
     * { "ruleId": "GUARD_READ_ONLY", "mode": "OBSERVE" }
     * { "clearOverrides": true }
     * }</pre>
     */
    @WriteOperation
    public Map<String, Object> update(
            @Nullable Boolean enabled,
            @Nullable Boolean dryRun,
            @Nullable String ruleId,
            @Nullable Mode mode,
            @Nullable Boolean clearOverrides) {
        if (enabled != null) {
            runtimeControl.setEnabled(enabled);
            LOG.warn("sql-optz runtime kill-switch updated via Actuator: enabled={}", enabled);
        }
        if (dryRun != null) {
            runtimeControl.setDryRun(dryRun);
            LOG.warn("sql-optz runtime dryRun updated via Actuator: dryRun={}", dryRun);
        }
        if (Boolean.TRUE.equals(clearOverrides)) {
            runtimeControl.clearModeOverrides();
            LOG.warn("sql-optz runtime per-rule mode overrides cleared via Actuator");
        }
        if (ruleId != null && !ruleId.isBlank()) {
            runtimeControl.overrideRuleMode(ruleId, mode);
            LOG.warn("sql-optz runtime rule mode updated via Actuator: ruleId={} mode={}", ruleId, mode);
        }
        return status();
    }
}
