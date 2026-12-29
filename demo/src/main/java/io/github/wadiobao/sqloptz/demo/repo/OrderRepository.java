package io.github.wadiobao.sqloptz.demo.repo;

import io.github.wadiobao.sqloptz.demo.entity.OrderEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data JPA repository demonstrating missing tenant isolation and Native SQL queries. */
public interface OrderRepository extends JpaRepository<OrderEntity, Long> {

    /** Derived query missing {@code tenantId}: blocked fail-closed by {@code GUARD_TENANT_ISOLATION}. */
    List<OrderEntity> findByStatus(String status);

    /**
     * Native SQL self-join where second instance {@code o2} lacks a {@code tenant_id} link:
     * caught by {@code GUARD_TENANT_ISOLATION} per-instance BFS scoping.
     */
    @Query(
            value = "SELECT o1.order_id, o2.total_cents FROM orders o1 "
                    + "JOIN orders o2 ON o1.customer_id = o2.customer_id "
                    + "WHERE o1.tenant_id = :tenantId",
            nativeQuery = true)
    List<Object[]> findCrossOrderPairsSelfJoin(@Param("tenantId") Long tenantId);

    /**
     * Native SQL joining tenant-scoped {@code orders}/{@code customers} with {@code @sqloptz:global}
     * {@code plans}. Passes tenant guard while flagging {@code LINT_UNINDEXED_FOREIGN_KEY} on
     * {@code orders.customer_id}.
     */
    @Query(
            value = "SELECT o.order_id, c.full_name, p.name AS plan_name, o.total_cents "
                    + "FROM orders o "
                    + "INNER JOIN customers c ON c.id = o.customer_id AND c.tenant_id = o.tenant_id "
                    + "INNER JOIN plans p ON p.code = c.plan_code "
                    + "WHERE o.tenant_id = :tenantId "
                    + "ORDER BY o.order_id",
            nativeQuery = true)
    List<Object[]> findOrdersWithGlobalPlan(@Param("tenantId") Long tenantId);
}
