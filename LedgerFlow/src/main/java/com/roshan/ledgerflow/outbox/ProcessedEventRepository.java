package com.roshan.ledgerflow.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ProcessedEventRepository {

    private final JdbcTemplate jdbcTemplate;

    public ProcessedEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // Returns true if inserted (first time seen), false if already processed.
    public boolean markIfUnprocessed(String consumer, long eventId) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO processed_events (consumer, event_id)
                VALUES (?, ?)
                ON CONFLICT (consumer, event_id) DO NOTHING
                """,
                consumer,
                eventId
        );
        return inserted == 1;
    }
}
