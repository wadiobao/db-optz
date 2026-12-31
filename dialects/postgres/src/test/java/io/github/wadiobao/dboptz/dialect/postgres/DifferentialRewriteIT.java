package io.github.wadiobao.dboptz.dialect.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import io.github.wadiobao.dboptz.sql.rewrite.SafeSqlRewriter;
import io.github.wadiobao.dboptz.testkit.PostgresFixture;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Differential tests executing original SQL and rewritten SQL side-by-side against real
 * PostgreSQL ({@link PostgresFixture}) to prove semantic equivalence (columns, ordering, NULLs,
 * bag cardinality, and JDBC {@code ?} positional binding) across all {@link SafeSqlRewriter}
 * transformations.
 */
class DifferentialRewriteIT {

    private final SafeSqlRewriter rewriter = new SafeSqlRewriter();

    @BeforeEach
    void setupData() {
        PostgresFixture.reset();
        PostgresFixture.execute(
                "CREATE TABLE users ("
                        + "id BIGINT NOT NULL PRIMARY KEY, "
                        + "email TEXT NOT NULL, "
                        + "nickname TEXT, "
                        + "external_code VARCHAR(32) NOT NULL UNIQUE, "
                        + "nullable_unique TEXT UNIQUE, "
                        + "nullable_nnd TEXT UNIQUE NULLS NOT DISTINCT, "
                        + "birth_date DATE, "
                        + "local_ts TIMESTAMP WITHOUT TIME ZONE NOT NULL, "
                        + "created_at TIMESTAMPTZ NOT NULL)",
                "CREATE TABLE orders ("
                        + "order_id BIGINT NOT NULL PRIMARY KEY, "
                        + "user_id BIGINT NOT NULL, "
                        + "status TEXT NOT NULL, "
                        + "ref_user_id BIGINT)",
                "CREATE TABLE empty_tbl (id BIGINT NOT NULL PRIMARY KEY, status TEXT NOT NULL)",
                "INSERT INTO users VALUES "
                        + "(1, 'a@example.com', 'alice', 'E1', NULL, NULL, DATE '2026-03-15', TIMESTAMP '2026-03-15 10:30:00', TIMESTAMPTZ '2026-03-15 23:30:00+00'), "
                        + "(2, 'b@example.com', NULL, 'E2', NULL, 'NND2', DATE '2025-12-31', TIMESTAMP '2026-03-16 00:00:00', TIMESTAMPTZ '2026-03-16 00:30:00+00'), "
                        + "(3, 'c@example.com', 'charlie', 'E3', 'U3', 'NND3', NULL, TIMESTAMP '2026-02-01 00:00:00', TIMESTAMPTZ '2026-02-01 00:00:00+00')",
                "INSERT INTO orders VALUES "
                        + "(10, 1, 'NEW', 1), "
                        + "(11, 1, 'PAID', 1), "
                        + "(12, 2, 'PAID', NULL), "
                        + "(13, 2, 'NEW', NULL)");
    }

    @Test
    void allSafeRewritesProduceIdenticalResultsOnPostgres() throws Exception {
        JdbcMetadataExtractor schema = new JdbcMetadataExtractor(PostgresFixture.dataSource());

        List<String> queries = List.of(
                // Original 4 rewrites
                "SELECT * FROM users ORDER BY id",
                "SELECT u.*, o.order_id FROM users u LEFT JOIN orders o ON o.user_id = u.id ORDER BY u.id, o.order_id",
                "SELECT id, email FROM users WHERE id NOT IN (SELECT user_id FROM orders) ORDER BY id",
                "SELECT id, nickname FROM users WHERE nickname = 'alice' OR nickname = 'charlie' ORDER BY id",
                "SELECT id FROM users WHERE id IN (SELECT user_id FROM orders ORDER BY order_id DESC) ORDER BY id",
                "SELECT s.id FROM (SELECT id FROM users ORDER BY email DESC) s ORDER BY s.id",
                // Phase 3: SCALAR_COUNT_TO_EXISTS
                "SELECT u.id FROM users u WHERE (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) > 0 ORDER BY u.id",
                "SELECT u.id FROM users u WHERE (SELECT COUNT(1) FROM orders o WHERE o.user_id = u.id) = 0 ORDER BY u.id",
                // Phase 3: COALESCE_NOT_NULL_ELIMINATION
                "SELECT u.id, COALESCE(u.email, 'none') AS email FROM users u WHERE COALESCE(u.email, '') = 'a@example.com' ORDER BY u.id",
                "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE COALESCE(u.email, 'x') = 'c@example.com' ORDER BY u.id",
                // Phase 3: SARGABLE_DATE_FUNC_REWRITE (date & timestamp without time zone)
                "SELECT id FROM users WHERE EXTRACT(YEAR FROM birth_date) = 2026 ORDER BY id",
                "SELECT id FROM users WHERE DATE_TRUNC('day', local_ts) = TIMESTAMP '2026-03-15 00:00:00' ORDER BY id",
                "SELECT id FROM users WHERE DATE_TRUNC('month', local_ts) = '2026-02-01' ORDER BY id",
                // Phase 3: REDUNDANT_DISTINCT_ELIMINATION
                "SELECT DISTINCT id, email FROM users ORDER BY id",
                "SELECT DISTINCT external_code FROM users ORDER BY external_code",
                "SELECT DISTINCT nullable_nnd FROM users ORDER BY nullable_nnd",
                "SELECT DISTINCT o.order_id, u.email FROM orders o INNER JOIN users u ON u.id = o.user_id ORDER BY o.order_id",
                // Phase 3: UNION_TO_UNION_ALL_DISJOINT
                "SELECT order_id FROM orders WHERE status = 'NEW' UNION SELECT order_id FROM orders WHERE status = 'PAID' ORDER BY order_id",
                "SELECT 'u1' AS src, id FROM users WHERE id = 1 UNION SELECT 'u2' AS src, id FROM users WHERE id = 2 ORDER BY id",
                // Phase 3: HAVING_PUSHDOWN_TO_WHERE
                "SELECT status, COUNT(*) AS cnt FROM orders GROUP BY status HAVING status = 'PAID' AND COUNT(*) >= 1 ORDER BY status",
                "SELECT status, COUNT(*) AS cnt FROM orders WHERE user_id = 1 OR user_id = 2 GROUP BY status HAVING status = 'NEW' ORDER BY status",
                // Phase 3: LEFT_JOIN_TO_INNER_JOIN
                "SELECT u.id, o.order_id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.status = 'PAID' ORDER BY u.id, o.order_id",
                "SELECT u.id, o.order_id FROM users u LEFT OUTER JOIN orders o ON o.user_id = u.id WHERE o.order_id IS NOT NULL ORDER BY u.id, o.order_id");

        for (String originalSql : queries) {
            RewriteResult result = rewriter.rewrite(originalSql, schema, RewriteOptions.allSafe());
            assertThat(result.rewritten()).as("Expected rewrite for: " + originalSql).isTrue();

            QuerySnapshot original = runQuery(originalSql);
            QuerySnapshot rewritten = runQuery(result.sql());

            assertThat(rewritten.columnLabels).as("columns for " + originalSql).isEqualTo(original.columnLabels);
            assertThat(rewritten.rows).as("rows for " + originalSql).isEqualTo(original.rows);
        }
    }

