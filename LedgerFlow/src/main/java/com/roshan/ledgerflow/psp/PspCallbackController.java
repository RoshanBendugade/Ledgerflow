package com.roshan.ledgerflow.psp;

import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.dto.PaymentResponse;
import com.roshan.ledgerflow.exception.InvalidRequestException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;


import java.util.Set;

@RestController
@RequestMapping("/internal/psp/callbacks")
public class PspCallbackController {

    private final PspCallbackService pspCallbackService;
    private final PspSignatureVerifier signatureVerifier;
    private final ObjectMapper objectMapper;
    private final Validator validator;

    public PspCallbackController(
            PspCallbackService pspCallbackService,
            PspSignatureVerifier signatureVerifier,
            ObjectMapper objectMapper,
            Validator validator
    ) {
        this.pspCallbackService = pspCallbackService;
        this.signatureVerifier = signatureVerifier;
        this.objectMapper = objectMapper;
        this.validator = validator;
    }

    @PostMapping
    public ResponseEntity<PaymentResponse> receiveCallback(
            @RequestHeader(value = "X-PSP-Signature", required = false) String signature,
            @RequestBody byte[] rawBody
    ) {
        if (!signatureVerifier.verify(rawBody, signature)) {
            throw new InvalidSignatureException("Invalid or missing PSP signature");
        }

        PspCallbackRequest request;
        try {
            request = objectMapper.readValue(rawBody, PspCallbackRequest.class);
        } catch (JacksonException exception) {
            throw new InvalidRequestException("Invalid JSON payload", exception);
        }


        Set<ConstraintViolation<PspCallbackRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }

        PaymentIntent updated = pspCallbackService.handleCallback(request);
        return ResponseEntity.ok(PaymentResponse.from(updated));
    }
}
