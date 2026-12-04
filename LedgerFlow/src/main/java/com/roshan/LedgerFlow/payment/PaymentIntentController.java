
package com.roshan.LedgerFlow.payment;

import com.roshan.LedgerFlow.idempotency.IdempotencyResult;
import com.roshan.LedgerFlow.idempotency.IdempotencyService;
import com.roshan.LedgerFlow.payment.dto.CreatePaymentRequest;
import com.roshan.LedgerFlow.payment.dto.PaymentResponse;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@Validated
@RestController
@RequestMapping("/v1/payment-intents")
public class PaymentIntentController {

    private final IdempotencyService idempotencyService;
    private final PaymentIntentService paymentIntentService;

    public PaymentIntentController(
            IdempotencyService idempotencyService,
            PaymentIntentService paymentIntentService
    ) {
        this.idempotencyService = idempotencyService;
        this.paymentIntentService = paymentIntentService;
    }

    // Create a payment intent with idempotency protection.
    @PostMapping
    public ResponseEntity<PaymentResponse> createPaymentIntent(
            @RequestHeader("Idempotency-Key")
            @NotBlank String idempotencyKey,

            @Valid @RequestBody CreatePaymentRequest request
    ) {

        paymentIntentService.validateMerchant(request.merchantId());
        IdempotencyResult<PaymentResponse> result =

                idempotencyService.execute(
                        request.merchantId(),
                        idempotencyKey,
                        "POST",
                        "/v1/payment-intents",
                        request,
                        HttpStatus.CREATED.value(),
                        PaymentResponse.class,
                        () -> {
                            PaymentIntent paymentIntent =
                                    paymentIntentService.createPaymentIntent(request);

                            return PaymentResponse.from(paymentIntent);
                        }
                );

        return ResponseEntity
                .status(result.statusCode())
                .body(result.body());
    }

    // Retrieve an existing payment intent using its UUID.
    @GetMapping("/{id}")
    public PaymentResponse getPaymentIntent(@PathVariable UUID id) {

        PaymentIntent paymentIntent =
                paymentIntentService.getPaymentIntent(id);

        return PaymentResponse.from(paymentIntent);
    }
}
