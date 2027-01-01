package io.github.wadiobao.dboptz.jdbc.proxy;

import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Dynamic proxy handlers for {@link Connection}, {@link Statement}, {@link PreparedStatement},
 * {@link CallableStatement}, {@link ResultSet}, and {@link DatabaseMetaData}.
 */
final class JdbcProxyHandlers {

    private static final ClassLoader LOADER = JdbcProxyHandlers.class.getClassLoader();
    private static final Class<?>[] CONNECTION_IFACES = {Connection.class};
    private static final Class<?>[] STATEMENT_IFACES = {Statement.class};
    private static final Class<?>[] PREPARED_STATEMENT_IFACES = {PreparedStatement.class};
    private static final Class<?>[] CALLABLE_STATEMENT_IFACES = {CallableStatement.class};
    private static final Class<?>[] RESULT_SET_IFACES = {ResultSet.class};
    private static final Class<?>[] DATABASE_METADATA_IFACES = {DatabaseMetaData.class};

    private JdbcProxyHandlers() {
    }

    static Connection wrapConnection(
            Connection delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig txConfig,
            Clock clock,
            boolean allowVendorUnwrap) {
        return wrapConnection(
                delegate, engine, publisher, explainAnalyzer, txConfig, clock, allowVendorUnwrap, null);
    }

    static Connection wrapConnection(
            Connection delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig txConfig,
            Clock clock,
            boolean allowVendorUnwrap,
            InListArityTracker inListArityTracker) {
        ConnectionTransactionTracker tracker = null;
        if (txConfig != null && txConfig.enabled()) {
            boolean initialAutoCommit = true;
            try {
                initialAutoCommit = delegate.getAutoCommit();
            } catch (SQLException | RuntimeException ignored) {
                // Stubs or closed connections default to autoCommit=true.
            }
            tracker = new ConnectionTransactionTracker(
                    txConfig, engine, publisher, clock, initialAutoCommit);
        }
        return (Connection) Proxy.newProxyInstance(
                LOADER,
                CONNECTION_IFACES,
                new ConnectionHandler(
                        delegate, engine, publisher, explainAnalyzer, tracker, inListArityTracker, allowVendorUnwrap));
    }

    private static Statement wrapStatement(
            Statement delegate,
            Connection proxiedConnection,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            boolean allowVendorUnwrap) {
        return (Statement) Proxy.newProxyInstance(
                LOADER,
                STATEMENT_IFACES,
                new StatementHandler(
                        delegate, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap));
    }

    private static PreparedStatement wrapPreparedStatement(
            PreparedStatement delegate,
            Connection proxiedConnection,
            String sql,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            boolean allowVendorUnwrap) {
        return (PreparedStatement) Proxy.newProxyInstance(
                LOADER,
                PREPARED_STATEMENT_IFACES,
                new PreparedStatementHandler(
                        delegate, proxiedConnection, sql, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap));
    }

    private static CallableStatement wrapCallableStatement(
            CallableStatement delegate,
            Connection proxiedConnection,
            String sql,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            boolean allowVendorUnwrap) {
        return (CallableStatement) Proxy.newProxyInstance(
                LOADER,
                CALLABLE_STATEMENT_IFACES,
                new PreparedStatementHandler(
                        delegate, proxiedConnection, sql, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap));
    }

    private static ResultSet wrapResultSet(
            ResultSet delegate,
            Statement proxiedStatement,
            Connection proxiedConnection,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            boolean allowVendorUnwrap) {
        return (ResultSet) Proxy.newProxyInstance(
                LOADER,
                RESULT_SET_IFACES,
                new ResultSetHandler(
                        delegate, proxiedStatement, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap));
    }

