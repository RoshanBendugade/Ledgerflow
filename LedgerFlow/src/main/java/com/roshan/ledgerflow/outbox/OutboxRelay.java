package com.roshan.ledgerflow.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final String topic;
    private final long sendTimeoutSeconds;

    public OutboxRelay(
            JdbcTemplate jdbcTemplate,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            @Value("${outbox.relay.enabled:true}") boolean enabled,
            @Value("${outbox.relay.topic:payments.events}") String topic,
            @Value("${outbox.relay.send-timeout-seconds:5}") long sendTimeoutSeconds
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.topic = topic;
        this.sendTimeoutSeconds = sendTimeoutSeconds;
    }

    private record OutboxRow(
            long id,
            UUID merchantId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson
    ) {
    }

    @Scheduled(fixedDelayString = "${outbox.relay.fixed-delay-ms:1000}")
    public void poll() {
        if (!enabled) {
            return;
        }

        try {
            publishBatch();
        } catch (Exception exception) {
            log.warn("Outbox relay batch failed; rows remain unpublished for retry", exception);
        }
    }

    @Transactional
    public int publishBatch() {
        List<OutboxRow> rows = jdbcTemplate.query(
                """
                SELECT id, merchant_id, aggregate_type, aggregate_id, event_type, payload::text AS payload
                  FROM outbox_events
                 WHERE published_at IS NULL
                 ORDER BY id
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new OutboxRow(
                        rs.getLong("id"),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("aggregate_type"),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload")
                ),
                BATCH_SIZE
        );

        if (rows.isEmpty()) {
            return 0;
        }

        for (OutboxRow row : rows) {
            String messageKey = extractPaymentKey(row);
            String messageValue = buildEnvelope(row);

            try {
                // Wait synchronously for broker acknowledgement before marking published.
                kafkaTemplate.send(topic, messageKey, messageValue)
                        .get(sendTimeoutSeconds, TimeUnit.SECONDS);
            } catch (Exception exception) {
                throw new IllegalStateException(
                        "Failed to publish outbox event " + row.id() + " to Kafka topic " + topic,
                        exception
                );
            }

            jdbcTemplate.update(
                    "UPDATE outbox_events SET published_at = now() WHERE id = ?",
                    row.id()
            );
        }

        return rows.size();
    }

    private String extractPaymentKey(OutboxRow row) {
        try {
            JsonNode payload = objectMapper.readTree(row.payloadJson());
            JsonNode paymentIdNode = payload.get("paymentIntentId");
            if (paymentIdNode != null && !paymentIdNode.isNull()) {
                return paymentIdNode.asString();
            }
        } catch (Exception exception) {
            log.warn("Failed to extract paymentIntentId for outbox event {}", row.id(), exception);
        }
        return row.aggregateId().toString();
    }

    private String buildEnvelope(OutboxRow row) {
        try {
            JsonNode payloadNode = objectMapper.readTree(row.payloadJson());
            Map<String, Object> envelope = Map.of(
                    "eventId", row.id(),
                    "eventType", row.eventType(),
                    "aggregateType", row.aggregateType(),
                    "aggregateId", row.aggregateId().toString(),
                    "merchantId", row.merchantId().toString(),
                    "payload", payloadNode
            );
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize outbox envelope for event " + row.id(), exception);
        }
    }
}
