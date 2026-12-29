package io.github.wadiobao.sqloptz.demo.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/** Immutable append-only ledger entity ({@code @sqloptz:append-only}). */
@Entity
@Table(name = "ledger_entries")
public class LedgerEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "account_id", nullable = false)
    private Long accountId;

    @Column(name = "amount_cents", nullable = false)
    private Long amountCents;

    @Column(name = "entry_type", nullable = false, length = 16)
    private String entryType;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public Long getAccountId() {
        return accountId;
    }

    public Long getAmountCents() {
        return amountCents;
    }

    public String getEntryType() {
        return entryType;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
