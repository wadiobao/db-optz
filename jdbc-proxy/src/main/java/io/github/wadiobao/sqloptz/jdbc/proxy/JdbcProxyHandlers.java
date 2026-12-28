package io.github.wadiobao.sqloptz.jdbc.proxy;

import io.github.wadiobao.sqloptz.api.ParamHints;
import io.github.wadiobao.sqloptz.api.ParamType;
import io.github.wadiobao.sqloptz.api.TransactionMonitorConfig;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.Outcome;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.jdbc.explain.AsyncExplainAnalyzer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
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
 * and {@link CallableStatement}.
 */
final class JdbcProxyHandlers {

    private static final ClassLoader LOADER = JdbcProxyHandlers.class.getClassLoader();

    private JdbcProxyHandlers() {
    }

    static Connection wrapConnection(
            Connection delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig txConfig,
            Clock clock) {
        ConnectionTransactionTracker tracker = new ConnectionTransactionTracker(txConfig, engine, publisher, clock);
        return (Connection) Proxy.newProxyInstance(
                LOADER,
                new Class<?>[] {Connection.class},
                new ConnectionHandler(delegate, engine, publisher, explainAnalyzer, tracker));
    }

    private static Statement wrapStatement(
            Statement delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker) {
        return (Statement) Proxy.newProxyInstance(
                LOADER,
                new Class<?>[] {Statement.class},
                new StatementHandler(delegate, engine, publisher, explainAnalyzer, tracker));
    }

    private static PreparedStatement wrapPreparedStatement(
            PreparedStatement delegate,
            String sql,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker) {
        return (PreparedStatement) Proxy.newProxyInstance(
                LOADER,
                new Class<?>[] {PreparedStatement.class},
                new PreparedStatementHandler(delegate, sql, engine, publisher, explainAnalyzer, tracker));
    }

    private static CallableStatement wrapCallableStatement(
            CallableStatement delegate,
            String sql,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker) {
        return (CallableStatement) Proxy.newProxyInstance(
                LOADER,
                new Class<?>[] {CallableStatement.class},
                new PreparedStatementHandler(delegate, sql, engine, publisher, explainAnalyzer, tracker));
    }

