package com.roshan.LedgerFlow.psp;

import com.roshan.LedgerFlow.ledger.LedgerService;
import com.roshan.LedgerFlow.payment.CaptureMethod;
import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentIntentRepository;
import com.roshan.LedgerFlow.payment.PaymentStatus;
import com.roshan.LedgerFlow.payment.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PspCallbackService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final LedgerService ledgerService;

    public PspCallbackService(
            PaymentIntentRepository paymentIntentRepository,
            LedgerService ledgerService
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.ledgerService = ledgerService;
    }

    @Transactional
    public PaymentIntent handleCallback(PspCallbackRequest request) {
        PaymentIntent payment = paymentIntentRepository.findById(request.paymentIntentId())
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );

        // Duplicate callback guard: already past PROCESSING, so do nothing.
        if (payment.getStatus() != PaymentStatus.PROCESSING) {
            return payment;
        }

        payment.assignPspReference(request.pspReference());

        switch (request.outcome()) {
            case AUTHORIZED -> {
                if (payment.getCaptureMethod() == CaptureMethod.AUTOMATIC) {
                    payment.markSucceeded();
                    paymentIntentRepository.saveAndFlush(payment);
                    ledgerService.postPaymentCapture(payment);
                    return payment;
                } else {
                    payment.markAuthorized();
                }
            }
            case DECLINED, TIMEOUT -> payment.markFailed(request.failureCode());
        }

        return paymentIntentRepository.saveAndFlush(payment);
    }
}
