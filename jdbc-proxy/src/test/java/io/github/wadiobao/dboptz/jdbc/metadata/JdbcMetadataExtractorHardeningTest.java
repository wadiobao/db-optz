package io.github.wadiobao.dboptz.jdbc.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Concurrency and cache-lifecycle regression tests for {@link JdbcMetadataExtractor} covering:
 * <ul>
 *   <li>Eviction from {@code pinnedTaggedEntries} when {@code @dboptz:*} tags are removed or tables dropped.</li>
 *   <li>Updating existing pinned entries in place when at {@code maxPinnedTaggedEntries} capacity.</li>
 *   <li>Per-key failure backoff when {@code loadTable} fails with a transient {@link SQLException}.</li>
 * </ul>
 */
class JdbcMetadataExtractorHardeningTest {

    @Test
    void evictsPinnedEntryWhenTagRemovedOrTableDroppedPreventingInfiniteReloadStorm() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        AtomicReference<Optional<TableMetadata>> currentTable = new AtomicReference<>(
                Optional.of(taggedTable("public", "customers", "pii")));

        MetadataDialect dialect = new MetadataDialect() {
            @Override
            public String dialectId() {
                return "stub";
            }

            @Override
            public boolean matches(String databaseProductName) {
                return true;
            }

            @Override
            public Optional<TableMetadata> loadTable(Connection connection, String schema, String table) {
                loads.incrementAndGet();
                return currentTable.get();
            }
        };

