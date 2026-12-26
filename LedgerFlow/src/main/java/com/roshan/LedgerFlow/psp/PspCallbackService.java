package com.roshan.LedgerFlow.psp;

import com.roshan.LedgerFlow.ledger.LedgerService;
import com.roshan.LedgerFlow.payment.CaptureMethod;
import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentIntentRepository;
import com.roshan.LedgerFlow.payment.PaymentStatus;
import com.roshan.LedgerFlow.payment.ResourceNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PspCallbackService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final LedgerService ledgerService;
    private final TransactionTemplate transactionTemplate;

    public PspCallbackService(
            PaymentIntentRepository paymentIntentRepository,
            LedgerService ledgerService,
            PlatformTransactionManager transactionManager
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.ledgerService = ledgerService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public PaymentIntent handleCallback(PspCallbackRequest request) {
        try {
            return transactionTemplate.execute(status -> applyCallback(request));
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException exception) {
            // Lost the race to a concurrent callback: re-read outside the rolled-back tx
            // and return the winner's committed state as a harmless 200.
            return paymentIntentRepository.findById(request.paymentIntentId())
                    .orElseThrow(() ->
                            new ResourceNotFoundException("Payment intent not found")
                    );
        }
    }

    private PaymentIntent applyCallback(PspCallbackRequest request) {
        PaymentIntent payment = paymentIntentRepository.findById(request.paymentIntentId())
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );

        // Sequential duplicate guard: already past PROCESSING, so do nothing.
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
