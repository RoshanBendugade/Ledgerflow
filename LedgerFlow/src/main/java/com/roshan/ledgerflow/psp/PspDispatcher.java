package com.roshan.ledgerflow.psp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class PspDispatcher {

    private static final Logger log = LoggerFactory.getLogger(PspDispatcher.class);

    private final PspSimulator pspSimulator;
    private final PspCallbackService pspCallbackService;
    private final boolean enabled;
    private final long delayMs;

    public PspDispatcher(
            PspSimulator pspSimulator,
            PspCallbackService pspCallbackService,
            @Value("${psp.dispatch.enabled:true}") boolean enabled,
            @Value("${psp.dispatch.delay-ms:0}") long delayMs
    ) {
        this.pspSimulator = pspSimulator;
        this.pspCallbackService = pspCallbackService;
        this.enabled = enabled;
        this.delayMs = delayMs;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPaymentConfirmed(PaymentConfirmedEvent event) {
        if (!enabled) {
            return;
        }

        try {
            if (delayMs > 0) {
                Thread.sleep(delayMs);
            }

            PspSimulationResult result = pspSimulator.simulate(event.paymentMethodToken());

            PspCallbackRequest callback = new PspCallbackRequest(
                    event.paymentIntentId(),
                    result.pspReference(),
                    result.outcome(),
                    result.failureCode()
            );

            pspCallbackService.handleCallback(callback);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("PSP dispatch interrupted for payment {}", event.paymentIntentId());
        } catch (Exception exception) {
            log.error("PSP dispatch failed for payment {}", event.paymentIntentId(), exception);
        }
    }
}

