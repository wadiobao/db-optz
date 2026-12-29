package io.github.wadiobao.dboptz.kernel.api.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class SemanticTagParserTest {

    @Test
    void parsesBothCanonicalDbOptzAndLegacySqlOptzPrefixes() {
        String comment = "Ledger table @dboptz:append-only and legacy @sqloptz:tenant-scoped(org_id) @dboptz:pii";
        Map<String, String> tags = SemanticTagParser.parse(comment);

        assertThat(tags)
                .containsEntry("append-only", "")
                .containsEntry("tenant-scoped", "org_id")
                .containsEntry("pii", "");
    }

    @Test
    void rejectsUnsafeTagArgsAndHandlesEmptyComments() {
        assertThat(SemanticTagParser.parse(null)).isEmpty();
        assertThat(SemanticTagParser.parse("plain comment without tags")).isEmpty();
        assertThat(SemanticTagParser.parse("@dboptz:tenant-scoped(a, b)")).containsEntry("tenant-scoped", "");
    }
}
