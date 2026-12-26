package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.dto.CreatePaymentRequest;
import com.roshan.ledgerflow.psp.PaymentConfirmedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentIntentService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public PaymentIntentService(
            PaymentIntentRepository paymentIntentRepository,
            JdbcTemplate jdbcTemplate,
            ApplicationEventPublisher eventPublisher
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.eventPublisher = eventPublisher;
    }

    @Transactional(readOnly = true)
    public void validateMerchant(UUID merchantId) {

        Boolean merchantExists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM merchants WHERE id = ?)",
                Boolean.class,
                merchantId
        );

        if (!Boolean.TRUE.equals(merchantExists)) {
            throw new ResourceNotFoundException("Merchant not found");
        }
    }

    @Transactional
    public PaymentIntent createPaymentIntent(CreatePaymentRequest request) {

        // Amount is stored in the smallest currency unit (paise for INR).
        Money amount = Money.ofPaise(request.amountMinor());

        PaymentIntent paymentIntent = new PaymentIntent(
                request.merchantId(),
                amount,
                request.currency(),
                request.captureMethod(),
                request.paymentMethodToken(),
                request.description(),
                request.metadata()
        );

        return paymentIntentRepository.save(paymentIntent);
    }

    @Transactional
    public PaymentIntent confirmPaymentIntent(UUID id) {
        PaymentIntent paymentIntent = paymentIntentRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );

        paymentIntent.transitionTo(PaymentStatus.PROCESSING);

        // Flush immediately so optimistic lock conflicts roll back
        // before IdempotencyService marks the key COMPLETED.
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(paymentIntent);

        // Delivered to PspDispatcher only after the confirmation/idempotency transaction commits.
        eventPublisher.publishEvent(new PaymentConfirmedEvent(
                saved.getId(),
                saved.getPaymentMethodToken()
        ));

        return saved;
    }

    @Transactional(readOnly = true)
    public PaymentIntent getPaymentIntent(UUID id) {

        return paymentIntentRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );
    }
}
