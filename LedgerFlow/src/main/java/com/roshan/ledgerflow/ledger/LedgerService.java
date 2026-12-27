package com.roshan.ledgerflow.ledger;

import com.roshan.ledgerflow.payment.PaymentIntent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class LedgerService {

    // 2% platform fee (200 basis points).
    private static final long PLATFORM_FEE_BPS = 200L;

    private final JdbcTemplate jdbcTemplate;

    public LedgerService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private record LockedAccount(
            UUID id,
            String type,
            String normalSide,
            long balanceMinor
    ) {
    }

    @Transactional
    public UUID postPaymentCapture(PaymentIntent payment) {
        String postingKey = "capture:" + payment.getId();
        return postPaymentCaptureWithKey(payment, postingKey);
    }

    @Transactional
    public UUID postRefund(
            PaymentIntent payment,
            UUID refundId,
            long amountMinor
    ) {
        String currency = payment.getCurrency();
        UUID merchantId = payment.getMerchantId();

        UUID merchantAvailableId = findMerchantAccountId(merchantId, currency);
        UUID pspClearingId = findPlatformAccountId("PSP_CLEARING", currency);

        // Lock both accounts in ascending UUID order to prevent deadlocks.
        List<UUID> sortedIds = List.of(merchantAvailableId, pspClearingId)
                .stream()
                .sorted(Comparator.naturalOrder())
                .toList();

        List<LockedAccount> lockedAccounts = jdbcTemplate.query(
                """
                SELECT id, type, normal_side, balance_minor
                FROM accounts
                WHERE id IN (?, ?)
                ORDER BY id
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedAccount(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("normal_side"),
                        rs.getLong("balance_minor")
                ),
                sortedIds.get(0),
                sortedIds.get(1)
        );

        Map<UUID, LockedAccount> accountsById = lockedAccounts.stream()
                .collect(Collectors.toMap(LockedAccount::id, a -> a));

        LockedAccount merchantAccount = accountsById.get(merchantAvailableId);
        if (merchantAccount.balanceMinor() < amountMinor) {
            throw new com.roshan.ledgerflow.refund.RefundValidationException(
                    "insufficient_balance",
                    "Merchant balance is insufficient for this refund"
            );
        }

        UUID transactionId = UUID.randomUUID();
        String postingKey = "refund:" + refundId;

        jdbcTemplate.update(
                """
                INSERT INTO ledger_transactions (id, type, posting_key, payment_intent_id, refund_id, description)
                VALUES (?, 'REFUND', ?, ?, ?, ?)
                """,
                transactionId,
                postingKey,
                payment.getId(),
                refundId,
                "Refund " + refundId + " for payment intent " + payment.getId()
        );

        // 1. DEBIT MERCHANT_AVAILABLE (reduces liability balance)
        postEntryAndUpdateBalance(
                transactionId,
                merchantAccount,
                "DEBIT",
                amountMinor,
                currency
        );

        // 2. CREDIT PSP_CLEARING (reduces clearing asset balance)
        postEntryAndUpdateBalance(
                transactionId,
                accountsById.get(pspClearingId),
                "CREDIT",
                amountMinor,
                currency
        );

        return transactionId;
    }


    @Transactional
    public UUID postPaymentCaptureWithKey(PaymentIntent payment, String postingKey) {
        long grossMinor = payment.getAmountMinor();
        long feeMinor = (grossMinor * PLATFORM_FEE_BPS) / 10_000L;
        long merchantNetMinor = grossMinor - feeMinor;

        if (feeMinor <= 0 || merchantNetMinor <= 0) {
            throw new IllegalArgumentException(
                    "Payment amount too small for 3-entry ledger split: " + grossMinor
            );
        }

        String currency = payment.getCurrency();
        UUID merchantId = payment.getMerchantId();

        // Ensure the merchant's available account exists.
        jdbcTemplate.update(
                """
                INSERT INTO accounts (merchant_id, type, currency, normal_side)
                VALUES (?, 'MERCHANT_AVAILABLE', ?, 'CREDIT')
                ON CONFLICT (merchant_id, type, currency) WHERE merchant_id IS NOT NULL
                DO NOTHING
                """,
                merchantId,
                currency
        );

        UUID pspClearingId = findPlatformAccountId("PSP_CLEARING", currency);
        UUID platformFeesId = findPlatformAccountId("PLATFORM_FEES", currency);
        UUID merchantAvailableId = findMerchantAccountId(merchantId, currency);

        // Lock all 3 accounts in ascending UUID order to prevent deadlocks.
        List<UUID> sortedIds = List.of(pspClearingId, platformFeesId, merchantAvailableId)
                .stream()
                .sorted(Comparator.naturalOrder())
                .toList();

        List<LockedAccount> lockedAccounts = jdbcTemplate.query(
                """
                SELECT id, type, normal_side, balance_minor
                FROM accounts
                WHERE id IN (?, ?, ?)
                ORDER BY id
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedAccount(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("normal_side"),
                        rs.getLong("balance_minor")
                ),
                sortedIds.get(0),
                sortedIds.get(1),
                sortedIds.get(2)
        );

        Map<UUID, LockedAccount> accountsById = lockedAccounts.stream()
                .collect(Collectors.toMap(LockedAccount::id, a -> a));

        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_transactions (id, type, posting_key, payment_intent_id, description)
                VALUES (?, 'PAYMENT_CAPTURE', ?, ?, ?)
                """,
                transactionId,
                postingKey,
                payment.getId(),
                "Capture for payment intent " + payment.getId()
        );

        // 1. DEBIT PSP_CLEARING (gross)
        postEntryAndUpdateBalance(
                transactionId,
                accountsById.get(pspClearingId),
                "DEBIT",
                grossMinor,
                currency
        );

        // 2. CREDIT MERCHANT_AVAILABLE (gross - fee)
        postEntryAndUpdateBalance(
                transactionId,
                accountsById.get(merchantAvailableId),
                "CREDIT",
                merchantNetMinor,
                currency
        );

        // 3. CREDIT PLATFORM_FEES (fee)
        postEntryAndUpdateBalance(
                transactionId,
                accountsById.get(platformFeesId),
                "CREDIT",
                feeMinor,
                currency
        );

        return transactionId;
    }

    private void postEntryAndUpdateBalance(
            UUID transactionId,
            LockedAccount account,
            String direction,
            long amountMinor,
            String currency
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entries (transaction_id, account_id, direction, amount_minor, currency)
                VALUES (?, ?, ?, ?, ?)
                """,
                transactionId,
                account.id(),
                direction,
                amountMinor,
                currency
        );

        long delta = direction.equals(account.normalSide()) ? amountMinor : -amountMinor;
        jdbcTemplate.update(
                """
                UPDATE accounts
                SET balance_minor = balance_minor + ?,
                    version = version + 1,
                    updated_at = now()
                WHERE id = ?
                """,
                delta,
                account.id()
        );
    }

    private UUID findPlatformAccountId(String type, String currency) {
        return jdbcTemplate.queryForObject(
                """
                SELECT id FROM accounts
                WHERE merchant_id IS NULL AND type = ? AND currency = ?
                """,
                UUID.class,
                type,
                currency
        );
    }

    private UUID findMerchantAccountId(UUID merchantId, String currency) {
        return jdbcTemplate.queryForObject(
                """
                SELECT id FROM accounts
                WHERE merchant_id = ? AND type = 'MERCHANT_AVAILABLE' AND currency = ?
                """,
                UUID.class,
                merchantId,
                currency
        );
    }
}
