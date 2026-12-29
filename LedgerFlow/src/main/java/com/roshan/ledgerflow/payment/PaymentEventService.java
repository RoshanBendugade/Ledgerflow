package com.roshan.ledgerflow.payment;

import com.roshan.ledgerflow.payment.dto.PaymentEventResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentEventService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final PaymentIntentRepository paymentIntentRepository;
    private static final Logger log = LoggerFactory.getLogger(PaymentEventService.class);


    public PaymentEventService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            PaymentIntentRepository paymentIntentRepository
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.paymentIntentRepository = paymentIntentRepository;
    }

    public void record(
            UUID paymentIntentId,
            String type,
            PaymentStatus fromStatus,
            PaymentStatus toStatus,
            Map<String, Object> data
    ) {
        String dataJson;
        try {
            dataJson = objectMapper.writeValueAsString(data != null ? data : Map.of());
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize payment event data", exception);
        }

        jdbcTemplate.update(
                """
                INSERT INTO payment_events (payment_intent_id, type, from_status, to_status, data)
                VALUES (?, ?, ?, ?, ?::jsonb)
                """,
                paymentIntentId,
                type,
                fromStatus != null ? fromStatus.name() : null,
                toStatus != null ? toStatus.name() : null,
                dataJson
        );
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<PaymentEventResponse> getTimeline(UUID paymentIntentId, UUID merchantId) {
        if (!paymentIntentRepository.existsByIdAndMerchantId(paymentIntentId, merchantId)) {
            throw new ResourceNotFoundException("Payment intent not found");
        }
        // ...existing query unchanged...


        return jdbcTemplate.query(
                """
                SELECT id, payment_intent_id, type, from_status, to_status, data::text AS data, created_at
                  FROM payment_events
                 WHERE payment_intent_id = ?
                 ORDER BY id ASC
                """,
                (rs, rowNum) -> {
                    long eventId = rs.getLong("id");
                    String dataJson = rs.getString("data");
                    Map<String, Object> data = Map.of();
                    if (dataJson != null && !dataJson.isBlank()) {
                        try {
                            data = objectMapper.readValue(dataJson, Map.class);
                        } catch (Exception exception) {
                            log.warn("Failed to parse data JSON for payment event {}", eventId, exception);
                            data = Map.of();
                        }
                    }



                    return new PaymentEventResponse(
                            rs.getLong("id"),
                            rs.getObject("payment_intent_id", UUID.class),
                            rs.getString("type"),
                            rs.getString("from_status"),
                            rs.getString("to_status"),
                            data,
                            rs.getObject("created_at", OffsetDateTime.class).toInstant()
                    );
                },
                paymentIntentId
        );
    }
}
