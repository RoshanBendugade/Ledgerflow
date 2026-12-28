package com.roshan.ledgerflow.psp;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentEventService;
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

import java.util.Map;

@Service
public class PspCallbackService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final LedgerService ledgerService;
    private final PaymentEventService paymentEventService;
    private final TransactionTemplate transactionTemplate;
    private static final Logger log = LoggerFactory.getLogger(PspCallbackService.class);


    public PspCallbackService(
            PaymentIntentRepository paymentIntentRepository,
            LedgerService ledgerService,
            PaymentEventService paymentEventService,
            PlatformTransactionManager transactionManager
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.ledgerService = ledgerService;
        this.paymentEventService = paymentEventService;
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

        PaymentStatus previousStatus = payment.getStatus();
        payment.assignPspReference(request.pspReference());

        Map<String, Object> eventData = new java.util.HashMap<>();
        eventData.put("pspReference", request.pspReference());

        switch (request.outcome()) {
            case AUTHORIZED -> {
                if (payment.getCaptureMethod() == CaptureMethod.AUTOMATIC) {
                    payment.markSucceeded();
                    paymentIntentRepository.saveAndFlush(payment);
                    ledgerService.postPaymentCapture(payment);
                    paymentEventService.record(
                            payment.getId(),
                            "captured",
                            previousStatus,
                            payment.getStatus(),
                            eventData
                    );
                    return payment;
                } else {
                    payment.markAuthorized();
                    paymentIntentRepository.saveAndFlush(payment);
                    paymentEventService.record(
                            payment.getId(),
                            "authorized",
                            previousStatus,
                            payment.getStatus(),
                            eventData
                    );
                    return payment;
                }
            }
            case DECLINED, TIMEOUT -> {
                payment.markFailed(request.failureCode());
                if (request.failureCode() != null) {
                    eventData.put("failureCode", request.failureCode());
                }
                paymentIntentRepository.saveAndFlush(payment);
                paymentEventService.record(
                        payment.getId(),
                        "failed",
                        previousStatus,
                        payment.getStatus(),
                        eventData
                );
                return payment;
            }
        }

        return paymentIntentRepository.saveAndFlush(payment);
    }

}
