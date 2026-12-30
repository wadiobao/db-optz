package io.github.wadiobao.dboptz.bench;

import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import java.time.Duration;

/**
 * Measures approximate JVM retained heap footprint for {@link CachingSqlParser}'s Caffeine AST cache
 * across simple OLTP joins and complex multi-join/CTE queries at 1,000 and 10,000 distinct entries.
 */
public final class CacheMemoryEstimator {

    private CacheMemoryEstimator() {}

    /**
     * Runs heap footprint probes for simple and complex multi-join/CTE statements.
     *
     * @param args unused
     * @throws Exception if sleep during GC stabilization is interrupted
     */
    public static void main(String[] args) throws Exception {
        CachingSqlParser warmup = CachingSqlParser.create(
                new ParserConfig(100_000, Duration.ofSeconds(2), 16, Duration.ofMinutes(5)));
        warmup.parse("SELECT u.id, u.email FROM users u WHERE u.id = ?");
        warmup = null;

        measure("simple_join", 1_000, false);
        measure("complex_cte_multi_join", 1_000, true);
        measure("simple_join", 10_000, false);
    }

    private static void measure(String profile, int entries, boolean complex) throws InterruptedException {
        long before = settledUsedHeapBytes();
        long weightCap = Math.max(8_000_000L, entries * 4_000L);
        CachingSqlParser parser = CachingSqlParser.create(new ParserConfig(
                100_000, Duration.ofSeconds(2), weightCap, Duration.ofMinutes(30)));
        for (int i = 0; i < entries; i++) {
            String sql = complex
                    ? "WITH recent AS (SELECT o.id, o.user_id, o.tenant_id, o.total_cents FROM orders_" + (i % 25)
                            + " o WHERE o.tenant_id = " + i + " AND o.status = 'PAID') "
                            + "SELECT r.id, u.email, p.sku, r.total_cents FROM recent r "
                            + "JOIN users_" + (i % 50) + " u ON u.id = r.user_id AND u.tenant_id = r.tenant_id "
                            + "LEFT JOIN order_items_" + (i % 10) + " oi ON oi.order_id = r.id AND oi.tenant_id = r.tenant_id "
                            + "LEFT JOIN products p ON p.id = oi.product_id AND p.tenant_id = r.tenant_id "
                            + "WHERE r.total_cents >= 1000 ORDER BY r.id DESC LIMIT 50 OFFSET 0"
                    : "SELECT u.id, u.email, o.total_cents, o.status FROM users_" + (i % 50)
                            + " u JOIN orders_" + (i % 25) + " o ON o.user_id = u.id "
                            + "WHERE u.tenant_id = " + i + " AND o.status = ? ORDER BY o.created_at DESC LIMIT 20";
            parser.parse(sql);
        }
        long after = settledUsedHeapBytes();
        long deltaBytes = Math.max(0L, after - before);
        double deltaMb = deltaBytes / (1024.0 * 1024.0);
        double bytesPerEntry = (double) deltaBytes / entries;
        System.out.printf(
                "CACHE_FOOTPRINT profile=%s entries=%d retainedBytes=%d retainedMB=%.2f bytesPerEntry=%.1f loads=%d evictions=%d%n",
                profile, entries, deltaBytes, deltaMb, bytesPerEntry,
                parser.cacheStats().loadCount(), parser.cacheStats().evictionCount());
    }

    private static long settledUsedHeapBytes() throws InterruptedException {
        for (int i = 0; i < 4; i++) {
            System.gc();
            Thread.sleep(75);
        }
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }
}
