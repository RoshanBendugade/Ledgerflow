package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.common.KeysetCursor;
import com.roshan.ledgerflow.common.PageResponse;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.dto.CreatePaymentRequest;
import com.roshan.ledgerflow.payment.dto.PaymentResponse;
import com.roshan.ledgerflow.psp.PaymentConfirmedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import com.roshan.ledgerflow.exception.InvalidRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentIntentService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final PaymentEventService paymentEventService;
    private static final Logger log = LoggerFactory.getLogger(PaymentIntentService.class);


    public PaymentIntentService(
            PaymentIntentRepository paymentIntentRepository,
            JdbcTemplate jdbcTemplate,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            PaymentEventService paymentEventService
    ) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.paymentEventService = paymentEventService;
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

        PaymentIntent saved = paymentIntentRepository.saveAndFlush(paymentIntent);
        paymentEventService.record(
                saved.getId(),
                "created",
                null,
                saved.getStatus(),
                Map.of("amountMinor", saved.getAmountMinor(), "currency", saved.getCurrency())
        );
        return saved;
    }

    @Transactional
    public PaymentIntent confirmPaymentIntent(UUID id) {
        PaymentIntent paymentIntent = paymentIntentRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );

        PaymentStatus previousStatus = paymentIntent.getStatus();
        paymentIntent.transitionTo(PaymentStatus.PROCESSING);

        // Flush immediately so optimistic lock conflicts roll back
        // before IdempotencyService marks the key COMPLETED.
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(paymentIntent);

        paymentEventService.record(
                saved.getId(),
                "confirmed",
                previousStatus,
                saved.getStatus(),
                Map.of()
        );

        // Delivered to PspDispatcher only after the confirmation/idempotency transaction commits.
        eventPublisher.publishEvent(new PaymentConfirmedEvent(
                saved.getId(),
                saved.getPaymentMethodToken()
        ));

        return saved;
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public PageResponse<PaymentResponse> listPaymentIntents(
            UUID merchantId,
            PaymentStatus status,
            Instant createdAfter,
            Instant createdBefore,
            int limit,
            String cursorToken
    ) {
        if (createdAfter != null && createdBefore != null && createdAfter.isAfter(createdBefore)) {
            throw new InvalidRequestException("createdAfter must not be after createdBefore", null);
        }

        KeysetCursor cursor = (cursorToken != null && !cursorToken.isBlank())
                ? KeysetCursor.decode(cursorToken)
                : null;

        StringBuilder sql = new StringBuilder("""
                SELECT id, merchant_id, amount_minor, amount_captured_minor, amount_refunded_minor,
                       currency, status, capture_method, payment_method_token,
                       psp_reference, failure_code, description, metadata::text AS metadata,
                       created_at, updated_at
                  FROM payment_intents
                 WHERE merchant_id = ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(merchantId);

        if (status != null) {
            sql.append(" AND status = ?\n");
            params.add(status.name());
        }
        if (createdAfter != null) {
            sql.append(" AND created_at >= ?\n");
            params.add(OffsetDateTime.ofInstant(createdAfter, ZoneOffset.UTC));
        }
        if (createdBefore != null) {
            sql.append(" AND created_at <= ?\n");
            params.add(OffsetDateTime.ofInstant(createdBefore, ZoneOffset.UTC));
        }
        if (cursor != null) {
            sql.append(" AND (created_at, id) < (?, ?)\n");
            params.add(OffsetDateTime.ofInstant(cursor.createdAt(), ZoneOffset.UTC));
            params.add(cursor.id());
        }

        sql.append(" ORDER BY created_at DESC, id DESC\n");
        sql.append(" LIMIT ?");
        params.add(limit + 1);

        List<PaymentResponse> rows = jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> {
                    UUID paymentId = rs.getObject("id", UUID.class);
                    String metadataJson = rs.getString("metadata");
                    Map<String, Object> metadata = Map.of();
                    if (metadataJson != null && !metadataJson.isBlank()) {
                        try {
                            metadata = objectMapper.readValue(metadataJson, Map.class);
                        } catch (Exception exception) {
                            log.warn("Failed to parse metadata JSON for payment {}", paymentId, exception);
                            metadata = Map.of();
                        }
                    }

                    return new PaymentResponse(
                            paymentId,
                            rs.getObject("merchant_id", UUID.class),
                            rs.getLong("amount_minor"),
                            rs.getLong("amount_captured_minor"),
                            rs.getLong("amount_refunded_minor"),
                            rs.getString("currency"),
                            PaymentStatus.valueOf(rs.getString("status")),
                            CaptureMethod.valueOf(rs.getString("capture_method")),
                            rs.getString("payment_method_token"),
                            rs.getString("psp_reference"),
                            rs.getString("failure_code"),
                            rs.getString("description"),
                            metadata,
                            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                            rs.getObject("updated_at", OffsetDateTime.class).toInstant()
                    );
                },
                params.toArray()
        );

        boolean hasMore = rows.size() > limit;
        List<PaymentResponse> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            PaymentResponse last = page.get(page.size() - 1);
            nextCursor = new KeysetCursor(last.createdAt(), last.id()).encode();
        }

        return new PageResponse<>(page, hasMore, nextCursor);
    }


    @Transactional(readOnly = true)
    public PaymentIntent getPaymentIntent(UUID id) {

        return paymentIntentRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Payment intent not found")
                );
    }
}
