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
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Request- and session-scoped MongoDB N+1 query detector ({@code MONGO_LINT_N_PLUS_ONE}).
 *
 * <p>Uses identity-based weak references ({@code ==} and {@link System#identityHashCode}) with a
 * {@link ReferenceQueue} and bounded session map so unrelated {@link ClientSession} instances never
 * collide on {@code equals()} and concurrent transactional threads avoid coarse global locks. In
 * {@code ENFORCE} mode, blocks every execution at or above {@code threshold} (preventing call
 * {@code threshold + 1} from slipping past).
 *
 * @since 0.5.0
 */
public final class MongoOperationTracker {

    /** Rule ID emitted when repeated MongoDB shapes indicate an N+1 query loop. */
    public static final String RULE_ID = "MONGO_LINT_N_PLUS_ONE";

    private static final int MAX_TRACKED_SHAPES_PER_SCOPE = 512;
    private static final int MAX_TRACKED_SESSIONS = 1_024;
    private static final ThreadLocal<ScopeState> ACTIVE_SCOPE = new ThreadLocal<>();

    private final int threshold;
    private final ModeResolver modeResolver;
    private final RuntimeControl runtimeControl;
    private final FindingPublisher publisher;
    private final ConcurrentHashMap<IdentityWeakKey, ScopeState> sessionScopes = new ConcurrentHashMap<>();
    private final ReferenceQueue<ClientSession> refQueue = new ReferenceQueue<>();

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

    /** Opens a nestable thread-scoped N+1 tracking window (always use try-with-resources). */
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
     * Records a MongoDB operation execution against the active thread scope or {@link ClientSession}.
     * Publishes {@value #RULE_ID} when {@code count == threshold}, and blocks every call with
     * {@code count >= threshold} when running in {@code ENFORCE} mode (non-dry-run).
     */
    public void record(MongoOperationInfo op, ClientSession session) {
        if (threshold <= 0 || op == null || !runtimeControl.isEnabled()) {
            return;
        }
        ScopeState scope = ACTIVE_SCOPE.get();
        if (scope == null && session != null) {
            expungeStaleSessions();
            IdentityWeakKey key = new IdentityWeakKey(session, refQueue);
            scope = sessionScopes.get(key);
            if (scope == null && sessionScopes.size() < MAX_TRACKED_SESSIONS) {
                scope = sessionScopes.computeIfAbsent(key, k -> new ScopeState());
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
        if (count >= threshold) {
            boolean blocking = effectiveMode == Mode.ENFORCE && !runtimeControl.isDryRun();
            if (count == threshold || blocking) {
                String message = "Potential MongoDB N+1 query loop on collection '" + op.collection()
                        + "': identical " + op.kind().name() + " shape executed " + count + " times in same scope";
                String suggestion = "Batch lookups with $in / bulkWrite or consolidate with $lookup";
                Severity sev = blocking ? Severity.ERROR : Severity.WARN;
                publisher.publish(List.of(new Finding(
                        RULE_ID, sev, effectiveMode, op.shapeFingerprint(),
                        message, suggestion, null, Instant.now(), MongoGuardViolationException.ENGINE)));
                if (blocking) {
                    throw new MongoGuardViolationException(RULE_ID, op.shapeFingerprint(), message);
                }
            }
        }
    }

    private void expungeStaleSessions() {
        Reference<? extends ClientSession> ref;
        while ((ref = refQueue.poll()) != null) {
            sessionScopes.remove(ref);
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

    private static final class IdentityWeakKey extends WeakReference<ClientSession> {
        private final int identityHash;

        IdentityWeakKey(ClientSession referent, ReferenceQueue<ClientSession> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof IdentityWeakKey other)) {
                return false;
            }
            ClientSession mine = get();
            return mine != null && mine == other.get();
        }
    }
}
