package io.github.wadiobao.sqloptz.demo;

import io.github.wadiobao.sqloptz.spring.SqlOptzAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link SqlTraceRecorder} strictly after {@link SqlOptzAutoConfiguration} so its
 * {@code BeanPostProcessor} wraps {@code SmartDataSourceProxy} from the outside and records every
 * SQL statement and JDBC parameter type emitted by Hibernate, Spring Data JPA, Native SQL, and raw
 * JDBC.
 */
@AutoConfiguration(after = SqlOptzAutoConfiguration.class)
public class DemoTraceAutoConfiguration {

    @Bean
    public static SqlTraceRecorder sqlTraceRecorder() {
        return new SqlTraceRecorder();
    }
}
