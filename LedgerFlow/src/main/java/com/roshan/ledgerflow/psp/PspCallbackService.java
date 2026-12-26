package com.roshan.ledgerflow.psp;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.payment.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PspCallbackService {

    private static final Logger log = LoggerFactory.getLogger(PspCallbackService.class);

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
        } catch (OptimisticLockingFailureException | DuplicateKeyException exception) {
            // Lost a concurrent race: re-read outside the rolled-back transaction.
            PaymentIntent current = paymentIntentRepository.findById(request.paymentIntentId())
                    .orElseThrow(() ->
                            new ResourceNotFoundException("Payment intent not found")
                    );

            if (current.getStatus() == PaymentStatus.PROCESSING) {
                log.error(
                        "Callback conflict for payment {} but status is still PROCESSING",
                        request.paymentIntentId(),
                        exception
                );
                throw exception;
            }

            return current;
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
