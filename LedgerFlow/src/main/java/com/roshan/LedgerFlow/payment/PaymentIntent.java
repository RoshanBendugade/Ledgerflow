
package com.roshan.LedgerFlow.payment;

import com.roshan.LedgerFlow.money.Money;
import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "payment_intents")
public class PaymentIntent {

    // Unique identifier generated for every payment intent.
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // The merchant who owns this payment.
    // PostgreSQL enforces the foreign key relationship.
    @Column(name = "merchant_id", nullable = false)
    private UUID merchantId;

    // Store money as whole paise, never floating-point values.
    @Column(name = "amount_minor", nullable = false)
    private long amountMinor;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", length = 3, nullable = false, columnDefinition = "CHAR(3)")
    private String currency;
    // Store the enum name, e.g. REQUIRES_CONFIRMATION.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status = PaymentStatus.REQUIRES_CONFIRMATION;

    @Column(name = "capture_method", nullable = false)
    private String captureMethod = "AUTOMATIC";

    @Column(name = "payment_method_token")
    private String paymentMethodToken;

    private String description;

    // Map Java Map data to PostgreSQL JSONB.
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    private Map<String, Object> metadata = Map.of();

    @Column(name = "psp_reference")
    private String pspReference;

    @Column(name = "failure_code")
    private String failureCode;

    @Column(name = "amount_captured_minor", nullable = false)
    private long amountCapturedMinor = 0;

    @Column(name = "amount_refunded_minor", nullable = false)
    private long amountRefundedMinor = 0;

    // Optimistic locking: helps prevent conflicting updates.
    @Version
    private long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    // JPA requires a no-argument constructor.
    protected PaymentIntent() {
    }

    // Constructor used by our application service.
    public PaymentIntent(
            UUID merchantId,
            Money amount,
            String currency,
            String captureMethod,
            String description
    ) {
        this.merchantId = merchantId;
        this.amountMinor = amount.paise();
        this.currency = currency;
        this.captureMethod = captureMethod;
        this.description = description;
        this.status = PaymentStatus.REQUIRES_CONFIRMATION;
    }

    // Getters

    public UUID getId() {
        return id;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public long getAmountMinor() {
        return amountMinor;
    }

    public String getCurrency() {
        return currency;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getCaptureMethod() {
        return captureMethod;
    }

    public String getDescription() {
        return description;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public long getVersion() {
        return version;
    }
}
