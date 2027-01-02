package com.roshan.ledgerflow;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.outbox.OutboxRelay;
import com.roshan.ledgerflow.outbox.OutboxService;
import com.roshan.ledgerflow.outbox.PaymentEventLoggerConsumer;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.psp.PspCallbackRequest;
import com.roshan.ledgerflow.psp.PspCallbackService;
import com.roshan.ledgerflow.psp.PspOutcome;
import com.roshan.ledgerflow.refund.RefundService;
import com.roshan.ledgerflow.refund.RefundValidationException;
import com.roshan.ledgerflow.refund.dto.CreateRefundRequest;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "outbox.relay.enabled=false",
        "kafka.consumers.enabled=false",
        "outbox.relay.send-timeout-seconds=2",
        "spring.kafka.producer.properties.max.block.ms=1500",
        "spring.kafka.producer.properties.request.timeout.ms=1500",
        "spring.kafka.producer.properties.delivery.timeout.ms=2000"
})
@Import(TestcontainersConfiguration.class)
class OutboxKafkaTestcontainersIntegrationTest {

    private static final String TOPIC = "payments.events";

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:latest");

    static {
        KAFKA.start();
    }

    @DynamicPropertySource
    static void registerKafkaProps(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private PaymentEventLoggerConsumer consumer;

    @Autowired
    private PspCallbackService pspCallbackService;

    @Autowired
    private RefundService refundService;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void resetOutbox() {
        jdbcTemplate.update("DELETE FROM outbox_events");
    }

    private UUID createMerchant() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Kafka Outbox Merchant",
                "koutbox-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private PaymentIntent createProcessingPayment(UUID merchantId, long amountPaise) {
        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Kafka outbox test",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        return paymentIntentRepository.saveAndFlush(payment);
    }

