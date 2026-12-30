package io.github.wadiobao.dboptz.kernel.engine;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.GuardListener;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers {@link Finding}s from any database adapter to SLF4J logs and registered
 * {@link GuardListener}s with severity filtering, log throttling (never throttling security control
 * or bypass events), listener isolation, and zero-allocation log-injection sanitization.
 */
public final class FindingPublisher {

    private static final Logger LOG = LoggerFactory.getLogger("io.github.wadiobao.dboptz.findings");

    private final Severity minSeverity;
    private final List<GuardListener> listeners;
    private final OptzCache<String, Boolean> recentlyLogged;

    public FindingPublisher(Severity minSeverity, Duration logThrottle, List<GuardListener> listeners) {
        this(minSeverity, logThrottle, listeners, OptzCacheFactory.defaultFactory());
    }

    public FindingPublisher(
            Severity minSeverity,
            Duration logThrottle,
            List<GuardListener> listeners,
            OptzCacheFactory cacheFactory) {
        this.minSeverity = Objects.requireNonNull(minSeverity, "minSeverity");
        this.listeners = List.copyOf(listeners);
        Objects.requireNonNull(cacheFactory, "cacheFactory");
        this.recentlyLogged = logThrottle.isZero() || logThrottle.isNegative()
                ? null
                : cacheFactory.createSizeBounded(10_000, logThrottle, false);
    }

    /** Delivers findings to logs and all registered listeners. */
    public void publish(List<Finding> findings) {
        for (Finding finding : findings) {
            boolean mandatoryAudit = isMandatoryAudit(finding);
            if (!mandatoryAudit && !finding.severity().isAtLeast(minSeverity)) {
                continue;
            }
            if (mandatoryAudit || shouldLog(finding)) {
                log(finding);
            }
            for (GuardListener listener : listeners) {
                try {
                    listener.onFinding(finding);
                } catch (RuntimeException e) {
                    LOG.warn("listener {} failed: {}", listener.getClass().getName(), e.toString());
                }
            }
        }
    }

    private static boolean isMandatoryAudit(Finding finding) {
        String id = finding.ruleId();
        return "ENGINE_CONTROL_CHANGE".equals(id)
                || "ENGINE_BYPASS".equals(id)
                || id.startsWith("AUDIT_");
    }

    private boolean shouldLog(Finding finding) {
        if (recentlyLogged == null || isMandatoryAudit(finding)) {
            return true;
        }
        String key = finding.engine() + ':' + finding.ruleId() + ':' + finding.fingerprint() + ':' + finding.mode();
        return recentlyLogged.putIfAbsent(key, Boolean.TRUE);
    }

    private void log(Finding f) {
        String engine = sanitize(f.engine());
        String ruleId = sanitize(f.ruleId());
        String fingerprint = sanitize(f.fingerprint());
        String message = sanitize(f.message());
        String suggestion = f.suggestion() == null ? "-" : sanitize(f.suggestion());
        String format = "engine={} rule={} severity={} mode={} stmt={} message={} suggestion={}";
        switch (f.severity()) {
            case ERROR -> LOG.error(format, engine, ruleId, f.severity(), f.mode(), fingerprint, message, suggestion);
            case WARN -> LOG.warn(format, engine, ruleId, f.severity(), f.mode(), fingerprint, message, suggestion);
            case INFO -> LOG.info(format, engine, ruleId, f.severity(), f.mode(), fingerprint, message, suggestion);
        }
    }

    static String sanitize(String text) {
        if (text == null) {
            return "";
        }
        int len = text.length();
        int firstControl = -1;
        for (int i = 0; i < len; i++) {
            if (isUnsafeLogChar(text.charAt(i))) {
                firstControl = i;
                break;
            }
        }
        if (firstControl < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(len);
        out.append(text, 0, firstControl);
        for (int i = firstControl; i < len; i++) {
            char c = text.charAt(i);
            out.append(isUnsafeLogChar(c) ? ' ' : c);
        }
        return out.toString();
    }

    private static boolean isUnsafeLogChar(char c) {
        return Character.isISOControl(c) || c == '\u2028' || c == '\u2029';
    }
}
