package io.github.wadiobao.sqloptz.demo.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * Multi-tenant order entity mapped to {@code orders} ({@code @sqloptz:tenant-scoped(tenant_id)}).
 */
@Entity
@Table(name = "orders")
public class OrderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "order_id")
    private Long orderId;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id", nullable = false)
    private CustomerEntity customer;

    @Column(name = "ref_customer_id")
    private Long refCustomerId;

    @Column(name = "status", nullable = false, length = 32)
    private String status;

    @Column(name = "total_cents", nullable = false)
    private Long totalCents;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public Long getOrderId() {
        return orderId;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public CustomerEntity getCustomer() {
        return customer;
    }

    public Long getRefCustomerId() {
        return refCustomerId;
    }

    public String getStatus() {
        return status;
    }

    public Long getTotalCents() {
        return totalCents;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
