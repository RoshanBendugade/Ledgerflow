
package com.roshan.LedgerFlow.payment.dto;

import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentStatus;

import java.time.Instant;
import java.util.UUID;

// Defines the response returned to API clients.
public record PaymentResponse(

        UUID id,

        UUID merchantId,

        long amountMinor,

        String currency,

        PaymentStatus status,

        String captureMethod,

        String description,

        Instant createdAt,

        Instant updatedAt

) {

    // Converts a database entity into a safe API response.
    public static PaymentResponse from(PaymentIntent payment) {

        return new PaymentResponse(
                payment.getId(),
                payment.getMerchantId(),
                payment.getAmountMinor(),
                payment.getCurrency(),
                payment.getStatus(),
                payment.getCaptureMethod(),
                payment.getDescription(),
                payment.getCreatedAt(),
                payment.getUpdatedAt()
        );
    }
}
