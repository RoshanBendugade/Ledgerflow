package com.roshan.ledgerflow.ledger;

import com.roshan.ledgerflow.common.PageResponse;
import com.roshan.ledgerflow.exception.InvalidRequestException;
import com.roshan.ledgerflow.ledger.dto.BalanceResponse;
import com.roshan.ledgerflow.ledger.dto.LedgerEntryResponse;
import com.roshan.ledgerflow.payment.PaymentIntentService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class LedgerQueryService {

    private final JdbcTemplate jdbcTemplate;
    private final PaymentIntentService paymentIntentService;

    public LedgerQueryService(
            JdbcTemplate jdbcTemplate,
            PaymentIntentService paymentIntentService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.paymentIntentService = paymentIntentService;
    }

    @Transactional(readOnly = true)
    public BalanceResponse getMerchantBalance(UUID merchantId, String currency) {
        paymentIntentService.validateMerchant(merchantId);

        List<Long> balances = jdbcTemplate.query(
                """
                SELECT balance_minor
                  FROM accounts
                 WHERE merchant_id = ?
                   AND type = 'MERCHANT_AVAILABLE'
                   AND currency = ?
                """,
                (rs, rowNum) -> rs.getLong("balance_minor"),
                merchantId,
                currency
        );

        long availableMinor = balances.isEmpty() ? 0L : balances.get(0);
        return new BalanceResponse(merchantId, currency, availableMinor);
    }

    @Transactional(readOnly = true)
    public PageResponse<LedgerEntryResponse> listMerchantEntries(
            UUID merchantId,
            String currency,
            int limit,
            String cursorToken
    ) {
        paymentIntentService.validateMerchant(merchantId);

        Long cursorId = (cursorToken != null && !cursorToken.isBlank())
                ? decodeIdCursor(cursorToken)
                : null;

        List<UUID> accountIds = jdbcTemplate.query(
                """
                SELECT id
                  FROM accounts
                 WHERE merchant_id = ?
                   AND type = 'MERCHANT_AVAILABLE'
                   AND currency = ?
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                merchantId,
                currency
        );

        if (accountIds.isEmpty()) {
            return new PageResponse<>(List.of(), false, null);
        }

        UUID accountId = accountIds.get(0);

        StringBuilder sql = new StringBuilder("""
                SELECT e.id,
                       e.transaction_id,
                       t.type AS transaction_type,
                       t.posting_key,
                       t.payment_intent_id,
                       t.refund_id,
                       e.direction,
                       e.amount_minor,
                       e.currency,
                       e.created_at
                  FROM ledger_entries e
                  JOIN ledger_transactions t ON t.id = e.transaction_id
                 WHERE e.account_id = ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(accountId);

        if (cursorId != null) {
            sql.append(" AND e.id < ?\n");
            params.add(cursorId);
        }

        sql.append(" ORDER BY e.id DESC\n");
        sql.append(" LIMIT ?");
        params.add(limit + 1);

        List<LedgerEntryResponse> rows = jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> new LedgerEntryResponse(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        rs.getString("transaction_type"),
                        rs.getString("posting_key"),
                        rs.getObject("payment_intent_id", UUID.class),
                        rs.getObject("refund_id", UUID.class),
                        rs.getString("direction"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()
                ),
                params.toArray()
        );

        boolean hasMore = rows.size() > limit;
        List<LedgerEntryResponse> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            long lastId = page.get(page.size() - 1).id();
            nextCursor = encodeIdCursor(lastId);
        }

        return new PageResponse<>(page, hasMore, nextCursor);
    }

    private String encodeIdCursor(long id) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(Long.toString(id).getBytes(StandardCharsets.UTF_8));
    }

    private long decodeIdCursor(String token) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(token);
            String raw = new String(decoded, StandardCharsets.UTF_8);
            long id = Long.parseLong(raw);
            if (id <= 0) {
                throw new IllegalArgumentException("Cursor id must be positive");
            }
            return id;
        } catch (IllegalArgumentException exception) {
            throw new InvalidRequestException("Invalid ledger cursor", exception);
        }
    }
}
