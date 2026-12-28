package io.github.wadiobao.sqloptz.demo;

import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.github.wadiobao.sqloptz.metrics.MicrometerSqlOptzMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }

    /**
     * Explicitly registers {@link MicrometerSqlOptzMetrics} so evaluation, finding, explain,
     * and parser cache counters bind deterministically to the Actuator {@link MeterRegistry}.
     */
    @Bean
    MicrometerSqlOptzMetrics sqlOptzMicrometerMetrics(MeterRegistry registry, SqlParser parser) {
        MicrometerSqlOptzMetrics metrics = new MicrometerSqlOptzMetrics(registry);
        metrics.bindParserCache(parser);
        return metrics;
    }
}
