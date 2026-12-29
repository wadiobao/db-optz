package io.github.wadiobao.dboptz.jdbc.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.rule.lint.ImplicitTypeCastRule;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class ConnectionTransactionTrackerTest {

    @Test
    void detectsNPlusOneOncePerTransactionAndIgnoresBatchingAndPoolReuse() throws Exception {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                Clock.systemUTC(),
                false);
        TransactionMonitorConfig txCfg = new TransactionMonitorConfig(true, 5, Duration.ofSeconds(10), 100);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(
                stubDataSource(), engine, publisher, null, txCfg, Clock.systemUTC());

        // 1. 8 identical SELECTs in one connection -> emits LINT_N_PLUS_ONE exactly once
        try (Connection conn = proxy.getConnection()) {
            conn.setAutoCommit(false);
            for (int i = 0; i < 8; i++) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM users WHERE id = ?")) {
                    ps.setLong(1, i);
                    ps.executeQuery();
                }
            }
            conn.commit();
        }
        assertThat(recorder.findings()).extracting(Finding::ruleId).containsExactly("LINT_N_PLUS_ONE");

        // 2. addBatch() repeated 20 times -> NOT N+1
        recorder.clear();
        try (Connection conn = proxy.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT id FROM users WHERE id = ?")) {
            for (int i = 0; i < 20; i++) {
                ps.setLong(1, i);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        assertThat(recorder.findings()).isEmpty();
    }

    @Test
    void detectsLongAndIdleInTransactionAndSupportsEnforceMode() throws Exception {
        MutableClock clock = new MutableClock(1_000_000L);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of("GUARD_LONG_TRANSACTION", Mode.ENFORCE)),
                clock,
                false);
        TransactionMonitorConfig txCfg = new TransactionMonitorConfig(true, 50, Duration.ofSeconds(2), 5);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(
                stubDataSource(), engine, publisher, null, txCfg, clock);

        // Idle in transaction before commit -> emits warning on commit()
        try (Connection conn = proxy.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET name = ? WHERE id = ?")) {
                ps.setString(1, "alice");
                ps.setLong(2, 1L);
                ps.executeUpdate();
            }
            clock.advanceMillis(3_000L); // simulates slow external HTTP call while tx is open
            conn.commit();
        }
        assertThat(recorder.findings()).extracting(Finding::ruleId).contains("GUARD_LONG_TRANSACTION");

        // Mid-flight duration breach in ENFORCE mode blocks next statement
        recorder.clear();
        try (Connection conn = proxy.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM users WHERE id = ?")) {
                ps.setLong(1, 1L);
                ps.executeQuery();
                clock.advanceMillis(2_500L);
                assertThatThrownBy(ps::executeQuery)
                        .isInstanceOf(SqlGuardViolationException.class)
                        .hasMessageContaining("GUARD_LONG_TRANSACTION");
            }
        }
    }

    @Test
    void preparedStatementCapturesParamTypesForImplicitTypeCastRule() throws Exception {
        TableMetadata users = new TableMetadata(
                "public",
                "users",
                Map.of("phone", new ColumnMetadata("phone", "character varying(20)", false)),
                List.of("phone"),
                List.of(new IndexMetadata("idx_users_phone", "btree", List.of("phone"), Set.of(), false, false)));
        SchemaMetadata schema = (s, t) -> "users".equalsIgnoreCase(t) ? Optional.of(users) : Optional.empty();

        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new ImplicitTypeCastRule())),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                Clock.systemUTC(),
                false,
                schema);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(stubDataSource(), engine, publisher);

        try (Connection conn = proxy.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT phone FROM users WHERE phone = ?")) {
            ps.setLong(1, 84901234567L);
            ps.executeQuery();
        }

        assertThat(recorder.findings()).extracting(Finding::ruleId).containsExactly("LINT_IMPLICIT_TYPE_CAST");
    }

    private static DataSource stubDataSource() {
        ClassLoader cl = ConnectionTransactionTrackerTest.class.getClassLoader();
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "execute" -> Boolean.TRUE;
                    case "executeUpdate" -> 1;
                    case "executeBatch" -> new int[] {1};
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class},
                (p, m, a) -> "prepareStatement".equals(m.getName()) ? ps : null);
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
