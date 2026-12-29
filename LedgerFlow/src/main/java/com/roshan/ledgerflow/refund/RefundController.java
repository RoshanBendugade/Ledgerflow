package com.roshan.ledgerflow.refund;

import com.roshan.ledgerflow.auth.MerchantContext;
import com.roshan.ledgerflow.idempotency.IdempotencyResult;
import com.roshan.ledgerflow.idempotency.IdempotencyService;
import com.roshan.ledgerflow.payment.PaymentIntentService;
import com.roshan.ledgerflow.refund.dto.CreateRefundRequest;
import com.roshan.ledgerflow.refund.dto.RefundResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/v1/refunds")
public class RefundController {

    private final IdempotencyService idempotencyService;
    private final PaymentIntentService paymentIntentService;
    private final RefundService refundService;

    public RefundController(
            IdempotencyService idempotencyService,
            PaymentIntentService paymentIntentService,
            RefundService refundService
    ) {
        this.idempotencyService = idempotencyService;
        this.paymentIntentService = paymentIntentService;
        this.refundService = refundService;
    }

    @PostMapping
    public ResponseEntity<RefundResponse> createRefund(
            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key must not be blank")
            @Size(max = 255, message = "Idempotency-Key must not exceed 255 characters")
            String idempotencyKey,

            @Valid @RequestBody CreateRefundRequest request
    ) {
        UUID merchantId = MerchantContext.get().merchantId();
        paymentIntentService.getPaymentIntent(request.paymentIntentId(), merchantId);

        IdempotencyResult<RefundResponse> result =
                idempotencyService.execute(
                        merchantId,
                        idempotencyKey,
                        "POST",
                        "/v1/refunds",
                        request,
                        HttpStatus.CREATED.value(),
                        RefundResponse.class,
                        () -> refundService.createRefund(merchantId, request)
                );

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(result.body());
    }

    @GetMapping("/{id}")
    public RefundResponse getRefund(@PathVariable UUID id) {
        UUID merchantId = MerchantContext.get().merchantId();
        return refundService.getRefund(id, merchantId);
    }
}