    private KafkaConsumer<String, String> newConsumer(String groupId) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId + "-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        KafkaConsumer<String, String> kafkaConsumer = new KafkaConsumer<>(props);
        kafkaConsumer.subscribe(Collections.singletonList(TOPIC));
        return kafkaConsumer;
    }

    private List<ConsumerRecord<String, String>> pollForEventIds(
            KafkaConsumer<String, String> kafkaConsumer,
            Set<Long> targetEventIds,
            int expectedTotal
    ) throws Exception {
        List<ConsumerRecord<String, String>> matched = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && matched.size() < expectedTotal) {
            ConsumerRecords<String, String> records = kafkaConsumer.poll(Duration.ofMillis(250));
            for (ConsumerRecord<String, String> record : records) {
                JsonNode node = objectMapper.readTree(record.value());
                if (targetEventIds.contains(node.get("eventId").asLong())) {
                    matched.add(record);
                }
            }
        }
        return matched;
    }

    @Test
    void successfulCaptureCreatesExactlyOneOutboxRow() {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);

        pspCallbackService.handleCallback(new PspCallbackRequest(
                payment.getId(),
                "psp_tc_" + UUID.randomUUID(),
                PspOutcome.AUTHORIZED,
                null
        ));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE merchant_id = ? AND event_type = 'payment_intent.succeeded'",
                Integer.class,
                merchantId
        );
        assertEquals(1, count);
    }

    @Test
    void failedPostingRollbackLeavesNoOutboxRow() {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);
        payment.markSucceeded();
        payment = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(payment);

        final UUID paymentId = payment.getId();
        assertThrows(
                RefundValidationException.class,
                () -> refundService.createRefund(
                        merchantId,
                        new CreateRefundRequest(paymentId, 50000L, "rollback_check")
                )
        );

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE merchant_id = ? AND event_type = 'refund.succeeded'",
                Integer.class,
                merchantId
        );
        assertEquals(0, count);
    }

    @Test
    void relayPublishesRowAndMarksItPublished() throws Exception {
        UUID merchantId = createMerchant();
        UUID paymentId = UUID.randomUUID();
        outboxService.enqueue(
                merchantId,
                "payment_intent",
                paymentId,
                "payment_intent.succeeded",
                Map.of(
                        "paymentIntentId", paymentId.toString(),
                        "merchantId", merchantId.toString(),
                        "amountMinor", 50000L,
                        "currency", "INR"
                )
        );

        Long eventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE merchant_id = ?",
                Long.class,
                merchantId
        );

        int published = outboxRelay.publishBatch();
        assertEquals(1, published);

        Integer unpublished = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE id = ? AND published_at IS NULL",
                Integer.class,
                eventId
        );
        assertEquals(0, unpublished);

        try (var kafkaConsumer = newConsumer("relay-verify")) {
            var records = pollForEventIds(kafkaConsumer, Set.of(eventId), 1);
            assertEquals(1, records.size());
            assertEquals(paymentId.toString(), records.get(0).key());
        }
    }

    @Test
    void withKafkaPausedRowsStayUnpublishedThenPublishAfterResume() throws Exception {
        UUID merchantId = createMerchant();
        UUID paymentId = UUID.randomUUID();
        outboxService.enqueue(
                merchantId,
                "payment_intent",
                paymentId,
                "payment_intent.succeeded",
                Map.of(
                        "paymentIntentId", paymentId.toString(),
                        "merchantId", merchantId.toString(),
                        "amountMinor", 50000L,
                        "currency", "INR"
                )
        );

        Long eventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE merchant_id = ?",
                Long.class,
                merchantId
        );

        // Pause keeps the exact same mapped port so recovery works cleanly after unpause.
        var dockerClient = KAFKA.getDockerClient();
        dockerClient.pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            assertThrows(IllegalStateException.class, () -> outboxRelay.publishBatch());
            Integer stillUnpublished = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM outbox_events WHERE id = ? AND published_at IS NULL",
                    Integer.class,
                    eventId
            );
            assertEquals(1, stillUnpublished);
        } finally {
            dockerClient.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        int published = outboxRelay.publishBatch();
        assertEquals(1, published);

        try (var kafkaConsumer = newConsumer("resume-verify")) {
            var records = pollForEventIds(kafkaConsumer, Set.of(eventId), 1);
            assertEquals(1, records.size());
        }
    }

    @Test
    void forcedCrashBetweenSendAndMarkDeliversDuplicateAndConsumerProcessesOnce() throws Exception {
        UUID merchantId = createMerchant();
        UUID paymentId = UUID.randomUUID();
        outboxService.enqueue(
                merchantId,
                "payment_intent",
                paymentId,
                "payment_intent.succeeded",
                Map.of(
                        "paymentIntentId", paymentId.toString(),
                        "merchantId", merchantId.toString(),
                        "amountMinor", 50000L,
                        "currency", "INR"
                )
        );

        Long eventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE merchant_id = ?",
                Long.class,
                merchantId
        );

        // Simulate a crash right after broker ack but BEFORE published_at was committed.
        String firstEnvelope = """
                {
                    "eventId": %d,
                    "eventType": "payment_intent.succeeded",
                    "aggregateType": "payment_intent",
                    "aggregateId": "%s",
                    "merchantId": "%s",
                    "payload": {"paymentIntentId": "%s", "amountMinor": 50000, "currency": "INR"}
                }
                """.formatted(eventId, paymentId, merchantId, paymentId);
        kafkaTemplate.send(TOPIC, paymentId.toString(), firstEnvelope).get(5, TimeUnit.SECONDS);

        // Relay retries and sends the same eventId a second time.
        assertEquals(1, outboxRelay.publishBatch());

        try (var kafkaConsumer = newConsumer("dup-verify")) {
            var records = pollForEventIds(kafkaConsumer, Set.of(eventId), 2);
            assertEquals(2, records.size(), "Expected duplicate delivery from at-least-once relay");

            boolean firstResult = consumer.handleMessage(records.get(0).value());
            boolean secondResult = consumer.handleMessage(records.get(1).value());

            assertTrue(firstResult);
            assertFalse(secondResult);
        }

        Integer processedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE consumer = ? AND event_id = ?",
                Integer.class,
                PaymentEventLoggerConsumer.CONSUMER_NAME,
                eventId
        );
        assertEquals(1, processedCount);
    }

    @Test
    void twoRelaysRunningTogetherNeverPublishSameRowTwice() throws Exception {
        UUID merchantId = createMerchant();
        int rowCount = 10;
        Set<Long> eventIds = new HashSet<>();

        for (int i = 0; i < rowCount; i++) {
            UUID paymentId = UUID.randomUUID();
            outboxService.enqueue(
                    merchantId,
                    "payment_intent",
                    paymentId,
                    "payment_intent.succeeded",
                    Map.of(
                            "paymentIntentId", paymentId.toString(),
                            "merchantId", merchantId.toString(),
                            "amountMinor", 50000L,
                            "currency", "INR"
                    )
            );
        }

        eventIds.addAll(jdbcTemplate.queryForList(
                "SELECT id FROM outbox_events WHERE merchant_id = ?",
                Long.class,
                merchantId
        ));
        assertEquals(rowCount, eventIds.size());

        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> r1 = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(10, TimeUnit.SECONDS);
                return outboxRelay.publishBatch();
            });
            Future<Integer> r2 = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(10, TimeUnit.SECONDS);
                return outboxRelay.publishBatch();
            });

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
            startLatch.countDown();

            int totalPublished = r1.get(20, TimeUnit.SECONDS) + r2.get(20, TimeUnit.SECONDS);
            assertEquals(rowCount, totalPublished, "Combined relays must publish each row once");
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }

        try (var kafkaConsumer = newConsumer("skip-locked-verify")) {
            var records = pollForEventIds(kafkaConsumer, eventIds, rowCount);
            assertEquals(rowCount, records.size());

            // Poll briefly more to ensure no duplicates arrived.
            ConsumerRecords<String, String> extra = kafkaConsumer.poll(Duration.ofMillis(500));
            for (ConsumerRecord<String, String> record : extra) {
                JsonNode node = objectMapper.readTree(record.value());
                assertFalse(eventIds.contains(node.get("eventId").asLong()),
                        "Duplicate message detected for eventId " + node.get("eventId").asLong());
            }
        }
    }
}
