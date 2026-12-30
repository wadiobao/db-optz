package io.github.wadiobao.dboptz.kernel.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import org.junit.jupiter.api.Test;

class OptzTenantContextTest {

    @Test
    void nestedScopesRestoreEnclosingTenantAndCleanThreadLocal() {
        assertThat(OptzTenantContext.isActive()).isFalse();
        assertThat(OptzTenantContext.currentTenant()).isNull();
        assertThat(OptzTenantContext.currentTenantHash()).isNull();

        try (OptzTenantContext.Scope outer = OptzTenantContext.open(42L)) {
            assertThat(OptzTenantContext.isActive()).isTrue();
            assertThat(OptzTenantContext.currentTenant()).isEqualTo("42");
            assertThat(OptzTenantContext.matches("42")).isTrue();
            assertThat(OptzTenantContext.matches("99")).isFalse();
            assertThat(OptzTenantContext.matchesHash(Fingerprints.hash("42"))).isTrue();
            assertThat(OptzTenantContext.matchesHash(Fingerprints.hash("99"))).isFalse();

            try (OptzTenantContext.Scope inner = OptzTenantContext.open("  acme-corp  ")) {
                assertThat(OptzTenantContext.currentTenant()).isEqualTo("acme-corp");
                assertThat(OptzTenantContext.matches("acme-corp")).isTrue();
                assertThat(OptzTenantContext.matches("42")).isFalse();
                // Idempotent close
                inner.close();
            }

            assertThat(OptzTenantContext.currentTenant()).isEqualTo("42");
        }

        assertThat(OptzTenantContext.isActive()).isFalse();
        assertThat(OptzTenantContext.currentTenant()).isNull();
        assertThat(OptzTenantContext.matches("42")).isFalse();
    }

    @Test
    void runAsCleansUpEvenWhenActionThrowsAndRejectsBlankTenantId() {
        assertThatThrownBy(() -> OptzTenantContext.open((String) null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OptzTenantContext.open("   "))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> OptzTenantContext.runAs("tenant-1", () -> {
            assertThat(OptzTenantContext.currentTenant()).isEqualTo("tenant-1");
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(OptzTenantContext.isActive()).isFalse();
        assertThat(OptzTenantContext.currentTenant()).isNull();
    }
}
