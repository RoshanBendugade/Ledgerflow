package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.auth.MerchantContext;
import com.roshan.ledgerflow.common.PageResponse;
import com.roshan.ledgerflow.idempotency.IdempotencyResult;
import com.roshan.ledgerflow.idempotency.IdempotencyService;
import com.roshan.ledgerflow.payment.dto.CreatePaymentRequest;
import com.roshan.ledgerflow.payment.dto.PaymentEventResponse;
import com.roshan.ledgerflow.payment.dto.PaymentResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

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
        UUID merchantId = MerchantContext.get().merchantId();

        IdempotencyResult<PaymentResponse> result =
                idempotencyService.execute(
                        merchantId,
                        idempotencyKey,
                        "POST",
                        "/v1/payment-intents",
                        request,
                        HttpStatus.CREATED.value(),
                        PaymentResponse.class,
                        () -> {
                            PaymentIntent paymentIntent =
                                    paymentIntentService.createPaymentIntent(merchantId, request);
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
        UUID merchantId = MerchantContext.get().merchantId();
        paymentIntentService.getPaymentIntent(id, merchantId);

        IdempotencyResult<PaymentResponse> result =
                idempotencyService.execute(
                        merchantId,
                        idempotencyKey,
                        "POST",
                        "/v1/payment-intents/" + id + "/confirm",
                        Map.of(),
                        HttpStatus.ACCEPTED.value(),
                        PaymentResponse.class,
                        () -> {
                            PaymentIntent confirmed =
                                    paymentIntentService.confirmPaymentIntent(id, merchantId);
                            return PaymentResponse.from(confirmed);
                        }
                );

        return buildResponse(result);
    }

    @GetMapping
    public PageResponse<PaymentResponse> listPaymentIntents(
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) Instant createdAfter,
            @RequestParam(required = false) Instant createdBefore,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) String cursor
    ) {
        UUID merchantId = MerchantContext.get().merchantId();
        return paymentIntentService.listPaymentIntents(
                merchantId,
                status,
                createdAfter,
                createdBefore,
                limit,
                cursor
        );
    }

    @GetMapping("/{id}")
    public PaymentResponse getPaymentIntent(@PathVariable UUID id) {
        UUID merchantId = MerchantContext.get().merchantId();
        return PaymentResponse.from(paymentIntentService.getPaymentIntent(id, merchantId));
    }

    @GetMapping("/{id}/events")
    public List<PaymentEventResponse> getPaymentEvents(@PathVariable UUID id) {
        UUID merchantId = MerchantContext.get().merchantId();
        return paymentEventService.getTimeline(id, merchantId);
    }

    private <T> ResponseEntity<T> buildResponse(IdempotencyResult<T> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.statusCode());
        if (result.replayed()) {
            builder.header("Idempotent-Replayed", "true");
        }
        return builder.body(result.body());
    }
}
