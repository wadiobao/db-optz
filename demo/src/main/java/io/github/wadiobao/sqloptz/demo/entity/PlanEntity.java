package io.github.wadiobao.sqloptz.demo.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Shared SaaS plan table annotated with {@code @sqloptz:global}. */
@Entity
@Table(name = "plans")
public class PlanEntity {

    @Id
    @Column(name = "code", length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "monthly_cents", nullable = false)
    private long monthlyCents;

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public long getMonthlyCents() {
        return monthlyCents;
    }
}
