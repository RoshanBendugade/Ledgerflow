package com.roshan.ledgerflow.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class PaymentEventLoggerConsumer {

    public static final String CONSUMER_NAME = "payment-event-logger";

    private static final Logger log = LoggerFactory.getLogger(PaymentEventLoggerConsumer.class);

    private final ProcessedEventRepository processedEventRepository;
    private final ObjectMapper objectMapper;

    public PaymentEventLoggerConsumer(
            ProcessedEventRepository processedEventRepository,
            ObjectMapper objectMapper
    ) {
        this.processedEventRepository = processedEventRepository;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "${outbox.relay.topic:payments.events}",
            groupId = CONSUMER_NAME,
            autoStartup = "${kafka.consumers.enabled:true}"
    )
    public void onMessage(String messageJson) {
        handleMessage(messageJson);
    }

    @Transactional
    public boolean handleMessage(String messageJson) {
        JsonNode envelope;
        try {
            envelope = objectMapper.readTree(messageJson);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to parse Kafka event envelope", exception);
        }

        JsonNode eventIdNode = envelope.get("eventId");
        if (eventIdNode == null || eventIdNode.isNull()) {
            throw new IllegalStateException("Kafka event envelope is missing eventId");
        }

        long eventId = eventIdNode.asLong();

        // Insert first inside the transaction; if it already exists, skip silently.
        if (!processedEventRepository.markIfUnprocessed(CONSUMER_NAME, eventId)) {
            log.debug("Skipping duplicate event {} for consumer {}", eventId, CONSUMER_NAME);
            return false;
        }

        String eventType = envelope.hasNonNull("eventType") ? envelope.get("eventType").asString() : "unknown";
        String aggregateId = envelope.hasNonNull("aggregateId") ? envelope.get("aggregateId").asString() : "unknown";
        String merchantId = envelope.hasNonNull("merchantId") ? envelope.get("merchantId").asString() : "unknown";

        log.info(
                "Processed event id={} type={} aggregateId={} merchantId={}",
                eventId,
                eventType,
                aggregateId,
                merchantId
        );
        return true;
    }
}
