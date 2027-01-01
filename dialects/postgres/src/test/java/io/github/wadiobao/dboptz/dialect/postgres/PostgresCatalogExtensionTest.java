package io.github.wadiobao.dboptz.dialect.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PostgresCatalogExtensionTest {

    @Test
    void postgresJoinTypeCompatibilityAllowsIntPromotionAndTextCoercion() {
        PostgresDialect dialect = PostgresDialect.INSTANCE;

        // Safe in PG 15-17 (cross-type integer_ops & binary-coercible text)
        assertThat(dialect.areIncompatibleJoinTypes("integer", "bigint")).isFalse();
        assertThat(dialect.areIncompatibleJoinTypes("int4", "int8")).isFalse();
        assertThat(dialect.areIncompatibleJoinTypes("smallint", "bigint")).isFalse();
        assertThat(dialect.areIncompatibleJoinTypes("character varying(64)", "text")).isFalse();
        assertThat(dialect.areIncompatibleJoinTypes("varchar(32)", "citext")).isFalse();

        // Incompatible cross-family joins (index-breaking implicit casts)
        assertThat(dialect.areIncompatibleJoinTypes("character varying(64)", "bigint")).isTrue();
        assertThat(dialect.areIncompatibleJoinTypes("text", "integer")).isTrue();
        assertThat(dialect.areIncompatibleJoinTypes("text", "uuid")).isTrue();
        assertThat(dialect.areIncompatibleJoinTypes("bigint", "uuid")).isTrue();
        assertThat(dialect.areIncompatibleJoinTypes("text", "timestamp with time zone")).isTrue();
        assertThat(dialect.areIncompatibleJoinTypes("boolean", "integer")).isTrue();
    }

    @Test
    void parsesPgArrayTextAndHashesMcvWithoutRetainingRawLiterals() throws Exception {
        List<String> parsed = PostgresMetadataDialect.parsePgArrayText("{PENDING,\"IN PROGRESS\",\"A,B\",NULL}");
        assertThat(parsed).containsExactly("PENDING", "IN PROGRESS", "A,B", null);

        Array freqs = stubArray(new Float[]{0.02f, 0.03f, 0.90f, 0.05f});

        Map<String, Double> hashed = PostgresMetadataDialect.parseHashedMcvFreqs(
                "{PENDING,\"IN PROGRESS\",\"A,B\",NULL}", freqs);

        assertThat(hashed).hasSize(3);
        assertThat(hashed.keySet()).doesNotContain("PENDING", "IN PROGRESS", "A,B");
        assertThat(hashed.get(Fingerprints.hash("PENDING"))).isCloseTo(0.02, org.assertj.core.data.Offset.offset(1e-5));
        assertThat(hashed.get(Fingerprints.hash("IN PROGRESS")))
                .isCloseTo(0.03, org.assertj.core.data.Offset.offset(1e-5));

        // Oversized MCV element (> 4096 chars) is dropped safely to bound RAM
        String giant = "x".repeat(5_000);
        List<String> bounded = PostgresMetadataDialect.parsePgArrayText("{OK,\"" + giant + "\",DONE}");
        assertThat(bounded).containsExactly("OK", null, "DONE");
    }

    @Test
    void loadTableExtractsIncludeColumnsIndoptionOpclassNullsNotDistinctPartitionedAndStats() throws Exception {
        DatabaseMetaData dbMeta = (DatabaseMetaData) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{DatabaseMetaData.class},
                (proxy, method, args) -> "getDatabaseMajorVersion".equals(method.getName()) ? 16 : null);

        PreparedStatement psTable = stubPs(stubRows(List.<Object[]>of(
                new Object[]{42L, "public", "events", 250_000L, 250_000L, 10L, null, Boolean.TRUE})));

        PreparedStatement psCols = stubPs(stubRows(List.of(
                new Object[]{"status", "text", Boolean.FALSE, null},
                new Object[]{"payload", "jsonb", Boolean.TRUE, null})));

        Array freqs = stubArray(new Float[]{0.01f, 0.99f});
        PreparedStatement psStats = stubPs(stubRows(List.of(
                new Object[]{"status", 8, "{PENDING,DONE}", freqs},
                new Object[]{"payload", 2048, null, null})));

        PreparedStatement psIdx = stubPs(stubRows(List.of(
                // Key col status DESC (opclass text_pattern_ops, nullsNotDistinct=true)
                new Object[]{"idx_events_status_inc", "btree", Boolean.TRUE, Boolean.FALSE,
                        1L, (short) 1, "status", Boolean.FALSE, Boolean.TRUE, Boolean.TRUE,
                        "text_pattern_ops", Boolean.TRUE},
                // INCLUDE col payload (is_key=false)
                new Object[]{"idx_events_status_inc", "btree", Boolean.TRUE, Boolean.FALSE,
                        2L, (short) 2, "payload", Boolean.FALSE, Boolean.FALSE, Boolean.FALSE,
                        null, Boolean.TRUE})));

        PreparedStatement psFk = stubPs(stubRows(List.of()));

        PreparedStatement psWorkMem = stubPs(stubRows(List.<Object[]>of(
                new Object[]{4_194_304L})));

        Connection conn = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("getMetaData".equals(method.getName())) {
                        return dbMeta;
                    }
                    if ("prepareStatement".equals(method.getName()) && args != null && args[0] instanceof String sql) {
                        if (sql.contains("work_mem")) {
                            return psWorkMem;
                        }
                        if (sql.contains("pg_stats")) {
                            return psStats;
                        }
                        if (sql.contains("pg_index")) {
                            return psIdx;
                        }
                        if (sql.contains("pg_constraint")) {
                            return psFk;
                        }
                        if (sql.contains("pg_attribute")) {
                            return psCols;
                        }
                        return psTable;
                    }
                    return null;
                });

        assertThat(PostgresMetadataDialect.INSTANCE.queryWorkMemBytes(conn)).isEqualTo(4_194_304L);

        Optional<TableMetadata> loaded = PostgresMetadataDialect.INSTANCE.loadTable(conn, "public", "events");
        assertThat(loaded).isPresent();
        TableMetadata tm = loaded.get();
        assertThat(tm.partitioned()).isTrue();

        ColumnMetadata status = tm.columns().get("status");
        assertThat(status.avgWidth()).isEqualTo(8);
        assertThat(status.mostCommonValueFrequencyForHash(Fingerprints.hash("PENDING")))
                .isCloseTo(0.01, org.assertj.core.data.Offset.offset(1e-5));
        assertThat(tm.columns().get("payload").avgWidth()).isEqualTo(2048);

        assertThat(tm.indexes()).hasSize(1);
        IndexMetadata idx = tm.indexes().get(0);
        assertThat(idx.columns()).containsExactly("status");
        assertThat(idx.includedColumns()).containsExactly("payload");
        assertThat(idx.coversColumn("payload")).isTrue();
        assertThat(idx.isKeyDescending(0)).isTrue();
        assertThat(idx.hasOperatorClass("text_pattern_ops")).isTrue();
        assertThat(idx.nullsNotDistinct()).isTrue();
    }

    @Test
    void mcvCanonicalizesBooleanAndNumericAndTracksExpressionLeadingIndexAndPerColumnOpclass() throws Exception {
        // H7: PostgreSQL pg_stats boolean MCVs emit {t,f} while AST literals hash "true"/"false"
        Array boolFreqs = stubArray(new Float[]{0.95f, 0.05f});
        Map<String, Double> boolMcv = PostgresMetadataDialect.parseHashedMcvFreqs("{t,f}", boolFreqs, "boolean");
        assertThat(boolMcv).containsKey(Fingerprints.hash("true"));
        assertThat(boolMcv).containsKey(Fingerprints.hash("false"));
        assertThat(boolMcv.get(Fingerprints.hash("true"))).isCloseTo(0.95, within(1e-6));

        Array numFreqs = stubArray(new Float[]{0.80f, 0.20f});
        Map<String, Double> numMcv = PostgresMetadataDialect.parseHashedMcvFreqs("{10.00,20.50}", numFreqs, "numeric(10,2)");
        assertThat(numMcv).containsKey(Fingerprints.hash("10"));
        assertThat(numMcv).containsKey(Fingerprints.hash("20.5"));

        // H8: Expression-first composite index (lower(email), created_at) must NOT treat created_at as leading B-tree key
        IndexMetadata exprFirst = new IndexMetadata(
                "idx_expr_first", "btree", List.of("created_at"), Set.of("lower(email)"),
                false, false, false, List.of(), false, List.of(false), List.of("timestamptz_ops"), true);
        assertThat(exprFirst.leadingKeyIsExpression()).isTrue();
        assertThat(exprFirst.isBtreeLeadingColumn("created_at")).isFalse();

        // H8: Per-column opclass matching prevents composite GIN index from matching another column's opclass
        IndexMetadata compositeGin = new IndexMetadata(
                "idx_comp_gin", "gin", List.of("title", "body"), Set.of(),
                false, false, false, List.of(), false, List.of(false, false),
                List.of("gin_trgm_ops", "tsvector_ops"), false);
        assertThat(compositeGin.hasOperatorClassForColumn("title", "gin_trgm_ops")).isTrue();
        assertThat(compositeGin.hasOperatorClassForColumn("body", "gin_trgm_ops")).isFalse();
    }

    private static Array stubArray(Object data) {
        return (Array) Proxy.newProxyInstance(
                PostgresCatalogExtensionTest.class.getClassLoader(),
                new Class<?>[]{Array.class},
                (proxy, method, args) -> "getArray".equals(method.getName()) ? data : null);
    }

    private static PreparedStatement stubPs(ResultSet rs) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PostgresCatalogExtensionTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> "executeQuery".equals(method.getName()) ? rs : null);
    }

    private static ResultSet stubRows(List<Object[]> rows) {
        AtomicInteger cursor = new AtomicInteger(-1);
        boolean[] lastWasNull = {false};
        return (ResultSet) Proxy.newProxyInstance(
                PostgresCatalogExtensionTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("next".equals(name)) {
                        return cursor.incrementAndGet() < rows.size();
                    }
                    if ("wasNull".equals(name)) {
                        return lastWasNull[0];
                    }
                    if (args != null && args.length == 1 && args[0] instanceof Integer col) {
                        Object val = rows.get(cursor.get())[col - 1];
                        lastWasNull[0] = (val == null);
                        if ("getString".equals(name)) {
                            return (String) val;
                        }
                        if ("getLong".equals(name)) {
                            return val == null ? 0L : ((Number) val).longValue();
                        }
                        if ("getInt".equals(name)) {
                            return val == null ? 0 : ((Number) val).intValue();
                        }
                        if ("getShort".equals(name)) {
                            return val == null ? (short) 0 : ((Number) val).shortValue();
                        }
                        if ("getBoolean".equals(name)) {
                            return val != null && (Boolean) val;
                        }
                        if ("getArray".equals(name)) {
                            return (Array) val;
                        }
                        if ("getObject".equals(name)) {
                            return val;
                        }
                    }
                    return null;
                });
    }
}
