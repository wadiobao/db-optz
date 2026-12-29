package io.github.wadiobao.dboptz.demo;

import io.github.wadiobao.dboptz.spring.DbOptzSqlAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link SqlTraceRecorder} strictly after {@link DbOptzSqlAutoConfiguration} so its
 * {@code BeanPostProcessor} wraps {@code SmartDataSourceProxy} from the outside and records every
 * SQL statement and JDBC parameter type emitted by Hibernate, Spring Data JPA, Native SQL, and raw
 * JDBC.
 */
@AutoConfiguration(after = DbOptzSqlAutoConfiguration.class)
public class DemoTraceAutoConfiguration {

    @Bean
    public static SqlTraceRecorder sqlTraceRecorder() {
        return new SqlTraceRecorder();
    }
}