    private static void evaluateAndEnforce(
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            ConnectionTransactionTracker tracker,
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
        if (tracker != null) {
            tracker.onBeforeExecute(sql, isBatchAdd);
        }
        if (explainAnalyzer != null) {
            explainAnalyzer.submitIfEligible(sql);
        }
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

    private static final class ConnectionHandler implements InvocationHandler {

        private final Connection target;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;

        ConnectionHandler(
                Connection target,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker) {
            this.target = target;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("createStatement".equals(name)) {
                Statement stmt = (Statement) invokeTarget(target, method, args);
                return wrapStatement(stmt, engine, publisher, explainAnalyzer, tracker);
            }
            if ("prepareStatement".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                PreparedStatement ps = (PreparedStatement) invokeTarget(target, method, args);
                return wrapPreparedStatement(ps, sql, engine, publisher, explainAnalyzer, tracker);
            }
            if ("prepareCall".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                CallableStatement cs = (CallableStatement) invokeTarget(target, method, args);
                return wrapCallableStatement(cs, sql, engine, publisher, explainAnalyzer, tracker);
            }
            if ("setAutoCommit".equals(name) && args != null && args.length == 1 && args[0] instanceof Boolean ac) {
                Object result = invokeTarget(target, method, args);
                tracker.onSetAutoCommit(ac);
                return result;
            }
            if ("commit".equals(name) || "rollback".equals(name)) {
                try {
                    return invokeTarget(target, method, args);
                } finally {
                    // Only treat full rollback() (not rollback(Savepoint)) as transaction end.
                    if (args == null || args.length == 0) {
                        tracker.onCommitOrRollback();
                    }
                }
            }
            if ("close".equals(name)) {
                try {
                    return invokeTarget(target, method, args);
                } finally {
                    tracker.onClose();
                }
            }
            return invokeTarget(target, method, args);
        }
    }

    private static final class StatementHandler implements InvocationHandler {

        private final Statement target;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;

        StatementHandler(
                Statement target,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker) {
            this.target = target;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (isSqlExecMethod(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                evaluateAndEnforce(engine, publisher, explainAnalyzer, tracker, sql, ParamHints.EMPTY,
                        "addBatch".equals(name));
            }
            return invokeTarget(target, method, args);
        }
    }

    /**
     * Handles both {@link PreparedStatement} and {@link CallableStatement}, capturing lightweight
     * literal-free {@link ParamHints} (including {@link ParamType}) on parameter setters and
     * evaluating before execution or batching.
     */
    private static final class PreparedStatementHandler implements InvocationHandler {

        private final PreparedStatement target;
        private final String preparedSql;
        private final RuleEngine engine;
        private final FindingPublisher publisher;
        private final AsyncExplainAnalyzer explainAnalyzer;
        private final ConnectionTransactionTracker tracker;
        private final Set<Integer> leadingWildcardParams = new HashSet<>();
        private final Map<Integer, Long> numericParams = new HashMap<>();
        private final Map<Integer, ParamType> paramTypes = new HashMap<>();

        PreparedStatementHandler(
                PreparedStatement target,
                String preparedSql,
                RuleEngine engine,
                FindingPublisher publisher,
                AsyncExplainAnalyzer explainAnalyzer,
                ConnectionTransactionTracker tracker) {
            this.target = target;
            this.preparedSql = preparedSql;
            this.engine = engine;
            this.publisher = publisher;
            this.explainAnalyzer = explainAnalyzer;
            this.tracker = tracker;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("clearParameters".equals(name)) {
                leadingWildcardParams.clear();
                numericParams.clear();
                paramTypes.clear();
                return invokeTarget(target, method, args);
            }

            captureParamHint(name, args);

            if (isSqlExecMethod(name)) {
                boolean isBatchAdd = "addBatch".equals(name);
                if (args != null && args.length >= 1 && args[0] instanceof String adhocSql) {
                    evaluateAndEnforce(engine, publisher, explainAnalyzer, tracker, adhocSql, ParamHints.EMPTY,
                            isBatchAdd);
                } else {
                    ParamHints hints = (leadingWildcardParams.isEmpty() && numericParams.isEmpty()
                            && paramTypes.isEmpty())
                            ? ParamHints.EMPTY
                            : new ParamHints(leadingWildcardParams, numericParams, paramTypes);
                    evaluateAndEnforce(engine, publisher, explainAnalyzer, tracker, preparedSql, hints, isBatchAdd);
                }
            }
            return invokeTarget(target, method, args);
        }

        private void captureParamHint(String methodName, Object[] args) {
            if (args == null || args.length < 2 || !(args[0] instanceof Integer index)) {
                return;
            }
            switch (methodName) {
                case "setString", "setNString" -> {
                    numericParams.remove(index);
                    if (args[1] instanceof String s) {
                        paramTypes.put(index, ParamType.STRING);
                        if (s.startsWith("%")) {
                            leadingWildcardParams.add(index);
                        } else {
                            leadingWildcardParams.remove(index);
                        }
                    } else {
                        leadingWildcardParams.remove(index);
                        paramTypes.remove(index);
                    }
                }
                case "setInt", "setLong", "setShort", "setByte" -> {
                    leadingWildcardParams.remove(index);
                    if (args[1] instanceof Number n) {
                        numericParams.put(index, n.longValue());
                        paramTypes.put(index, ParamType.INTEGER);
                    }
                }
                case "setBigDecimal", "setDouble", "setFloat" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    if (args[1] != null) {
                        paramTypes.put(index, ParamType.DECIMAL);
                    } else {
                        paramTypes.remove(index);
                    }
                }
                case "setBoolean" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    paramTypes.put(index, ParamType.BOOLEAN);
                }
                case "setDate" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    if (args[1] != null) {
                        paramTypes.put(index, ParamType.DATE);
                    } else {
                        paramTypes.remove(index);
                    }
                }
                case "setTime" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    if (args[1] != null) {
                        paramTypes.put(index, ParamType.TIME);
                    } else {
                        paramTypes.remove(index);
                    }
                }
                case "setTimestamp" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    if (args[1] != null) {
                        paramTypes.put(index, ParamType.TIMESTAMP);
                    } else {
                        paramTypes.remove(index);
                    }
                }
                case "setBytes" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    if (args[1] != null) {
                        paramTypes.put(index, ParamType.BYTES);
                    } else {
                        paramTypes.remove(index);
                    }
                }
                case "setObject" -> {
                    Object val = args[1];
                    if (val == null) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.remove(index);
                    } else if (val instanceof String s) {
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.STRING);
                        if (s.startsWith("%")) {
                            leadingWildcardParams.add(index);
                        } else {
                            leadingWildcardParams.remove(index);
                        }
                    } else if (val instanceof Integer || val instanceof Long
                            || val instanceof Short || val instanceof Byte) {
                        leadingWildcardParams.remove(index);
                        numericParams.put(index, ((Number) val).longValue());
                        paramTypes.put(index, ParamType.INTEGER);
                    } else if (val instanceof BigDecimal || val instanceof Double || val instanceof Float) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.DECIMAL);
                    } else if (val instanceof Boolean) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.BOOLEAN);
                    } else if (val instanceof UUID) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.UUID);
                    } else if (val instanceof Date || val instanceof LocalDate) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.DATE);
                    } else if (val instanceof Time || val instanceof LocalTime) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.TIME);
                    } else if (val instanceof Timestamp || val instanceof Instant
                            || val instanceof OffsetDateTime || val instanceof LocalDateTime
                            || val instanceof ZonedDateTime) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.TIMESTAMP);
                    } else if (val instanceof byte[]) {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.BYTES);
                    } else {
                        leadingWildcardParams.remove(index);
                        numericParams.remove(index);
                        paramTypes.put(index, ParamType.OTHER);
                    }
                }
                case "setNull" -> {
                    leadingWildcardParams.remove(index);
                    numericParams.remove(index);
                    paramTypes.remove(index);
                }
                default -> {
                    // Other parameter types do not affect hints.
                }
            }
        }
    }
}
