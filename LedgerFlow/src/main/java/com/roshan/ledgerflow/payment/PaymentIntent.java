package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.money.Money;
import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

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
    @Column(name = "status", nullable = false)
    private PaymentStatus status = PaymentStatus.REQUIRES_CONFIRMATION;

    @Enumerated(EnumType.STRING)
    @Column(name = "capture_method", nullable = false)
    private CaptureMethod captureMethod = CaptureMethod.AUTOMATIC;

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

    // Full constructor including paymentMethodToken and metadata.
    public PaymentIntent(
            UUID merchantId,
            Money amount,
            String currency,
            CaptureMethod captureMethod,
            String paymentMethodToken,
            String description,
            Map<String, Object> metadata
    ) {
        this.merchantId = merchantId;
        this.amountMinor = amount.paise();
        this.currency = currency;
        this.captureMethod = captureMethod;
        this.paymentMethodToken = paymentMethodToken;
        this.description = description;
        this.metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
        this.status = PaymentStatus.REQUIRES_CONFIRMATION;
    }

    // Convenience constructor kept for existing tests.
    public PaymentIntent(
            UUID merchantId,
            Money amount,
            String currency,
            CaptureMethod captureMethod,
            String description
    ) {
        this(merchantId, amount, currency, captureMethod, null, description, Map.of());
    }

    // Enforce lifecycle transitions through PaymentStateMachine.
    public void transitionTo(PaymentStatus next) {
        this.status = new PaymentStateMachine().transition(this.status, next);
    }

    public long getAmountRefundedMinor() {
        return amountRefundedMinor;
    }

    public void addRefundedAmount(long refundAmountMinor) {
        this.amountRefundedMinor = Math.addExact(this.amountRefundedMinor, refundAmountMinor);
    }


    public void assignPspReference(String pspReference) {
        if (this.pspReference == null) {
            this.pspReference = pspReference;
        }
    }

    public void markAuthorized() {
        transitionTo(PaymentStatus.REQUIRES_CAPTURE);
    }

    public void markSucceeded() {
        transitionTo(PaymentStatus.SUCCEEDED);
        this.amountCapturedMinor = this.amountMinor;
    }

    public void markFailed(String failureCode) {
        transitionTo(PaymentStatus.FAILED);
        this.failureCode = failureCode;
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

    public CaptureMethod getCaptureMethod() {
        return captureMethod;
    }

    public String getPaymentMethodToken() {
        return paymentMethodToken;
    }

    public String getDescription() {
        return description;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public String getPspReference() {
        return pspReference;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public long getAmountCapturedMinor() {
        return amountCapturedMinor;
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
