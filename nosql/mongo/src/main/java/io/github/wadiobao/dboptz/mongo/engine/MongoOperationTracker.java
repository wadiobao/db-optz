package io.github.wadiobao.dboptz.mongo.engine;

import com.mongodb.client.ClientSession;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Request- and session-scoped MongoDB N+1 query detector ({@code MONGO_LINT_N_PLUS_ONE}).
 *
 * <p>Because MongoDB sync clients multiplex over a shared pool rather than a per-request JDBC
 * {@code Connection}, callers bind a scope via {@link #openScope()} (for example in an HTTP filter
 * or test method) or execute within a {@link ClientSession} transaction. Repeated identical
 * literal-free BSON shape fingerprints beyond {@code threshold} emit {@code MONGO_LINT_N_PLUS_ONE}
 * findings (automatically recognized by {@code @AssertDbOptzClean}).
 *
 * @since 0.5.0
 */
public final class MongoOperationTracker {

    /** Rule ID emitted when repeated MongoDB shapes indicate an N+1 query loop. */
    public static final String RULE_ID = "MONGO_LINT_N_PLUS_ONE";

    private static final int MAX_TRACKED_SHAPES_PER_SCOPE = 512;
    private static final ThreadLocal<ScopeState> ACTIVE_SCOPE = new ThreadLocal<>();

    private final int threshold;
    private final ModeResolver modeResolver;
    private final RuntimeControl runtimeControl;
    private final FindingPublisher publisher;
    private final Map<ClientSession, ScopeState> sessionScopes =
            Collections.synchronizedMap(new WeakHashMap<>());

    public MongoOperationTracker(
            int threshold,
            ModeResolver modeResolver,
            RuntimeControl runtimeControl,
            FindingPublisher publisher) {
        if (threshold < 0) {
            throw new IllegalArgumentException("threshold must be >= 0");
        }
        this.threshold = threshold;
        this.modeResolver = Objects.requireNonNull(modeResolver, "modeResolver");
        this.runtimeControl = Objects.requireNonNull(runtimeControl, "runtimeControl");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
    }

    /**
     * Opens a thread-scoped N+1 tracking window (nestable; always use try-with-resources).
     *
     * @return closeable handle restoring any enclosing scope
     */
    public static Scope openScope() {
        ScopeState previous = ACTIVE_SCOPE.get();
        ACTIVE_SCOPE.set(new ScopeState());
        return new Scope(previous);
    }

    /** Auto-closeable handle returned by {@link #openScope()}. */
    public static final class Scope implements AutoCloseable {
        private final ScopeState previous;
        private boolean closed;

        private Scope(ScopeState previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                ACTIVE_SCOPE.remove();
            } else {
                ACTIVE_SCOPE.set(previous);
            }
        }
    }

    /**
     * Records a MongoDB operation execution against the active thread scope or {@link ClientSession}
     * and emits {@value #RULE_ID} once per shape when {@code threshold} is reached.
     */
    public void record(MongoOperationInfo op, ClientSession session) {
        if (threshold <= 0 || op == null || !runtimeControl.isEnabled()) {
            return;
        }
        ScopeState scope = ACTIVE_SCOPE.get();
        if (scope == null && session != null) {
            synchronized (sessionScopes) {
                scope = sessionScopes.computeIfAbsent(session, k -> new ScopeState());
            }
        }
        if (scope == null) {
            return;
        }
        Mode effectiveMode = resolveMode();
        if (effectiveMode == Mode.OFF) {
            return;
        }
        int count;
        synchronized (scope) {
            if (scope.counts.size() >= MAX_TRACKED_SHAPES_PER_SCOPE && !scope.counts.containsKey(op.shapeFingerprint())) {
                return;
            }
            count = scope.counts.merge(op.shapeFingerprint(), 1, Integer::sum);
        }
        if (count == threshold) {
            String message = "Potential MongoDB N+1 query loop on collection '" + op.collection()
                    + "': identical " + op.kind().name() + " shape executed " + count + " times in same scope";
            String suggestion = "Batch lookups with $in / bulkWrite or consolidate with $lookup";
            Severity sev = (effectiveMode == Mode.ENFORCE && !runtimeControl.isDryRun())
                    ? Severity.ERROR : Severity.WARN;
            publisher.publish(List.of(new Finding(
                    RULE_ID, sev, effectiveMode, op.shapeFingerprint(),
                    message, suggestion, null, Instant.now(), MongoGuardViolationException.ENGINE)));
            if (effectiveMode == Mode.ENFORCE && !runtimeControl.isDryRun()) {
                throw new MongoGuardViolationException(RULE_ID, op.shapeFingerprint(), message);
            }
        }
    }

    private Mode resolveMode() {
        Mode override = runtimeControl.overrideFor(RULE_ID);
        if (override != null) {
            return override;
        }
        Mode configured = modeResolver.modeOfId(RULE_ID);
        return configured != null ? configured : Mode.OBSERVE;
    }

    private static final class ScopeState {
        final Map<String, Integer> counts = new HashMap<>();
    }
}
