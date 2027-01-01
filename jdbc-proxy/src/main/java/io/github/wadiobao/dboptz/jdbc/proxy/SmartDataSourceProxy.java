package io.github.wadiobao.dboptz.jdbc.proxy;

import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.util.Objects;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * JDBC {@link DataSource} wrapper that intercepts every {@link Connection}, {@link java.sql.Statement},
 * {@link java.sql.PreparedStatement}, {@link java.sql.CallableStatement}, batch execution, and
 * transaction lifecycle through a {@link RuleEngine} and optional {@link TransactionMonitorConfig}.
 *
 * <p>Statements blocked by an enforcing {@link io.github.wadiobao.dboptz.kernel.api.RuleCategory#GUARD}
 * rule throw {@link io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException} (a subclass of
 * {@link SQLException}) <em>before</em> reaching the database driver.
 *
 * @since 0.1.0
 */
public final class SmartDataSourceProxy implements DataSource {

    private final DataSource delegate;
    private final RuleEngine engine;
    private final FindingPublisher publisher;
    private final AsyncExplainAnalyzer explainAnalyzer;
    private final TransactionMonitorConfig transactionMonitorConfig;
    private final Clock clock;
    private final boolean allowVendorUnwrap;
    private final InListArityTracker inListArityTracker;

    /**
     * Creates a proxy without a {@link FindingPublisher} (blocking still throws exceptions).
     *
     * @param delegate underlying data source; never {@code null}
     * @param engine   rule engine used to evaluate SQL statements; never {@code null}
     */
    public SmartDataSourceProxy(DataSource delegate, RuleEngine engine) {
        this(delegate, engine, null, null, TransactionMonitorConfig.disabled(), Clock.systemUTC());
    }

    /**
     * Creates a proxy with a {@link FindingPublisher} to deliver findings to logs and listeners.
     *
     * @param delegate  underlying data source; never {@code null}
     * @param engine    rule engine used to evaluate SQL statements; never {@code null}
     * @param publisher optional finding publisher; may be {@code null}
     */
    public SmartDataSourceProxy(DataSource delegate, RuleEngine engine, FindingPublisher publisher) {
        this(delegate, engine, publisher, null, TransactionMonitorConfig.disabled(), Clock.systemUTC());
    }

    /**
     * Creates a proxy with optional {@link FindingPublisher} and {@link AsyncExplainAnalyzer}.
     *
     * @param delegate        underlying data source; never {@code null}
     * @param engine          rule engine used to evaluate SQL statements; never {@code null}
     * @param publisher       optional finding publisher; may be {@code null}
     * @param explainAnalyzer optional async EXPLAIN analyzer; may be {@code null}
     */
    public SmartDataSourceProxy(
            DataSource delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer) {
        this(delegate, engine, publisher, explainAnalyzer, TransactionMonitorConfig.disabled(), Clock.systemUTC());
    }

    /**
     * Creates a proxy with optional {@link FindingPublisher}, {@link AsyncExplainAnalyzer}, and
     * {@link TransactionMonitorConfig} for N+1 and long-transaction detection.
     *
     * @param delegate                 underlying data source; never {@code null}
     * @param engine                   rule engine used to evaluate SQL statements; never {@code null}
     * @param publisher                optional finding publisher; may be {@code null}
     * @param explainAnalyzer          optional async EXPLAIN analyzer; may be {@code null}
     * @param transactionMonitorConfig transaction/N+1 monitor configuration; {@code null} disables
     * @since 0.3.0
     */
    public SmartDataSourceProxy(
            DataSource delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig transactionMonitorConfig) {
        this(delegate, engine, publisher, explainAnalyzer, transactionMonitorConfig, Clock.systemUTC(), false);
    }

    /**
     * Creates a proxy with optional {@link FindingPublisher}, {@link AsyncExplainAnalyzer},
     * {@link TransactionMonitorConfig}, and explicit control over vendor {@code unwrap()} /
     * {@code isWrapperFor()} delegation.
     *
     * @param delegate                 underlying data source; never {@code null}
     * @param engine                   rule engine used to evaluate SQL statements; never {@code null}
     * @param publisher                optional finding publisher; may be {@code null}
     * @param explainAnalyzer          optional async EXPLAIN analyzer; may be {@code null}
     * @param transactionMonitorConfig transaction/N+1 monitor configuration; {@code null} disables
     * @param allowVendorUnwrap        when {@code false} (recommended default), blocks unwrapping to
     *                                 vendor/driver types not satisfied by the proxy itself
     * @since 0.5.0
     */
    public SmartDataSourceProxy(
            DataSource delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig transactionMonitorConfig,
            boolean allowVendorUnwrap) {
        this(delegate, engine, publisher, explainAnalyzer, transactionMonitorConfig, Clock.systemUTC(),
                allowVendorUnwrap);
    }

    SmartDataSourceProxy(
            DataSource delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig transactionMonitorConfig,
            Clock clock) {
        this(delegate, engine, publisher, explainAnalyzer, transactionMonitorConfig, clock, false);
    }

    SmartDataSourceProxy(
            DataSource delegate,
            RuleEngine engine,
            FindingPublisher publisher,
            AsyncExplainAnalyzer explainAnalyzer,
            TransactionMonitorConfig transactionMonitorConfig,
            Clock clock,
            boolean allowVendorUnwrap) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.publisher = publisher;
        this.explainAnalyzer = explainAnalyzer;
        this.transactionMonitorConfig = transactionMonitorConfig == null
                ? TransactionMonitorConfig.disabled()
                : transactionMonitorConfig;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.allowVendorUnwrap = allowVendorUnwrap;
        this.inListArityTracker = publisher != null ? new InListArityTracker(engine, publisher, clock) : null;
    }

    /**
     * Returns whether vendor {@code unwrap()} / {@code isWrapperFor()} delegation is enabled.
     *
     * @return {@code true} only if explicitly opted in
     */
    public boolean isAllowVendorUnwrap() {
        return allowVendorUnwrap;
    }

    /**
     * Returns the underlying unwrapped {@link DataSource}.
     *
     * @return the delegate data source
     */
    public DataSource delegate() {
        return delegate;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return JdbcProxyHandlers.wrapConnection(
                delegate.getConnection(),
                engine, publisher, explainAnalyzer, transactionMonitorConfig, clock, allowVendorUnwrap,
                inListArityTracker);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return JdbcProxyHandlers.wrapConnection(
                delegate.getConnection(username, password),
                engine, publisher, explainAnalyzer, transactionMonitorConfig, clock, allowVendorUnwrap,
                inListArityTracker);
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return delegate.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        delegate.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        delegate.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return delegate.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        Objects.requireNonNull(iface, "iface");
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        if (allowVendorUnwrap) {
            return delegate.unwrap(iface);
        }
        throw new SQLException("Unwrapping SmartDataSourceProxy to " + iface.getName()
                + " is blocked to prevent bypassing db-optz guards (enable allowVendorUnwrap to opt in)");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        Objects.requireNonNull(iface, "iface");
        if (iface.isInstance(this)) {
            return true;
        }
        return allowVendorUnwrap && delegate.isWrapperFor(iface);
    }
}
