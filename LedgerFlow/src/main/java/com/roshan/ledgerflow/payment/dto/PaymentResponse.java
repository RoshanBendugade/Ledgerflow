package com.roshan.ledgerflow.payment.dto;

import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentStatus;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        UUID merchantId,
        long amountMinor,
        long amountCapturedMinor,
        long amountRefundedMinor,
        String currency,
        PaymentStatus status,
        CaptureMethod captureMethod,
        String paymentMethodToken,
        String pspReference,
        String failureCode,
        String description,
        Map<String, Object> metadata,
        Instant createdAt,
        Instant updatedAt
) {
    public static PaymentResponse from(PaymentIntent payment) {
        return new PaymentResponse(
                payment.getId(),
                payment.getMerchantId(),
                payment.getAmountMinor(),
                payment.getAmountCapturedMinor(),
                payment.getAmountRefundedMinor(),
                payment.getCurrency(),
                payment.getStatus(),
                payment.getCaptureMethod(),
                payment.getPaymentMethodToken(),
                payment.getPspReference(),
                payment.getFailureCode(),
                payment.getDescription(),
                payment.getMetadata(),
                payment.getCreatedAt(),
                payment.getUpdatedAt()
        );
    }
}
