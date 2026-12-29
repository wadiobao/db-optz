package io.github.wadiobao.dboptz.junit;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig(AssertDbOptzCleanSpringTest.Config.class)
class AssertDbOptzCleanSpringTest {

    @Configuration
    static class Config {
        @Bean
        OptzFindingRecorder sqlOptzFindingRecorder() {
            return new OptzFindingRecorder();
        }
    }

    @Autowired
    private OptzFindingRecorder recorder;

    @Test
    @AssertDbOptzClean
    void resolvesRecorderBeanAutomaticallyFromSpringContext() {
        recorder.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "abc123",
                "SELECT * detected", "Specify columns", null, Instant.now()));
    }
}
