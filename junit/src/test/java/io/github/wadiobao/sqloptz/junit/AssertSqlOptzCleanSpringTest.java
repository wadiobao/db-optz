package io.github.wadiobao.sqloptz.junit;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig(AssertSqlOptzCleanSpringTest.Config.class)
class AssertSqlOptzCleanSpringTest {

    @Configuration
    static class Config {
        @Bean
        SqlOptzFindingRecorder sqlOptzFindingRecorder() {
            return new SqlOptzFindingRecorder();
        }
    }

    @Autowired
    private SqlOptzFindingRecorder recorder;

    @Test
    @AssertSqlOptzClean
    void resolvesRecorderBeanAutomaticallyFromSpringContext() {
        recorder.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "abc123",
                "SELECT * detected", "Specify columns", null, Instant.now()));
    }
}
