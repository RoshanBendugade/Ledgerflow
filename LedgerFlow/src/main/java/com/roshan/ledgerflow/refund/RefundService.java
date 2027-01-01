package com.roshan.ledgerflow.refund;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.payment.InvalidStateTransitionException;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.payment.ResourceNotFoundException;
import com.roshan.ledgerflow.refund.dto.CreateRefundRequest;
import com.roshan.ledgerflow.refund.dto.RefundResponse;
import com.roshan.ledgerflow.outbox.OutboxService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import com.roshan.ledgerflow.payment.PaymentEventService;
import java.util.HashMap;
import java.util.Map;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Service
public class RefundService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final LedgerService ledgerService;
    private final JdbcTemplate jdbcTemplate;
    private final OutboxService outboxService;
    private final PaymentEventService paymentEventService;


    public RefundService(
            PaymentIntentRepository paymentIntentRepository,
            LedgerService ledgerService,
            JdbcTemplate jdbcTemplate, OutboxService outboxService,
            PaymentEventService paymentEventService
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.ledgerService = ledgerService;
        this.jdbcTemplate = jdbcTemplate;
        this.outboxService = outboxService;
        this.paymentEventService = paymentEventService;
    }


    @Transactional
    public RefundResponse createRefund(UUID merchantId, CreateRefundRequest request) {
        PaymentIntent payment = paymentIntentRepository
                .findByIdAndMerchantIdForUpdate(request.paymentIntentId(), merchantId)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );


        if (payment.getStatus() != PaymentStatus.SUCCEEDED) {
            throw new InvalidStateTransitionException(
                    "Cannot refund payment in status: " + payment.getStatus()
            );
        }

        long remaining = payment.getAmountCapturedMinor() - payment.getAmountRefundedMinor();
        long refundAmount = request.amountMinor() != null ? request.amountMinor() : remaining;

        if (remaining <= 0 || refundAmount > remaining) {
            throw new RefundValidationException(
                    "amount_exceeds_refundable",
                    "Refund amount exceeds remaining refundable amount (" + remaining + " paise)"
            );
        }

        UUID refundId = UUID.randomUUID();

        // Insert refund row first so ledger_transactions.refund_id FK succeeds.
        RefundResponse inserted = jdbcTemplate.queryForObject(
                """
                INSERT INTO refunds (id, payment_intent_id, merchant_id, amount_minor, status, reason)
                VALUES (?, ?, ?, ?, 'SUCCEEDED', ?)
                RETURNING id, payment_intent_id, merchant_id, amount_minor, status, reason, created_at, updated_at
                """,
                (rs, rowNum) -> new RefundResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("payment_intent_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("status"),
                        rs.getString("reason"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at"))
                ),
                refundId,
                payment.getId(),
                payment.getMerchantId(),
                refundAmount,
                request.reason()
        );

        // Checks merchant balance under row lock and posts balanced reversing entries.
        ledgerService.postRefund(payment, refundId, refundAmount);

        payment.addRefundedAmount(refundAmount);
        paymentIntentRepository.saveAndFlush(payment);

        Map<String, Object> eventData = new HashMap<>();
        eventData.put("refundId", refundId.toString());
        eventData.put("amountMinor", refundAmount);
        if (request.reason() != null) {
            eventData.put("reason", request.reason());
        }

        paymentEventService.record(
                payment.getId(),
                "refund_created",
                payment.getStatus(),
                payment.getStatus(),
                eventData
        );
        Map<String, Object> outboxPayload = new HashMap<>();
        outboxPayload.put("paymentIntentId", payment.getId().toString());
        outboxPayload.put("refundId", refundId.toString());
        outboxPayload.put("merchantId", payment.getMerchantId().toString());
        outboxPayload.put("amountMinor", refundAmount);
        outboxPayload.put("currency", payment.getCurrency());
        outboxPayload.put("occurredAt", Instant.now().toString());
        if (request.reason() != null) {
            outboxPayload.put("reason", request.reason());
        }

        outboxService.enqueue(
                payment.getMerchantId(),
                "refund",
                refundId,
                "refund.succeeded",
                outboxPayload
        );



        return inserted;
    }

    @Transactional(readOnly = true)
    public RefundResponse getRefund(UUID id, UUID merchantId) {
        List<RefundResponse> results = jdbcTemplate.query(
                """
                SELECT id, payment_intent_id, merchant_id, amount_minor, status, reason, created_at, updated_at
                  FROM refunds
                 WHERE id = ?
                   AND merchant_id = ?
                """,
                (rs, rowNum) -> new RefundResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("payment_intent_id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("status"),
                        rs.getString("reason"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at"))
                ),
                id,
                merchantId
        );

        if (results.isEmpty()) {
            throw new ResourceNotFoundException("Refund not found");
        }
        return results.get(0);
    }



    private Instant toInstant(Timestamp timestamp) {
        return timestamp != null ? timestamp.toInstant() : null;
    }
}
