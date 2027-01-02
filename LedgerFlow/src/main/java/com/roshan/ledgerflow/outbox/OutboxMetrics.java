package com.roshan.ledgerflow.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final JdbcTemplate jdbcTemplate;
    private final boolean enabled;
    private final AtomicLong unpublishedCount = new AtomicLong(0);
    private final AtomicReference<Double> oldestAgeSeconds = new AtomicReference<>(0.0);

    public OutboxMetrics(
            JdbcTemplate jdbcTemplate,
            MeterRegistry meterRegistry,
            @Value("${outbox.metrics.enabled:true}") boolean enabled
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.enabled = enabled;

        Gauge.builder("outbox.unpublished.count", unpublishedCount, AtomicLong::get)
                .description("Number of unpublished rows waiting in outbox_events")
                .register(meterRegistry);

        Gauge.builder("outbox.unpublished.oldest.age.seconds", oldestAgeSeconds, AtomicReference::get)
                .description("Age in seconds of the oldest unpublished row in outbox_events")
                .baseUnit("seconds")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${outbox.metrics.refresh-ms:5000}")
    public void scheduledRefresh() {
        if (!enabled) {
            return;
        }
        try {
            refresh();
        } catch (Exception exception) {
            log.warn("Failed to refresh outbox metrics", exception);
        }
    }

    public void refresh() {
        jdbcTemplate.query(
                """
                SELECT COUNT(*) AS cnt,
                       COALESCE(EXTRACT(EPOCH FROM (now() - MIN(created_at))), 0) AS oldest_age_seconds
                  FROM outbox_events
                 WHERE published_at IS NULL
                """,
                rs -> {
                    unpublishedCount.set(rs.getLong("cnt"));
                    oldestAgeSeconds.set(rs.getDouble("oldest_age_seconds"));
                }
        );
    }
}
