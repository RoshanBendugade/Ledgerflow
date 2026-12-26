
package com.roshan.LedgerFlow;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	private UUID getAccountId(String accountType) {
		return jdbcTemplate.queryForObject(
				"SELECT id FROM accounts WHERE type = ? AND currency = 'INR'",
				UUID.class,
				accountType
		);
	}

	private void insertLedgerTransaction(UUID transactionId) {
		jdbcTemplate.update(
				"""
                INSERT INTO ledger_transactions
                    (id, type, posting_key, description)
                VALUES (?, 'ADJUSTMENT', ?, ?)
                """,
				transactionId,
				"test:" + UUID.randomUUID(),
				"Integration test transaction"
		);
	}

	private void insertEntry(
			UUID transactionId,
			UUID accountId,
			String direction,
			long amount
	) {
		jdbcTemplate.update(
				"""
                INSERT INTO ledger_entries
                    (transaction_id, account_id, direction, amount_minor, currency)
                VALUES (?, ?, ?, ?, 'INR')
                """,
				transactionId,
				accountId,
				direction,
				amount
		);
	}

	@Test
	void shouldAcceptBalancedLedgerTransaction() {

		UUID transactionId = UUID.randomUUID();

		UUID debitAccount = getAccountId("PSP_CLEARING");
		UUID creditAccount = getAccountId("PLATFORM_FEES");

		TransactionTemplate transaction =
				new TransactionTemplate(transactionManager);

		assertDoesNotThrow(() ->
				transaction.execute(status -> {

					insertLedgerTransaction(transactionId);

					insertEntry(
							transactionId,
							debitAccount,
							"DEBIT",
							10000
					);

					insertEntry(
							transactionId,
							creditAccount,
							"CREDIT",
							10000
					);



					return null;
				})


		);

		jdbcTemplate.update(
				"UPDATE accounts SET balance_minor = balance_minor + 10000 WHERE id = ?",
				debitAccount
		);
		jdbcTemplate.update(
				"UPDATE accounts SET balance_minor = balance_minor + 10000 WHERE id = ?",
				creditAccount
		);


		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM ledger_entries WHERE transaction_id = ?",
				Integer.class,
				transactionId
		);

		assertEquals(2, count);
	}

	@Test
	void shouldRejectUnbalancedLedgerTransaction() {

		UUID transactionId = UUID.randomUUID();

		UUID debitAccount = getAccountId("PSP_CLEARING");
		UUID creditAccount = getAccountId("PLATFORM_FEES");

		TransactionTemplate transaction =
				new TransactionTemplate(transactionManager);

		RuntimeException exception = assertThrows(
				RuntimeException.class,
				() -> transaction.execute(status -> {

					insertLedgerTransaction(transactionId);

					insertEntry(
							transactionId,
							debitAccount,
							"DEBIT",
							10000
					);

					insertEntry(
							transactionId,
							creditAccount,
							"CREDIT",
							9000
					);

					return null;
				})
		);

		assertTrue(
				hasCauseMessage(exception, "is unbalanced by 1000 minor units"),
				"Expected PostgreSQL's ledger balance constraint to reject the transaction"
		);

		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM ledger_transactions WHERE id = ?",
				Integer.class,
				transactionId
		);

		assertEquals(0, count, "Failed transaction should be rolled back");
	}

	private boolean hasCauseMessage(Throwable throwable, String expected) {

		while (throwable != null) {

			if (throwable.getMessage() != null &&
					throwable.getMessage().contains(expected)) {
				return true;
			}

			throwable = throwable.getCause();
		}

		return false;
	}
}
