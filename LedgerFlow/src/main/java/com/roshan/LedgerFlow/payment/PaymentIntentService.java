package com.roshan.LedgerFlow.payment;

import com.roshan.LedgerFlow.money.Money;
import com.roshan.LedgerFlow.payment.dto.CreatePaymentRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentIntentService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final JdbcTemplate jdbcTemplate;

    public PaymentIntentService(
            PaymentIntentRepository paymentIntentRepository,
            JdbcTemplate jdbcTemplate
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.jdbcTemplate = jdbcTemplate;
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

        // Verify that the merchant exists before creating the payment intent.
        Boolean merchantExists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM merchants WHERE id = ?)",
                Boolean.class,
                request.merchantId()
        );

        if (!Boolean.TRUE.equals(merchantExists)) {
            throw new ResourceNotFoundException("Merchant not found");
        }

        // Amount is stored in the smallest currency unit (paise for INR).
        Money amount = Money.ofPaise(request.amountMinor());

        PaymentIntent paymentIntent = new PaymentIntent(
                request.merchantId(),
                amount,
                request.currency(),
                request.captureMethod(),
                request.description()
        );

        return paymentIntentRepository.save(paymentIntent);
    }

    @Transactional(readOnly = true)
    public PaymentIntent getPaymentIntent(UUID id) {

        return paymentIntentRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );
    }
}