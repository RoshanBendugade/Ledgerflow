package com.roshan.LedgerFlow.payment;

import com.roshan.LedgerFlow.idempotency.IdempotencyResult;
import com.roshan.LedgerFlow.idempotency.IdempotencyService;
import com.roshan.LedgerFlow.payment.dto.CreatePaymentRequest;
import com.roshan.LedgerFlow.payment.dto.PaymentResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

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

    @PostMapping
    public ResponseEntity<PaymentResponse> createPaymentIntent(
            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key must not be blank")
            @Size(max = 255, message = "Idempotency-Key must not exceed 255 characters")
            String idempotencyKey,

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

        return buildResponse(result);
    }

    @PostMapping("/{id}/confirm")
    public ResponseEntity<PaymentResponse> confirmPaymentIntent(
            @PathVariable UUID id,

            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key must not be blank")
            @Size(max = 255, message = "Idempotency-Key must not exceed 255 characters")
            String idempotencyKey
    ) {
        PaymentIntent existing = paymentIntentService.getPaymentIntent(id);

        IdempotencyResult<PaymentResponse> result =
                idempotencyService.execute(
                        existing.getMerchantId(),
                        idempotencyKey,
                        "POST",
                        "/v1/payment-intents/" + id + "/confirm",
                        Map.of(),
                        HttpStatus.ACCEPTED.value(),
                        PaymentResponse.class,
                        () -> {
                            PaymentIntent confirmed =
                                    paymentIntentService.confirmPaymentIntent(id);
                            return PaymentResponse.from(confirmed);
                        }
                );

        return buildResponse(result);
    }

    @GetMapping("/{id}")
    public PaymentResponse getPaymentIntent(@PathVariable UUID id) {
        PaymentIntent paymentIntent =
                paymentIntentService.getPaymentIntent(id);
        return PaymentResponse.from(paymentIntent);
    }

    private <T> ResponseEntity<T> buildResponse(IdempotencyResult<T> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(result.body());
    }
}
