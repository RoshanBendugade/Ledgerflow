package com.roshan.LedgerFlow.psp;

import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.dto.PaymentResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/psp/callbacks")
public class PspCallbackController {

    private final PspCallbackService pspCallbackService;

    public PspCallbackController(PspCallbackService pspCallbackService) {
        this.pspCallbackService = pspCallbackService;
    }

    @PostMapping
    public ResponseEntity<PaymentResponse> receiveCallback(
            @Valid @RequestBody PspCallbackRequest request
    ) {
        PaymentIntent updated = pspCallbackService.handleCallback(request);
        return ResponseEntity.ok(PaymentResponse.from(updated));
    }
}