    private static DatabaseMetaData wrapDatabaseMetaData(
            DatabaseMetaData delegate,
            Connection proxiedConnection,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            boolean allowVendorUnwrap) {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                LOADER,
                DATABASE_METADATA_IFACES,
                new DatabaseMetaDataHandler(
                        delegate, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap));
    }

    private static Object handleUnwrap(
            Object proxy,
            Object target,
            Method method,
            Object[] args,
            boolean allowVendorUnwrap) throws Throwable {
        Class<?> iface = (Class<?>) args[0];
        if (iface == null) {
            throw new SQLException("iface must not be null");
        }
        if (iface.isInstance(proxy)) {
            return iface.cast(proxy);
        }
        if (allowVendorUnwrap) {
            return invokeTarget(target, method, args);
        }
        throw new SQLException("Unwrapping proxied " + target.getClass().getName() + " to "
                + iface.getName() + " is blocked to prevent bypassing db-optz guards");
    }

    private static Object handleIsWrapperFor(
            Object proxy,
            Object target,
            Method method,
            Object[] args,
            boolean allowVendorUnwrap) throws Throwable {
        Class<?> iface = (Class<?>) args[0];
        if (iface == null) {
            return Boolean.FALSE;
        }
        if (iface.isInstance(proxy)) {
            return Boolean.TRUE;
        }
        if (allowVendorUnwrap) {
            return invokeTarget(target, method, args);
        }
        return Boolean.FALSE;
    }

    private static Outcome evaluateAndEnforce(
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
            InListArityTracker inListArityTracker,
            String sql,
            ParamHints hints,
            boolean isBatchAdd) throws SQLException {
        Outcome outcome = engine.evaluate(sql, hints);
        if (publisher != null && !outcome.findings().isEmpty()) {
            publisher.publish(outcome.findings());
        }
        if (!outcome.allowed()) {
            throw outcome.violation();
        }

        boolean engineEnabled = engine.runtimeControl().isEnabled();
        if (!engineEnabled) {
            return outcome;
        }

        // Neither transaction tracker, IN-list tracker, nor async EXPLAIN runs on addBatch().
        if (isBatchAdd || (tracker == null && explainAnalyzer == null && inListArityTracker == null)) {
            return outcome;
        }

        // Reuse the parsed SqlStatementInfo & pre-computed SHA-256 fingerprint directly from
        // Outcome so downstream analyzers never repeat engine.parse(sql) or hashing.
        SqlStatementInfo cachedInfo = outcome.statementInfo();
        String cachedFingerprint = cachedInfo != null ? cachedInfo.fingerprint() : null;

        if (inListArityTracker != null && cachedInfo != null) {
            inListArityTracker.observe(sql, cachedInfo, cachedFingerprint);
        }
        if (tracker != null) {
            tracker.onBeforeExecute(sql, cachedFingerprint, false);
        }
        if (explainAnalyzer != null) {
            OptzBypass.Scope bypass = OptzBypass.current();
            if (bypass == null || !bypass.suppressAll()) {
                if (cachedInfo == null) {
                    cachedInfo = engine.parse(sql);
                    cachedFingerprint = cachedInfo != null ? cachedInfo.fingerprint() : null;
                }
                explainAnalyzer.submitIfEligible(sql, cachedInfo, cachedFingerprint);
            }
        }
        return outcome;
    }

    private static boolean isParamInsensitive(SqlStatementInfo info) {
        if (info == null || !info.parsed()) {
            return false;
        }
        for (io.github.wadiobao.dboptz.sql.api.StatementInfo stmt : info.statements()) {
            if (!stmt.likeParamIndexes().isEmpty()
                    || !stmt.offsetParamIndexes().isEmpty()
                    || stmt.complexity().hasParameterizedLimit()) {
                return false;
            }
            for (io.github.wadiobao.dboptz.sql.api.ColumnComparisonRef cmp : stmt.columnComparisons()) {
                if (cmp.paramIndex() != null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static boolean isSqlExecMethod(String name) {
        return "execute".equals(name)
                || "executeQuery".equals(name)
                || "executeUpdate".equals(name)
                || "executeLargeUpdate".equals(name)
                || "addBatch".equals(name);
    }

    private static boolean isBatchExecMethod(String name) {
        return "executeBatch".equals(name) || "executeLargeBatch".equals(name);
    }

    private static final class ConnectionHandler implements InvocationHandler {

        private final Connection target;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final InListArityTracker inListArityTracker;
        private final boolean allowVendorUnwrap;

        ConnectionHandler(
                Connection target,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker,
                InListArityTracker inListArityTracker,
                boolean allowVendorUnwrap) {
            this.target = target;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
            this.inListArityTracker = inListArityTracker;
            this.allowVendorUnwrap = allowVendorUnwrap;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("createStatement".equals(name)) {
                Statement stmt = (Statement) invokeTarget(target, method, args);
                return stmt == null ? null : wrapStatement(
                        stmt, (Connection) proxy, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            if ("prepareStatement".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                PreparedStatement ps = (PreparedStatement) invokeTarget(target, method, args);
                return ps == null ? null : wrapPreparedStatement(
                        ps, (Connection) proxy, sql, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            if ("prepareCall".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                CallableStatement cs = (CallableStatement) invokeTarget(target, method, args);
                return cs == null ? null : wrapCallableStatement(
                        cs, (Connection) proxy, sql, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            if ("getMetaData".equals(name) && (args == null || args.length == 0)) {
                DatabaseMetaData meta = (DatabaseMetaData) invokeTarget(target, method, args);
                return meta == null ? null : wrapDatabaseMetaData(
                        meta, (Connection) proxy, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            if ("unwrap".equals(name) && args != null && args.length == 1) {
                return handleUnwrap(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
                return handleIsWrapperFor(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("setAutoCommit".equals(name) && args != null && args.length == 1 && args[0] instanceof Boolean ac) {
                Object result = invokeTarget(target, method, args);
                if (tracker != null) {
                    tracker.onSetAutoCommit(ac);
                }
                return result;
            }
            if ("commit".equals(name) || "rollback".equals(name)) {
                try {
                    return invokeTarget(target, method, args);
                } finally {
                    if (tracker != null && (args == null || args.length == 0)) {
                        tracker.onCommitOrRollback();
                    }
                }
            }
            if ("close".equals(name)) {
                try {
                    return invokeTarget(target, method, args);
                } finally {
                    if (tracker != null) {
                        tracker.onClose();
                    }
                }
            }
            return invokeTarget(target, method, args);
        }
    }

    private static final class StatementHandler implements InvocationHandler {

        private final Statement target;
        private final Connection proxiedConnection;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final InListArityTracker inListArityTracker;
        private final boolean allowVendorUnwrap;

        StatementHandler(
                Statement target,
                Connection proxiedConnection,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker,
                InListArityTracker inListArityTracker,
                boolean allowVendorUnwrap) {
            this.target = target;
            this.proxiedConnection = proxiedConnection;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
            this.inListArityTracker = inListArityTracker;
            this.allowVendorUnwrap = allowVendorUnwrap;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getConnection".equals(name)) {
                return proxiedConnection;
            }
            if ("unwrap".equals(name) && args != null && args.length == 1) {
                return handleUnwrap(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
                return handleIsWrapperFor(proxy, target, method, args, allowVendorUnwrap);
            }
            if (isSqlExecMethod(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                evaluateAndEnforce(engine, publisher, explainAnalyzer, tracker, inListArityTracker, sql,
                        ParamHints.EMPTY, "addBatch".equals(name));
            } else if (isBatchExecMethod(name) && tracker != null) {
                tracker.onExecuteBatch();
            }
            Object result = invokeTarget(target, method, args);
            if (result instanceof ResultSet rs) {
                return wrapResultSet(
                        rs, (Statement) proxy, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            return result;
        }
    }

    /**
     * Handles both {@link PreparedStatement} and {@link CallableStatement}, lazily capturing
     * literal-free {@link ParamHints} (including {@link ParamType}) on parameter setters and
     * caching the immutable hints snapshot across repeated executions without parameter changes.
     */
    private static final class PreparedStatementHandler implements InvocationHandler {

        private final PreparedStatement target;
        private final Connection proxiedConnection;
        private final String preparedSql;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final InListArityTracker inListArityTracker;
        private final boolean allowVendorUnwrap;

        private Set<Integer> leadingWildcardParams;
        private Map<Integer, Long> numericParams;
        private Map<Integer, ParamType> paramTypes;
        private Set<Integer> tenantMatchedParams;
        private Set<Integer> tenantMismatchedParams;
        private ParamHints cachedHints = ParamHints.EMPTY;
        private boolean hintsDirty;
        private boolean batchStatelessClean;
        private long batchVerifiedEpoch = -1L;

        PreparedStatementHandler(
                PreparedStatement target,
                Connection proxiedConnection,
                String preparedSql,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker,
                InListArityTracker inListArityTracker,
                boolean allowVendorUnwrap) {
            this.target = target;
            this.proxiedConnection = proxiedConnection;
            this.preparedSql = preparedSql;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
            this.inListArityTracker = inListArityTracker;
            this.allowVendorUnwrap = allowVendorUnwrap;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getConnection".equals(name)) {
                return proxiedConnection;
            }
            if ("unwrap".equals(name) && args != null && args.length == 1) {
                return handleUnwrap(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
                return handleIsWrapperFor(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("clearParameters".equals(name)) {
                if (leadingWildcardParams != null) {
                    leadingWildcardParams.clear();
                }
                if (numericParams != null) {
                    numericParams.clear();
                }
                if (paramTypes != null) {
                    paramTypes.clear();
                }
                if (tenantMatchedParams != null) {
                    tenantMatchedParams.clear();
                }
                if (tenantMismatchedParams != null) {
                    tenantMismatchedParams.clear();
                }
                cachedHints = ParamHints.EMPTY;
                hintsDirty = false;
                return invokeTarget(target, method, args);
            }

            if (name.startsWith("set")) {
                captureParamHint(name, args);
                return invokeTarget(target, method, args);
            }

            if (isSqlExecMethod(name)) {
                boolean isBatchAdd = "addBatch".equals(name);
                if (args != null && args.length >= 1 && args[0] instanceof String adhocSql) {
                    evaluateAndEnforce(engine, publisher, explainAnalyzer, tracker, inListArityTracker, adhocSql,
                            ParamHints.EMPTY, isBatchAdd);
                } else if (isBatchAdd
                        && batchStatelessClean
                        && batchVerifiedEpoch == engine.runtimeControl().configEpoch()
                        && OptzBypass.current() == null
                        && !OptzTenantContext.isActive()) {
                    // Fast path for repeated addBatch() rows on param-insensitive statements (e.g.
                    // bulk INSERT INTO t (...) VALUES (?, ?, ?)): skips ParamHints copy & re-eval.
                } else {
                    Outcome outcome = evaluateAndEnforce(
                            engine, publisher, explainAnalyzer, tracker, inListArityTracker, preparedSql,
                            currentHints(), isBatchAdd);
                    if (isBatchAdd) {
                        if (outcome.allowed()
                                && outcome.findings().isEmpty()
                                && OptzBypass.current() == null
                                && !OptzTenantContext.isActive()
                                && isParamInsensitive(outcome.statementInfo())) {
                            batchStatelessClean = true;
                            batchVerifiedEpoch = engine.runtimeControl().configEpoch();
                        } else {
                            batchStatelessClean = false;
                        }
                    }
                }
            } else if (isBatchExecMethod(name) && tracker != null) {
                tracker.onExecuteBatch();
            }
            Object result = invokeTarget(target, method, args);
            if (result instanceof ResultSet rs) {
                return wrapResultSet(
                        rs, (Statement) proxy, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            return result;
        }

        private ParamHints currentHints() {
            if (!hintsDirty) {
                return cachedHints;
            }
            Set<Integer> wc = leadingWildcardParams == null ? Set.of() : leadingWildcardParams;
            Map<Integer, Long> num = numericParams == null ? Map.of() : numericParams;
            Map<Integer, ParamType> types = paramTypes == null ? Map.of() : paramTypes;
            Set<Integer> matched = tenantMatchedParams == null ? Set.of() : tenantMatchedParams;
            Set<Integer> mismatched = tenantMismatchedParams == null ? Set.of() : tenantMismatchedParams;
            cachedHints = (wc.isEmpty() && num.isEmpty() && types.isEmpty()
                    && matched.isEmpty() && mismatched.isEmpty())
                    ? ParamHints.EMPTY
                    : new ParamHints(wc, num, types, matched, mismatched);
            hintsDirty = false;
            return cachedHints;
        }

        private void captureParamHint(String methodName, Object[] args) {
            if (args == null || args.length < 2 || !(args[0] instanceof Integer index)) {
                return;
            }
            switch (methodName) {
                case "setString", "setNString" -> {
                    removeNumeric(index);
                    if (args[1] instanceof String s) {
                        putType(index, ParamType.STRING);
                        if (s.startsWith("%")) {
                            addWildcard(index);
                        } else {
                            removeWildcard(index);
                        }
                    } else {
                        removeWildcard(index);
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setInt", "setLong", "setShort", "setByte" -> {
                    removeWildcard(index);
                    if (args[1] instanceof Number n) {
                        putNumeric(index, n.longValue());
                        putType(index, ParamType.INTEGER);
                    }
                    hintsDirty = true;
                }
                case "setBigDecimal", "setDouble", "setFloat" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    if (args[1] != null) {
                        putType(index, ParamType.DECIMAL);
                    } else {
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setBoolean" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    putType(index, ParamType.BOOLEAN);
                    hintsDirty = true;
                }
                case "setDate" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    if (args[1] != null) {
                        putType(index, ParamType.DATE);
                    } else {
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setTime" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    if (args[1] != null) {
                        putType(index, ParamType.TIME);
                    } else {
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setTimestamp" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    if (args[1] != null) {
                        putType(index, ParamType.TIMESTAMP);
                    } else {
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setBytes" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    if (args[1] != null) {
                        putType(index, ParamType.BYTES);
                    } else {
                        removeType(index);
                    }
                    hintsDirty = true;
                }
                case "setObject" -> {
                    Object val = args[1];
                    if (val == null) {
                        removeWildcard(index);
                        removeNumeric(index);
                        removeType(index);
                    } else if (val instanceof String s) {
                        removeNumeric(index);
                        putType(index, ParamType.STRING);
                        if (s.startsWith("%")) {
                            addWildcard(index);
                        } else {
                            removeWildcard(index);
                        }
                    } else if (val instanceof Integer || val instanceof Long
                            || val instanceof Short || val instanceof Byte) {
                        removeWildcard(index);
                        putNumeric(index, ((Number) val).longValue());
                        putType(index, ParamType.INTEGER);
                    } else if (val instanceof BigDecimal || val instanceof Double || val instanceof Float) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.DECIMAL);
                    } else if (val instanceof Boolean) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.BOOLEAN);
                    } else if (val instanceof UUID) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.UUID);
                    } else if (val instanceof Date || val instanceof LocalDate) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.DATE);
                    } else if (val instanceof Time || val instanceof LocalTime) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.TIME);
                    } else if (val instanceof Timestamp || val instanceof Instant
                            || val instanceof OffsetDateTime || val instanceof LocalDateTime
                            || val instanceof ZonedDateTime) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.TIMESTAMP);
                    } else if (val instanceof byte[]) {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.BYTES);
                    } else {
                        removeWildcard(index);
                        removeNumeric(index);
                        putType(index, ParamType.OTHER);
                    }
                    hintsDirty = true;
                }
                case "setNull" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    removeType(index);
                    recordTenantMatch(index, null);
                    hintsDirty = true;
                }
                case "setArray" -> {
                    removeWildcard(index);
                    removeNumeric(index);
                    putType(index, ParamType.OTHER);
                    recordTenantMatch(index, args[1]);
                    hintsDirty = true;
                }
                default -> {
                    // Other setters (e.g. setFetchSize) do not affect ParamHints.
                }
            }
            if (!"setNull".equals(methodName) && !"setArray".equals(methodName) && hintsDirty) {
                recordTenantMatch(index, args[1]);
            }
        }

        private void recordTenantMatch(Integer index, Object rawValue) {
            String activeTenant = OptzTenantContext.currentTenant();
            if (activeTenant == null) {
                return;
            }
            boolean matches = matchesActiveTenant(activeTenant, rawValue);
            if (matches) {
                if (tenantMatchedParams == null) {
                    tenantMatchedParams = new HashSet<>(4);
                }
                tenantMatchedParams.add(index);
                if (tenantMismatchedParams != null) {
                    tenantMismatchedParams.remove(index);
                }
            } else {
                if (tenantMismatchedParams == null) {
                    tenantMismatchedParams = new HashSet<>(4);
                }
                tenantMismatchedParams.add(index);
                if (tenantMatchedParams != null) {
                    tenantMatchedParams.remove(index);
                }
            }
        }

        private static boolean matchesActiveTenant(String activeTenant, Object rawValue) {
            if (rawValue == null) {
                return false;
            }
            if (rawValue instanceof java.sql.Array sqlArray) {
                try {
                    Object arr = sqlArray.getArray();
                    if (arr == null || !arr.getClass().isArray()) {
                        return false;
                    }
                    int len = java.lang.reflect.Array.getLength(arr);
                    if (len == 0) {
                        return false;
                    }
                    for (int i = 0; i < len; i++) {
                        if (!matchesActiveTenant(activeTenant, java.lang.reflect.Array.get(arr, i))) {
                            return false;
                        }
                    }
                    return true;
                } catch (SQLException | RuntimeException e) {
                    return false;
                }
            }
            String canonical = canonicalParamValue(rawValue);
            return canonical != null && activeTenant.equals(canonical);
        }

        private static String canonicalParamValue(Object val) {
            if (val instanceof String s) {
                return s.trim();
            }
            if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
                return Long.toString(((Number) val).longValue());
            }
            if (val instanceof BigDecimal bd) {
                return bd.stripTrailingZeros().toPlainString();
            }
            if (val instanceof Double || val instanceof Float) {
                return BigDecimal.valueOf(((Number) val).doubleValue()).stripTrailingZeros().toPlainString();
            }
            if (val instanceof UUID || val instanceof Boolean) {
                return val.toString();
            }
            return null;
        }

        private void addWildcard(Integer index) {
            if (leadingWildcardParams == null) {
                leadingWildcardParams = new HashSet<>(4);
            }
            leadingWildcardParams.add(index);
        }

        private void removeWildcard(Integer index) {
            if (leadingWildcardParams != null) {
                leadingWildcardParams.remove(index);
            }
        }

        private void putNumeric(Integer index, long value) {
            if (numericParams == null) {
                numericParams = new HashMap<>(4);
            }
            numericParams.put(index, value);
        }

        private void removeNumeric(Integer index) {
            if (numericParams != null) {
                numericParams.remove(index);
            }
        }

        private void putType(Integer index, ParamType type) {
            if (paramTypes == null) {
                paramTypes = new HashMap<>(4);
            }
            paramTypes.put(index, type);
        }

        private void removeType(Integer index) {
            if (paramTypes != null) {
                paramTypes.remove(index);
            }
        }
    }

    /**
     * Wraps {@link ResultSet} so {@link ResultSet#getStatement()} never leaks a raw driver
     * {@link Statement} and vendor {@code unwrap()} is blocked unless explicitly opted in.
     */
    private static final class ResultSetHandler implements InvocationHandler {

        private final ResultSet target;
        private final Statement proxiedStatement;
        private final Connection proxiedConnection;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final InListArityTracker inListArityTracker;
        private final boolean allowVendorUnwrap;

        ResultSetHandler(
                ResultSet target,
                Statement proxiedStatement,
                Connection proxiedConnection,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker,
                InListArityTracker inListArityTracker,
                boolean allowVendorUnwrap) {
            this.target = target;
            this.proxiedStatement = proxiedStatement;
            this.proxiedConnection = proxiedConnection;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
            this.inListArityTracker = inListArityTracker;
            this.allowVendorUnwrap = allowVendorUnwrap;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getStatement".equals(name) && (args == null || args.length == 0)) {
                if (proxiedStatement != null) {
                    return proxiedStatement;
                }
                Statement raw = (Statement) invokeTarget(target, method, args);
                return raw == null ? null : wrapStatement(
                        raw, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            if ("unwrap".equals(name) && args != null && args.length == 1) {
                return handleUnwrap(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
                return handleIsWrapperFor(proxy, target, method, args, allowVendorUnwrap);
            }
            return invokeTarget(target, method, args);
        }
    }

    /**
     * Wraps {@link DatabaseMetaData} so {@link DatabaseMetaData#getConnection()} returns the
     * proxied {@link Connection}, any returned {@link ResultSet} is wrapped, and vendor
     * {@code unwrap()} is blocked unless explicitly opted in.
     */
    private static final class DatabaseMetaDataHandler implements InvocationHandler {

        private final DatabaseMetaData target;
        private final Connection proxiedConnection;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final InListArityTracker inListArityTracker;
        private final boolean allowVendorUnwrap;

        DatabaseMetaDataHandler(
                DatabaseMetaData target,
                Connection proxiedConnection,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker,
                InListArityTracker inListArityTracker,
                boolean allowVendorUnwrap) {
            this.target = target;
            this.proxiedConnection = proxiedConnection;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
            this.inListArityTracker = inListArityTracker;
            this.allowVendorUnwrap = allowVendorUnwrap;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getConnection".equals(name) && (args == null || args.length == 0)) {
                return proxiedConnection;
            }
            if ("unwrap".equals(name) && args != null && args.length == 1) {
                return handleUnwrap(proxy, target, method, args, allowVendorUnwrap);
            }
            if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
                return handleIsWrapperFor(proxy, target, method, args, allowVendorUnwrap);
            }
            Object result = invokeTarget(target, method, args);
            if (result instanceof ResultSet rs) {
                return wrapResultSet(
                        rs, null, proxiedConnection, engine, publisher, explainAnalyzer, tracker,
                        inListArityTracker, allowVendorUnwrap);
            }
            return result;
        }
    }
}
