package io.github.wadiobao.dboptz.dialect.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialect;
import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialectLoader;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialect;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialectLoader;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import java.util.List;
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
}