    @Test
    void unsafeEdgeCasesAreNotRewrittenAndPreserveExactPostgresSemantics() throws Exception {
        JdbcMetadataExtractor schema = new JdbcMetadataExtractor(PostgresFixture.dataSource());

        // 1. Nullable NOT IN returns 0 rows (NOT EXISTS would wrongly return 2 rows)
        String nullableNotIn = "SELECT id FROM users WHERE id NOT IN (SELECT ref_user_id FROM orders) ORDER BY id";
        assertThat(rewriter.rewrite(nullableNotIn, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(runQuery(nullableNotIn).rows).isEmpty();

        // 2. UNIQUE NULLS DISTINCT column contains 2 NULLs -> DISTINCT collapses them to 1
        String nullableUniqueDistinct = "SELECT DISTINCT nullable_unique FROM users ORDER BY nullable_unique";
        assertThat(rewriter.rewrite(nullableUniqueDistinct, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(runQuery(nullableUniqueDistinct).rows).hasSize(2);

        // 3. timestamptz must NOT be rewritten to fixed boundaries
        String tzSql = "SELECT id FROM users WHERE EXTRACT(YEAR FROM created_at) = 2026 ORDER BY id";
        assertThat(rewriter.rewrite(tzSql, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        // 4. HAVING without GROUP BY on empty table returns 0 rows (pushing to WHERE would return 1 row with 0!)
        String emptyHaving = "SELECT COUNT(*) FROM empty_tbl HAVING 1 = 0";
        assertThat(rewriter.rewrite(emptyHaving, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(runQuery(emptyHaving).rows).isEmpty();

        // 5. ROLLUP HAVING IS NOT NULL removes the grand total row
        String rollupHaving = "SELECT status, COUNT(*) FROM orders GROUP BY ROLLUP(status) HAVING status IS NOT NULL ORDER BY status";
        assertThat(rewriter.rewrite(rollupHaving, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(runQuery(rollupHaving).rows).hasSize(2);

        // 6. UNION with SELECT DISTINCT non-PK on disjoint rows still overlaps on user_id = 1 and 2!
        String overlappingDistinctUnion = "SELECT DISTINCT user_id FROM orders WHERE status = 'NEW' "
                + "UNION SELECT DISTINCT user_id FROM orders WHERE status = 'PAID' ORDER BY user_id";
        assertThat(rewriter.rewrite(overlappingDistinctUnion, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(runQuery(overlappingDistinctUnion).rows).hasSize(2);

        // 7. COALESCE with JDBC parameter '?' preserves parameter count and binding
        String coalesceParam = "SELECT id FROM users WHERE COALESCE(email, ?) = ? ORDER BY id";
        assertThat(rewriter.rewrite(coalesceParam, schema, RewriteOptions.allSafe()).rewritten()).isFalse();
        try (Connection conn = PostgresFixture.dataSource().getConnection();
                PreparedStatement ps = conn.prepareStatement(coalesceParam)) {
            ps.setString(1, "fallback");
            ps.setString(2, "a@example.com");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isEqualTo(1L);
            }
        }
    }

    private record QuerySnapshot(List<String> columnLabels, List<List<Object>> rows) {
    }

    private static QuerySnapshot runQuery(String sql) throws Exception {
        try (Connection conn = PostgresFixture.dataSource().getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            ResultSetMetaData meta = rs.getMetaData();
            int cols = meta.getColumnCount();
            List<String> labels = new ArrayList<>(cols);
            for (int i = 1; i <= cols; i++) {
                labels.add(meta.getColumnLabel(i));
            }
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> row = new ArrayList<>(cols);
                for (int i = 1; i <= cols; i++) {
                    row.add(rs.getObject(i));
                }
                rows.add(row);
            }
            return new QuerySnapshot(labels, rows);
        }
    }
}
