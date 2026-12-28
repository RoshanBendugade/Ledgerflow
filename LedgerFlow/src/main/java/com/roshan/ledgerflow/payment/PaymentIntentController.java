package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.idempotency.IdempotencyResult;
import com.roshan.ledgerflow.idempotency.IdempotencyService;
import com.roshan.ledgerflow.payment.dto.CreatePaymentRequest;
import com.roshan.ledgerflow.payment.dto.PaymentResponse;
import com.roshan.ledgerflow.payment.dto.PaymentEventResponse;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.roshan.ledgerflow.common.PageResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;


import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/v1/payment-intents")
public class PaymentIntentController {

    private final IdempotencyService idempotencyService;
    private final PaymentIntentService paymentIntentService;
    private final PaymentEventService paymentEventService;

    public PaymentIntentController(
            IdempotencyService idempotencyService,
            PaymentIntentService paymentIntentService,
            PaymentEventService paymentEventService
    ) {
        this.idempotencyService = idempotencyService;
        this.paymentIntentService = paymentIntentService;
        this.paymentEventService = paymentEventService;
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

    @GetMapping
    public PageResponse<PaymentResponse> listPaymentIntents(
            @RequestParam UUID merchantId,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) Instant createdAfter,
            @RequestParam(required = false) Instant createdBefore,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) String cursor
    ) {
        return paymentIntentService.listPaymentIntents(
                merchantId,
                status,
                createdAfter,
                createdBefore,
                limit,
                cursor
        );
    }
    @GetMapping("/{id}/events")
    public List<PaymentEventResponse> getPaymentEvents(@PathVariable UUID id) {
        return paymentEventService.getTimeline(id);
    }



    private <T> ResponseEntity<T> buildResponse(IdempotencyResult<T> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(result.body());
    }
}
