package io.github.wadiobao.dboptz.bench;

import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import java.time.Duration;

/**
 * Measures approximate JVM retained heap footprint for {@link CachingSqlParser}'s Caffeine AST cache
 * at common production working-set sizes (1,000 and 10,000 distinct statements).
 */
public final class CacheMemoryEstimator {

    private CacheMemoryEstimator() {}

    /**
     * Runs heap footprint probes for 1,000 and 10,000 cached SQL statements and prints results.
     *
     * @param args unused
     * @throws Exception if sleep during GC stabilization is interrupted
     */
    public static void main(String[] args) throws Exception {
        // Warm up JSqlParser classloading before taking heap baselines.
        CachingSqlParser warmup = CachingSqlParser.create(new ParserConfig(100_000, Duration.ofSeconds(2), 16, Duration.ofMinutes(5)));
        warmup.parse("SELECT u.id, u.email FROM users u WHERE u.id = ?");
        warmup = null;

        measure(1_000);
        measure(10_000);
    }

    private static void measure(int entries) throws InterruptedException {
        long before = settledUsedHeapBytes();
        CachingSqlParser parser = CachingSqlParser.create(new ParserConfig(
                100_000, Duration.ofSeconds(2), Math.max(8_000_000L, entries * 500L), Duration.ofMinutes(30)));
        for (int i = 0; i < entries; i++) {
            String sql = "SELECT u.id, u.email, o.total_cents, o.status FROM users_" + (i % 50)
                    + " u JOIN orders_" + (i % 25) + " o ON o.user_id = u.id "
                    + "WHERE u.tenant_id = " + i + " AND o.status = ? ORDER BY o.created_at DESC LIMIT 20";
            parser.parse(sql);
        }
        long after = settledUsedHeapBytes();
        long deltaBytes = Math.max(0L, after - before);
        double deltaMb = deltaBytes / (1024.0 * 1024.0);
        double bytesPerEntry = (double) deltaBytes / entries;
        System.out.printf(
                "CACHE_FOOTPRINT entries=%d retainedBytes=%d retainedMB=%.2f bytesPerEntry=%.1f loads=%d evictions=%d%n",
                entries, deltaBytes, deltaMb, bytesPerEntry,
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
