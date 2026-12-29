package io.github.wadiobao.sqloptz.demo.repo;

import io.github.wadiobao.sqloptz.demo.entity.CustomerEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data JPA repository demonstrating derived-query SQL generation and safe projections. */
public interface CustomerRepository extends JpaRepository<CustomerEntity, Long> {

    /**
     * Derived method with {@code IgnoreCase}: Spring Data JPA generates {@code upper(email) = upper(?)},
     * breaking the B-Tree index {@code idx_customers_email(email)} and triggering
     * {@code LINT_FUNCTION_ON_INDEXED_COLUMN}.
     */
    List<CustomerEntity> findByTenantIdAndEmailIgnoreCase(Long tenantId, String email);

    /** Explicit non-PII JPQL projection scoped by tenant_id (clean pass). */
    @Query("SELECT c.id, c.fullName, c.email FROM CustomerEntity c WHERE c.tenantId = :tenantId ORDER BY c.id")
    List<Object[]> findSafeDirectoryByTenant(@Param("tenantId") Long tenantId);
}
