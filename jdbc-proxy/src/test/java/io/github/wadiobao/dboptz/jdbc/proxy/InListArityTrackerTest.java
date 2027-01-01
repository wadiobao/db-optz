package io.github.wadiobao.dboptz.jdbc.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class InListArityTrackerTest {

    @Test
    void normalizesFlatInListsWithoutTouchingSubqueriesOrStringLiterals() {
        assertThat(InListArityTracker.normalizeInLists("SELECT * FROM orders WHERE id IN (?, ?, ?)"))
                .isEqualTo("SELECT * FROM orders WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists("SELECT * FROM orders WHERE id IN (1, 2, 3, 4)"))
                .isEqualTo("SELECT * FROM orders WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists("SELECT * FROM orders WHERE note = 'x IN (1, 2)' AND id IN (?, ?)"))
                .isEqualTo("SELECT * FROM orders WHERE note = 'x IN (1, 2)' AND id IN (?)");
        assertThat(InListArityTracker.normalizeInLists("SELECT * FROM orders WHERE id IN (SELECT id FROM t)"))
                .isEqualTo("SELECT * FROM orders WHERE id IN (SELECT id FROM t)");
        assertThat(InListArityTracker.normalizeInLists("SELECT /* in (1, 2) */ * FROM orders WHERE id IN (?, ?) -- in (3, 4)\n"))
                .isEqualTo("SELECT /* in (1, 2) */ * FROM orders WHERE id IN (?) -- in (3, 4)\n");
    }

    @Test
    void triggersAtTenDistinctAritiesDeduplicatesWithinWindowAndResetsAfterWindow() throws Exception {
        AtomicLong nowMillis = new AtomicLong(1_000_000L);
        Clock clock = new MutableClock(nowMillis);

        List<Finding> published = new ArrayList<>();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(published::add));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                clock,
                false);

        SmartDataSourceProxy proxy = new SmartDataSourceProxy(
                stubDataSource(), engine, publisher, null, TransactionMonitorConfig.disabled(), clock, false);

        // Execute 9 distinct arities -> below threshold of 10
        try (Connection c = proxy.getConnection()) {
            for (int arity = 1; arity <= 9; arity++) {
                try (PreparedStatement ps = c.prepareStatement(inQuery(arity))) {
                    ps.executeQuery();
                }
            }
        }
        assertThat(published).isEmpty();

        // 10th distinct arity -> fires LINT_PLAN_CACHE_IN_LIST_THRASHING
        try (Connection c = proxy.getConnection();
             PreparedStatement ps = c.prepareStatement(inQuery(10))) {
            ps.executeQuery();
        }
        assertThat(published).hasSize(1);
        assertThat(published.get(0).ruleId()).isEqualTo(InListArityTracker.RULE_IN_LIST_THRASHING);
        assertThat(published.get(0).severity()).isEqualTo(Severity.WARN);
        assertThat(published.get(0).suggestion()).contains("in_clause_parameter_padding");

        // 11th distinct arity in the same 60s window -> deduplicated
        try (Connection c = proxy.getConnection();
             PreparedStatement ps = c.prepareStatement(inQuery(11))) {
            ps.executeQuery();
        }
        assertThat(published).hasSize(1);

        // Advance past 60s window and execute 10 distinct arities again -> fires once more
        nowMillis.addAndGet(65_000L);
        try (Connection c = proxy.getConnection()) {
            for (int arity = 1; arity <= 10; arity++) {
                try (PreparedStatement ps = c.prepareStatement(inQuery(arity))) {
                    ps.executeQuery();
                }
            }
        }
        assertThat(published).hasSize(2);
    }

    @Test
    void doesNotTriggerOnRepeatedIdenticalArityOrWhenRuleIsOffOrBypassed() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(2_000_000L), ZoneId.of("UTC"));
        List<Finding> published = new ArrayList<>();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(published::add));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                clock,
                false);

        DataSource delegateDs = stubDataSource();
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(
                delegateDs, engine, publisher, null, TransactionMonitorConfig.disabled(), clock, false);

        // Same padded arity (e.g. 8) executed 30 times -> distinct arities = 1 -> never fires
        try (Connection c = proxy.getConnection()) {
            for (int i = 0; i < 30; i++) {
                try (PreparedStatement ps = c.prepareStatement(inQuery(8))) {
                    ps.executeQuery();
                }
            }
        }
        assertThat(published).isEmpty();

        // Bypassed -> never fires
        OptzBypass.suppressRules(List.of(InListArityTracker.RULE_IN_LIST_THRASHING), "unit-test", () -> {
            try (Connection c = proxy.getConnection()) {
                for (int arity = 1; arity <= 12; arity++) {
                    try (PreparedStatement ps = c.prepareStatement(inQuery(arity))) {
                        ps.executeQuery();
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return null;
        });
        assertThat(published).isEmpty();

        // Mode.OFF -> never fires
        RuleEngine offEngine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of(InListArityTracker.RULE_IN_LIST_THRASHING, Mode.OFF)),
                clock,
                false);
        SmartDataSourceProxy offProxy = new SmartDataSourceProxy(
                delegateDs, offEngine, publisher, null, TransactionMonitorConfig.disabled(), clock, false);
        try (Connection c = offProxy.getConnection()) {
            for (int arity = 1; arity <= 12; arity++) {
                try (PreparedStatement ps = c.prepareStatement(inQuery(arity))) {
                    ps.executeQuery();
                }
            }
        }
        assertThat(published).isEmpty();
    }

    @Test
    void normalizeHandlesPostgresDollarQuotesEscapedStringsDoubleQuotesCommentsAndLargeArityOverflow() {
        // H10: PG $$...$$, $tag$...$tag$, E'...', "..." and comments inside IN (...)
        assertThat(InListArityTracker.normalizeInLists(
                "SELECT $$it's$$, id FROM t WHERE id IN (1, 2, 3)"))
                .isEqualTo("SELECT $$it's$$, id FROM t WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists(
                "SELECT $tag$don't$tag$, id FROM t WHERE id IN (?, ?)"))
                .isEqualTo("SELECT $tag$don't$tag$, id FROM t WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists(
                "SELECT E'it\\'s', id FROM t WHERE id IN (1, 2, 3)"))
                .isEqualTo("SELECT E'it\\'s', id FROM t WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists(
                "SELECT \"col'name\" FROM t WHERE id IN (/* c */ 1, 2)"))
                .isEqualTo("SELECT \"col'name\" FROM t WHERE id IN (?)");
        assertThat(InListArityTracker.normalizeInLists(
                "SELECT id FROM t WHERE id IN (/* c */ SELECT id FROM other)"))
                .isEqualTo("SELECT id FROM t WHERE id IN (/* c */ SELECT id FROM other)");

        // L2: Distinct arities > 128 (e.g. 130..139) are tracked distinctly rather than collapsing to bit 127
        Clock clock = Clock.fixed(Instant.ofEpochMilli(3_000_000L), ZoneId.of("UTC"));
        List<Finding> published = new ArrayList<>();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(published::add));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                clock,
                false);
        InListArityTracker tracker = new InListArityTracker(engine, publisher, clock, 5, 60_000L);
        CachingSqlParser parser = CachingSqlParser.create(ParserConfig.defaults());
        for (int arity = 130; arity < 135; arity++) {
            String sql = inQuery(arity);
            tracker.observe(sql, parser.parse(sql), "fp-large-" + arity);
        }
        assertThat(published).hasSize(1);
        assertThat(published.get(0).ruleId()).isEqualTo(InListArityTracker.RULE_IN_LIST_THRASHING);
    }

    private static DataSource stubDataSource() {
        PreparedStatement stubPs = (PreparedStatement) Proxy.newProxyInstance(
                InListArityTrackerTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> defaultReturn(method.getReturnType()));
        Connection stubConn = (Connection) Proxy.newProxyInstance(
                InListArityTrackerTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return stubPs;
                    }
                    if ("getAutoCommit".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    return defaultReturn(method.getReturnType());
                });
        return (DataSource) Proxy.newProxyInstance(
                InListArityTrackerTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> "getConnection".equals(method.getName())
                        ? stubConn : defaultReturn(method.getReturnType()));
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }

    private static String inQuery(int arity) {
        StringBuilder sb = new StringBuilder("SELECT id FROM orders WHERE id IN (");
        for (int i = 0; i < arity; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        sb.append(')');
        return sb.toString();
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(AtomicLong millis) {
            this.millis = millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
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
