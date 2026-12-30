package io.github.wadiobao.dboptz.dialect.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialect;
import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialectLoader;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialect;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialectLoader;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link java.util.ServiceLoader} discovery and PostgreSQL-specific behavior across
 * {@link PostgresDialect}, {@link PostgresMetadataDialect}, and {@link PostgresExplainDialect}.
 */
class PostgresDialectTest {

    @Test
    void serviceLoaderDiscoversAllThreePostgresSpiProviders() {
        SqlDialect sqlDialect = SqlDialectLoader.detectByProductName("PostgreSQL");
        assertThat(sqlDialect).isInstanceOf(PostgresDialect.class);
        assertThat(sqlDialect.id()).isEqualTo("postgresql");
        assertThat(sqlDialect.supportsArrayAnyBinding()).isTrue();
        assertThat(sqlDialect.createIndexDdl("orders", List.of("customer_id")))
                .isEqualTo("CREATE INDEX CONCURRENTLY idx_orders_customer_id ON orders (customer_id)");
        assertThat(sqlDialect.largeInListSuggestion()).contains("= ANY(?)");

        MetadataDialect metadataDialect = MetadataDialectLoader.detectByProductName("PostgreSQL");
        assertThat(metadataDialect).isInstanceOf(PostgresMetadataDialect.class);
        assertThat(metadataDialect.dialectId()).isEqualTo("postgresql");

        ExplainDialect explainDialect = ExplainDialectLoader.detectByProductName("PostgreSQL");
        assertThat(explainDialect).isInstanceOf(PostgresExplainDialect.class);
        assertThat(explainDialect.dialectId()).isEqualTo("postgresql");
    }

    @Test
    void indexBreakingCastAndPlaceholderRewritingWorkForPostgres() {
        assertThat(PostgresDialect.INSTANCE.isIndexBreakingCast("varchar(64)", ParamType.INTEGER)).isTrue();
        assertThat(PostgresDialect.INSTANCE.isIndexBreakingCast("bigint", ParamType.INTEGER)).isFalse();

        PostgresExplainDialect.PlaceholderRewrite rw = PostgresExplainDialect.rewriteJdbcPlaceholders(
                "SELECT '?' AS q, $$?$$ AS d, $tag$?$tag$ AS t, E'it\\'s ?' AS e, "
                        + "id FROM users /* ? */ WHERE data ?? 'k' AND a = ? AND b = ? -- ?\n AND c = 'it''s ?'");
        assertThat(rw.parameterCount()).isEqualTo(2);
        assertThat(rw.sql())
                .contains("WHERE data ?? 'k' AND a = $1 AND b = $2")
                .contains("'?'")
                .contains("$$?$$")
                .contains("$tag$?$tag$")
                .contains("E'it\\'s ?'")
                .contains("/* ? */")
                .contains("'it''s ?'");
    }

    @Test
    void postgresMetadataDialectExtractsPartialIndexFlagFromIndpred() throws Exception {
        Connection fakeConn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if (!"prepareStatement".equals(method.getName())) {
                        return null;
                    }
                    String sql = (String) args[0];
                    if (sql.contains("AS index_name")) {
                        assertThat(sql).contains("i.indpred IS NOT NULL");
                    }
                    return preparedStatementFor(sql);
                });

        Optional<TableMetadata> loaded = PostgresMetadataDialect.INSTANCE.loadTable(fakeConn, "public", "customers");
        assertThat(loaded).isPresent();
        TableMetadata tm = loaded.get();
        assertThat(tm.indexes()).hasSize(2);

        IndexMetadata partialIdx = tm.indexes().stream()
                .filter(i -> i.name().equals("uq_active_email"))
                .findFirst().orElseThrow();
        assertThat(partialIdx.unique()).isTrue();
        assertThat(partialIdx.partial()).isTrue();

        IndexMetadata pkIdx = tm.indexes().stream()
                .filter(i -> i.name().equals("customers_pkey"))
                .findFirst().orElseThrow();
        assertThat(pkIdx.primaryKey()).isTrue();
        assertThat(pkIdx.partial()).isFalse();

        // Partial unique index must NOT qualify as a full-table unique point lookup
        assertThat(tm.hasUniqueOrPrimaryKeyCoveredBy(Set.of("email"))).isFalse();
        assertThat(tm.hasUniqueOrPrimaryKeyCoveredBy(Set.of("id"))).isTrue();
    }

    private static PreparedStatement preparedStatementFor(String sql) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        if (sql.contains("pg_catalog.obj_description")) {
                            return resultSetFrom(List.<Object[]>of(
                                    new Object[]{101L, "public", "customers", 1000L, 1000L, 0L, null}));
                        }
                        if (sql.contains("FROM pg_catalog.pg_attribute")) {
                            return resultSetFrom(List.of(
                                    new Object[]{"id", "bigint", false, null},
                                    new Object[]{"email", "text", false, "@dboptz:pii"}));
                        }
                        if (sql.contains("AS index_name")) {
                            return resultSetFrom(List.of(
                                    new Object[]{"customers_pkey", "btree", true, true, 1, (short) 1, "id", false},
                                    new Object[]{"uq_active_email", "btree", true, false, 1, (short) 2, "email", true}));
                        }
                        return resultSetFrom(List.of());
                    }
                    return null;
                });
    }

    private static ResultSet resultSetFrom(List<Object[]> rows) {
        int[] idx = {-1};
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> ++idx[0] < rows.size();
                    case "getString" -> (String) rows.get(idx[0])[(int) args[0] - 1];
                    case "getLong" -> ((Number) rows.get(idx[0])[(int) args[0] - 1]).longValue();
                    case "getShort" -> ((Number) rows.get(idx[0])[(int) args[0] - 1]).shortValue();
                    case "getBoolean" -> (Boolean) rows.get(idx[0])[(int) args[0] - 1];
                    case "close" -> null;
                    default -> null;
                });
    }
}
