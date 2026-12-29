package io.github.wadiobao.dboptz.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rule.guard.ReadOnlyGuardRule;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;

/**
 * Verifies architectural independence SPIs: custom {@link SqlParserBackend}, custom
 * {@link OptzCacheFactory}, {@link SemanticTagParser}, and single-pass {@link QueryScopeInfo} /
 * {@link QueryComplexity} AST extraction.
 */
class CustomSpiPluggabilityTest {

    @Test
    void ruleEngineRunsWithCustomParserBackendAndCustomMapCacheWithoutJSqlParserOrCaffeine() {
        AtomicInteger backendInvocations = new AtomicInteger();
        SqlParserBackend fakePgQueryBackend = new SqlParserBackend() {
            @Override
            public String name() {
                return "pg_query_stub";
            }

            @Override
            public SqlStatementInfo parseUncached(String sql, String fingerprint, ParserConfig config) {
                backendInvocations.incrementAndGet();
                boolean isWrite = sql.trim().toUpperCase().startsWith("DELETE");
                Effects effects = isWrite
                        ? new Effects(false, false, true, false, false, false, false, Set.of())
                        : new Effects(true, true, false, false, false, false, false, Set.of());
                StatementInfo stmt = new StatementInfo(
                        isWrite ? StatementKind.DELETE : StatementKind.SELECT,
                        Set.of("accounts"),
                        true, false, false, effects);
                return new SqlStatementInfo(ParseStatus.OK, List.of(stmt), null, false, fingerprint);
            }
        };

        OptzCacheFactory mapCacheFactory = new InMemoryMapCacheFactory();
        CachingSqlParser parser = new CachingSqlParser(ParserConfig.defaults(), fakePgQueryBackend, mapCacheFactory);
        assertThat(parser.backendName()).isEqualTo("pg_query_stub");

        RuleEngine engine = new RuleEngine(
                parser,
                new RuleRegistry(List.of(new ReadOnlyGuardRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);

        assertThat(engine.evaluate("SELECT 1 FROM accounts").allowed()).isTrue();
        assertThat(engine.evaluate("SELECT 1 FROM accounts").allowed()).isTrue(); // cache hit
        Outcome blocked = engine.evaluate("DELETE FROM accounts WHERE id = 1");
        assertThat(blocked.allowed()).isFalse();
        assertThat(backendInvocations.get()).isEqualTo(2);
        assertThat(parser.cacheStats().hitCount()).isEqualTo(1L);
        assertThat(parser.cacheStats().missCount()).isEqualTo(2L);
    }

    @Test
    void semanticTagParserHandlesFlagsArgumentsAndLongCommentsSafely() {
        Map<String, String> tags = SemanticTagParser.parse(
                "Tenant invoice table @sqloptz:tenant-scoped(org_id) @sqloptz:append-only @SQLOPTZ:PHI");
        assertThat(tags)
                .containsEntry("tenant-scoped", "org_id")
                .containsEntry("append-only", "")
                .containsEntry("phi", "");

        assertThat(SemanticTagParser.parse("regular comment without annotations")).isEmpty();
        assertThat(SemanticTagParser.parse(null)).isEmpty();
        assertThat(SemanticTagParser.parse("x".repeat(20_000) + "@sqloptz:pii")).isEmpty();
        // M-4: Reject spaces/commas inside tag arguments
        assertThat(SemanticTagParser.parse("@sqloptz:tenant-scoped(a, b)")).containsEntry("tenant-scoped", "");

        // M-1: RulePackConfig.getBoolean rejects typos ("yes", "1", "ture") instead of failing open
        RulePackConfig badCfg = new RulePackConfig(Map.of("require-limit", "yes", "enabled", "ture"));
        assertThatThrownBy(() -> badCfg.getBoolean("require-limit", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> badCfg.getBoolean("enabled", true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void statementAnalyzerExtractsScopesComplexityAndRowLocksInSinglePass() {
        SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());

        StatementInfo complex = parser.parse("""
                WITH RECURSIVE tree AS (
                    SELECT id, parent_id FROM categories WHERE tenant_id = ?
                    UNION ALL
                    SELECT c.id, c.parent_id FROM categories c JOIN tree t ON c.parent_id = t.id
                )
                SELECT t.id FROM tree t CROSS JOIN tags tg
                WHERE t.id IN (SELECT item_id FROM items WHERE active = true)
                LIMIT 250 FOR UPDATE SKIP LOCKED
                """).statements().get(0);

        QueryComplexity c = complex.complexity();
        assertThat(c.hasRecursiveCte()).isTrue();
        assertThat(c.cteCount()).isEqualTo(1);
        assertThat(c.hasCartesianJoin()).isTrue();
        assertThat(c.joinCount()).isGreaterThanOrEqualTo(2);
        assertThat(c.maxSubqueryDepth()).isGreaterThanOrEqualTo(1);
        assertThat(c.maxLimit()).isEqualTo(250L);
        assertThat(c.hasRowLock()).isTrue();
        assertThat(c.hasNowaitOrSkipLocked()).isTrue();

        // Check conjunctive vs OR scope extraction
        StatementInfo orBypass = parser.parse(
                "SELECT id FROM orders WHERE tenant_id = ? OR status = 'PUBLIC'").statements().get(0);
        assertThat(orBypass.scopes()).hasSize(1);
        QueryScopeInfo scope = orBypass.scopes().get(0);
        assertThat(scope.tables()).containsExactly("orders");
        assertThat(scope.conjunctiveEqualityColumns()).isEmpty();
    }

    private static final class InMemoryMapCacheFactory implements OptzCacheFactory {
        @Override
        public <K, V> OptzCache<K, V> createSizeBounded(
                long maxSize, Duration expireAfterWrite, boolean recordStats) {
            return new MapCache<>();
        }

        @Override
        public <K, V> OptzCache<K, V> createWeightBounded(
                long maxWeight, ToIntFunction<K> keyWeigher, Duration expireAfterAccess, boolean recordStats) {
            return new MapCache<>();
        }
    }

    private static final class MapCache<K, V> implements OptzCache<K, V> {
        private final ConcurrentHashMap<K, V> map = new ConcurrentHashMap<>();
        private final AtomicInteger hits = new AtomicInteger();
        private final AtomicInteger misses = new AtomicInteger();

        @Override
        public V getIfPresent(K key) {
            V v = map.get(key);
            if (v != null) {
                hits.incrementAndGet();
            } else {
                misses.incrementAndGet();
            }
            return v;
        }

        @Override
        public V get(K key, Function<? super K, ? extends V> loader) {
            V existing = map.get(key);
            if (existing != null) {
                hits.incrementAndGet();
                return existing;
            }
            misses.incrementAndGet();
            return map.computeIfAbsent(key, loader);
        }

        @Override
        public void put(K key, V value) {
            map.put(key, value);
        }

        @Override
        public boolean putIfAbsent(K key, V value) {
            return map.putIfAbsent(key, value) == null;
        }

        @Override
        public void invalidate(K key) {
            map.remove(key);
        }

        @Override
        public void invalidateAll() {
            map.clear();
        }

        @Override
        public CacheStatsSnapshot stats() {
            return new CacheStatsSnapshot(hits.get(), misses.get(), misses.get(), 0L);
        }
    }
}