        try (JdbcMetadataExtractor extractor = new JdbcMetadataExtractor(
                stubDataSource(null),
                Duration.ofMillis(40),
                100,
                true,
                OptzCacheFactory.defaultFactory(),
                dialect,
                Duration.ofSeconds(5),
                10)) {

            // Cold miss triggers initial async load of tagged table
            assertThat(extractor.findTable("public", "customers")).isEmpty();
            awaitCondition(() -> extractor.findTable("public", "customers").isPresent());
            assertThat(extractor.findTable("public", "customers").orElseThrow().semanticTags())
                    .containsKey("pii");

            // Remove the semantic tag from the underlying table metadata
            currentTable.set(Optional.of(untaggedTable("public", "customers")));
            Thread.sleep(60);

            // Trigger stale-while-revalidate refresh; wait until untagged table is observed
            awaitCondition(() -> extractor.findTable("public", "customers")
                    .map(t -> t.semanticTags().isEmpty())
                    .orElse(false));

            // Subsequent lookups within the fresh TTL must NOT reload-storm
            int loadsAfterUntag = loads.get();
            for (int i = 0; i < 20; i++) {
                assertThat(extractor.findTable("public", "customers").orElseThrow().semanticTags()).isEmpty();
            }
            Thread.sleep(15);
            assertThat(loads.get()).isEqualTo(loadsAfterUntag);

            // Re-tag, wait for refresh, then drop table completely (Optional.empty())
            currentTable.set(Optional.of(taggedTable("public", "customers", "pii")));
            Thread.sleep(60);
            awaitCondition(() -> extractor.findTable("public", "customers")
                    .map(t -> t.semanticTags().containsKey("pii"))
                    .orElse(false));

            currentTable.set(Optional.empty());
            Thread.sleep(60);
            awaitCondition(() -> extractor.findTable("public", "customers").isEmpty());

            int loadsAfterDrop = loads.get();
            for (int i = 0; i < 20; i++) {
                assertThat(extractor.findTable("public", "customers")).isEmpty();
            }
            Thread.sleep(15);
            assertThat(loads.get()).isEqualTo(loadsAfterDrop);
        }
    }

    @Test
    void refreshesExistingPinnedKeysEvenAtMaxPinnedCapacityWithoutReloadStorm() throws Exception {
        AtomicInteger loadsForT1 = new AtomicInteger();
        AtomicReference<String> t1Tag = new AtomicReference<>("pii");

        MetadataDialect dialect = new MetadataDialect() {
            @Override
            public String dialectId() {
                return "stub";
            }

            @Override
            public boolean matches(String databaseProductName) {
                return true;
            }

            @Override
            public Optional<TableMetadata> loadTable(Connection connection, String schema, String table) {
                if ("t1".equals(table)) {
                    loadsForT1.incrementAndGet();
                    return Optional.of(taggedTable("public", "t1", t1Tag.get()));
                }
                return Optional.of(taggedTable("public", table, "ledger"));
            }
        };

        // Capacity of 2 pinned entries (canonical keys public:t1 and public:t2 fill it to max)
        try (JdbcMetadataExtractor extractor = new JdbcMetadataExtractor(
                stubDataSource(null),
                Duration.ofMillis(40),
                100,
                true,
                OptzCacheFactory.defaultFactory(),
                dialect,
                Duration.ofSeconds(5),
                2)) {

            extractor.findTable("public", "t1");
            extractor.findTable("public", "t2");
            awaitCondition(() -> extractor.findTable("public", "t1").isPresent()
                    && extractor.findTable("public", "t2").isPresent());

            // Update t1's tag after TTL expires while pinnedTaggedEntries is already at max capacity (2)
            t1Tag.set("tenant");
            Thread.sleep(60);

            awaitCondition(() -> extractor.findTable("public", "t1")
                    .map(t -> t.semanticTags().containsKey("tenant"))
                    .orElse(false));

            // Timestamp was updated in-place -> subsequent reads within TTL must NOT reload-storm
            int countAfterRefresh = loadsForT1.get();
            for (int i = 0; i < 20; i++) {
                assertThat(extractor.findTable("public", "t1").orElseThrow().semanticTags())
                        .containsKey("tenant");
            }
            Thread.sleep(15);
            assertThat(loadsForT1.get()).isEqualTo(countAfterRefresh);
        }
    }

    @Test
    void backsOffPerKeyAfterTransientDbErrorAndRecoversAfterBackoffWindow() throws Exception {
        AtomicInteger connectionAttempts = new AtomicInteger();
        AtomicBoolean failDb = new AtomicBoolean(true);

        MetadataDialect dialect = new MetadataDialect() {
            @Override
            public String dialectId() {
                return "stub";
            }

            @Override
            public boolean matches(String databaseProductName) {
                return true;
            }

            @Override
            public Optional<TableMetadata> loadTable(Connection connection, String schema, String table) {
                return Optional.of(untaggedTable("public", table));
            }
        };

        DataSource flakyDs = stubDataSource(() -> {
            connectionAttempts.incrementAndGet();
            if (failDb.get()) {
                throw new SQLException("simulated transient DB outage");
            }
        });

        try (JdbcMetadataExtractor extractor = new JdbcMetadataExtractor(
                flakyDs,
                Duration.ofMinutes(5),
                100,
                true,
                OptzCacheFactory.defaultFactory(),
                dialect,
                Duration.ofMillis(120),
                10)) {

            // First call triggers async load which fails -> sets 120ms backoff
            assertThat(extractor.findTable("public", "orders")).isEmpty();
            awaitCondition(() -> connectionAttempts.get() >= 1);
            Thread.sleep(25);

            // Rapidly hammering findTable during the backoff window must NOT trigger extra DB calls
            for (int i = 0; i < 50; i++) {
                assertThat(extractor.findTable("public", "orders")).isEmpty();
            }
            Thread.sleep(20);
            assertThat(connectionAttempts.get()).isEqualTo(1);

            // Restore DB and wait for backoff to expire -> next call retries and caches metadata
            failDb.set(false);
            Thread.sleep(120);
            awaitCondition(() -> extractor.findTable("public", "orders").isPresent());
            assertThat(extractor.findTable("public", "orders").orElseThrow().tableName()).isEqualTo("orders");
        }
    }

    @FunctionalInterface
    private interface ConnectionHook {
        void onGetConnection() throws SQLException;
    }

    private static DataSource stubDataSource(ConnectionHook hook) {
        ClassLoader cl = JdbcMetadataExtractorHardeningTest.class.getClassLoader();
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class}, (p, m, a) -> null);
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class}, (p, m, a) -> {
                    if ("getConnection".equals(m.getName())) {
                        if (hook != null) {
                            hook.onGetConnection();
                        }
                        return conn;
                    }
                    return null;
                });
    }

    private static TableMetadata taggedTable(String schema, String name, String tag) {
        return new TableMetadata(
                schema,
                name,
                Map.of("id", new ColumnMetadata("id", "bigint", false)),
                List.of("id"),
                List.of(),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                Map.of(tag, "true"));
    }

    private static TableMetadata untaggedTable(String schema, String name) {
        return new TableMetadata(
                schema,
                name,
                Map.of("id", new ColumnMetadata("id", "bigint", false)),
                List.of("id"),
                List.of(),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                Map.of());
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
