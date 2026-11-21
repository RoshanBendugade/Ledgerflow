-- =====================================================================
-- LedgerFlow  |  V1__init.sql  |  PostgreSQL 15+  |  Flyway migration
-- Place at: services/api/src/main/resources/db/migration/V1__init.sql
--
-- Conventions
--   * Money is BIGINT in minor units (paise). Never float, never decimal in code.
--   * UUID primary keys for business objects; BIGINT identity for append-only logs
--     (identity gives a cheap, ordered cursor).
--   * timestamptz everywhere (stored in UTC).
--   * Enums are TEXT + CHECK (easy to change in a later migration, easy with JPA).
--   * updated_at is maintained by the application (e.g. Hibernate @UpdateTimestamp).
--   * Not in V1 (add in later migrations): settlements, payouts, reconciliation_*.
-- =====================================================================


-- ---------------------------------------------------------------------
-- 1. Identity and access
-- ---------------------------------------------------------------------

CREATE TABLE merchants (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name        TEXT        NOT NULL,
    email       TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_merchants_email ON merchants (lower(email));

-- Dashboard users. merchant_id is NULL only for platform ADMINs.
CREATE TABLE users (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id    UUID REFERENCES merchants (id),
    email          TEXT        NOT NULL,
    password_hash  TEXT        NOT NULL,
    role           TEXT        NOT NULL CHECK (role IN ('OWNER', 'DEVELOPER', 'FINANCE', 'ADMIN')),
    enabled        BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (role = 'ADMIN' OR merchant_id IS NOT NULL)
);
CREATE UNIQUE INDEX uq_users_email ON users (lower(email));
CREATE INDEX idx_users_merchant ON users (merchant_id);

-- Refresh-token rotation with reuse detection:
--   each login starts a family; every refresh marks the old token used_at and issues a new one
--   in the same family. Presenting a token that already has used_at set means theft ->
--   revoke the whole family.
CREATE TABLE refresh_tokens (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     UUID        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    family_id   UUID        NOT NULL,
    token_hash  TEXT        NOT NULL UNIQUE,      -- store only a hash, never the token
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family_id);
CREATE INDEX idx_refresh_tokens_user   ON refresh_tokens (user_id);

-- API key format: lf_<mode>_<prefix>_<secret>. Only the prefix (for lookup) and a SHA-256 hash
-- of the secret are stored. The secret is high-entropy, so a fast hash is fine here
-- (unlike user passwords, which need bcrypt/argon2).
CREATE TABLE api_keys (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id   UUID        NOT NULL REFERENCES merchants (id),
    name          TEXT        NOT NULL,
    mode          TEXT        NOT NULL CHECK (mode IN ('TEST', 'LIVE')),
    key_prefix    TEXT        NOT NULL UNIQUE,
    key_hash      TEXT        NOT NULL,
    last_used_at  TIMESTAMPTZ,
    revoked_at    TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_api_keys_merchant ON api_keys (merchant_id);


-- ---------------------------------------------------------------------
-- 2. Payments
-- ---------------------------------------------------------------------

-- Status flow (enforce in ONE Java class, not in controllers):
--   REQUIRES_CONFIRMATION -> PROCESSING -> SUCCEEDED
--                                       -> REQUIRES_CAPTURE -> SUCCEEDED
--                                       -> FAILED
--   REQUIRES_CONFIRMATION | REQUIRES_CAPTURE -> CANCELED
CREATE TABLE payment_intents (
    id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id            UUID        NOT NULL REFERENCES merchants (id),
    amount_minor           BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency               CHAR(3)     NOT NULL DEFAULT 'INR',
    status                 TEXT        NOT NULL DEFAULT 'REQUIRES_CONFIRMATION'
        CHECK (status IN ('REQUIRES_CONFIRMATION', 'PROCESSING', 'REQUIRES_CAPTURE',
                          'SUCCEEDED', 'FAILED', 'CANCELED')),
    capture_method         TEXT        NOT NULL DEFAULT 'AUTOMATIC'
        CHECK (capture_method IN ('AUTOMATIC', 'MANUAL')),
    payment_method_token   TEXT,                           -- simulated token, never a real card number
    description            TEXT,
    metadata               JSONB       NOT NULL DEFAULT '{}'::jsonb,
    psp_reference          TEXT,
    failure_code           TEXT,
    amount_captured_minor  BIGINT      NOT NULL DEFAULT 0,
    amount_refunded_minor  BIGINT      NOT NULL DEFAULT 0,
    version                BIGINT      NOT NULL DEFAULT 0, -- JPA @Version (optimistic locking)
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (amount_captured_minor BETWEEN 0 AND amount_minor),
    CHECK (amount_refunded_minor BETWEEN 0 AND amount_captured_minor)
);
-- Keyset pagination: WHERE merchant_id = ? AND (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC
CREATE INDEX idx_pi_merchant_created        ON payment_intents (merchant_id, created_at DESC, id DESC);
CREATE INDEX idx_pi_merchant_status_created ON payment_intents (merchant_id, status, created_at DESC, id DESC);
CREATE UNIQUE INDEX uq_pi_psp_reference     ON payment_intents (psp_reference) WHERE psp_reference IS NOT NULL;

-- Timeline shown on the dashboard payment page. Append-only.
CREATE TABLE payment_events (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_intent_id  UUID        NOT NULL REFERENCES payment_intents (id),
    type               TEXT        NOT NULL,   -- e.g. created, confirmed, psp_authorized, captured, failed
    from_status        TEXT,
    to_status          TEXT,
    data               JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_payment_events_pi ON payment_events (payment_intent_id, id);

CREATE TABLE refunds (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_intent_id  UUID        NOT NULL REFERENCES payment_intents (id),
    merchant_id        UUID        NOT NULL REFERENCES merchants (id),
    amount_minor       BIGINT      NOT NULL CHECK (amount_minor > 0),
    status             TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    reason             TEXT,
    psp_reference      TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_refunds_pi       ON refunds (payment_intent_id);
CREATE INDEX idx_refunds_merchant ON refunds (merchant_id, created_at DESC, id DESC);


-- ---------------------------------------------------------------------
-- 3. Double-entry ledger
-- ---------------------------------------------------------------------
-- Accounting convention used here:
--   PSP_CLEARING        asset      (money the PSP owes us)       normal side = DEBIT
--   MERCHANT_AVAILABLE  liability  (money we owe the merchant)   normal side = CREDIT
--   PLATFORM_FEES       revenue                                  normal side = CREDIT
-- balance_minor is a cached, signed balance in the account's normal direction. It is a derived value:
-- entries are the truth. A checker query at the bottom of this file detects drift.
-- MERCHANT_PENDING (settlement delay) is deliberately left for a later migration.

CREATE TABLE accounts (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id    UUID REFERENCES merchants (id),            -- NULL = platform-owned account
    type           TEXT        NOT NULL CHECK (type IN ('MERCHANT_AVAILABLE', 'PLATFORM_FEES', 'PSP_CLEARING')),
    currency       CHAR(3)     NOT NULL DEFAULT 'INR',
    normal_side    TEXT        NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    balance_minor  BIGINT      NOT NULL DEFAULT 0,
    version        BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((type = 'MERCHANT_AVAILABLE') = (merchant_id IS NOT NULL))
);
CREATE UNIQUE INDEX uq_accounts_merchant ON accounts (merchant_id, type, currency) WHERE merchant_id IS NOT NULL;
CREATE UNIQUE INDEX uq_accounts_platform ON accounts (type, currency)              WHERE merchant_id IS NULL;

INSERT INTO accounts (type, currency, normal_side) VALUES
    ('PSP_CLEARING',  'INR', 'DEBIT'),
    ('PLATFORM_FEES', 'INR', 'CREDIT');

-- One row per money movement. posting_key makes double-posting impossible:
--   'capture:<payment_intent_id>'   'refund:<refund_id>'
CREATE TABLE ledger_transactions (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    type               TEXT        NOT NULL CHECK (type IN ('PAYMENT_CAPTURE', 'REFUND', 'PAYOUT', 'ADJUSTMENT')),
    posting_key        TEXT        NOT NULL UNIQUE,
    payment_intent_id  UUID REFERENCES payment_intents (id),
    refund_id          UUID REFERENCES refunds (id),
    description        TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_ledger_tx_pi ON ledger_transactions (payment_intent_id);

CREATE TABLE ledger_entries (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id  UUID        NOT NULL REFERENCES ledger_transactions (id),
    account_id      UUID        NOT NULL REFERENCES accounts (id),
    direction       TEXT        NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_minor    BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency        CHAR(3)     NOT NULL DEFAULT 'INR',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_entries_account_id ON ledger_entries (account_id, id);
CREATE INDEX idx_entries_tx         ON ledger_entries (transaction_id);

-- Invariant enforced by the database itself: at COMMIT, debits = credits for every transaction.
CREATE FUNCTION check_ledger_transaction_balanced() RETURNS trigger AS $$
DECLARE
    diff BIGINT;
BEGIN
    SELECT COALESCE(SUM(CASE direction WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END), 0)
      INTO diff
      FROM ledger_entries
     WHERE transaction_id = NEW.transaction_id;
    IF diff <> 0 THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced by % minor units', NEW.transaction_id, diff;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_ledger_transaction_balanced();

-- Append-only: ledger history can never be edited or deleted, not even by a bug.
CREATE FUNCTION forbid_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_entries_append_only
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TRIGGER trg_ledger_transactions_append_only
    BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();


-- ---------------------------------------------------------------------
-- 4. Idempotency
-- ---------------------------------------------------------------------
-- Insert this row in the SAME transaction as the business change. A crash rolls both back, so a
-- retry simply starts over. Concurrent duplicates block on the primary key until the first
-- transaction commits, then replay its saved response (use READ COMMITTED for this path).
CREATE TABLE idempotency_keys (
    merchant_id      UUID        NOT NULL REFERENCES merchants (id),
    idem_key         TEXT        NOT NULL CHECK (length(idem_key) BETWEEN 1 AND 255),
    request_method   TEXT        NOT NULL,
    request_path     TEXT        NOT NULL,
    request_hash     TEXT        NOT NULL,       -- SHA-256 of the canonical request body
    status           TEXT        NOT NULL DEFAULT 'IN_PROGRESS' CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_status  INT,
    response_body    JSONB,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at       TIMESTAMPTZ NOT NULL DEFAULT now() + INTERVAL '24 hours',
    PRIMARY KEY (merchant_id, idem_key)
);
CREATE INDEX idx_idempotency_expires ON idempotency_keys (expires_at);   -- for the cleanup job


-- ---------------------------------------------------------------------
-- 5. Outbox, consumer de-duplication and webhooks
-- ---------------------------------------------------------------------

-- Written in the same transaction as the ledger posting; a relay publishes to Kafka afterwards.
CREATE TABLE outbox_events (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    merchant_id     UUID        NOT NULL REFERENCES merchants (id),
    aggregate_type  TEXT        NOT NULL,      -- payment_intent, refund
    aggregate_id    UUID        NOT NULL,
    event_type      TEXT        NOT NULL,      -- payment_intent.succeeded, refund.succeeded, ...
    payload         JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ
);
-- Relay query: SELECT ... WHERE published_at IS NULL ORDER BY id LIMIT n FOR UPDATE SKIP LOCKED
CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;

-- Idempotent consumers: insert (consumer, event_id) first; if it already exists, skip the event.
CREATE TABLE processed_events (
    consumer      TEXT        NOT NULL,
    event_id      BIGINT      NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

CREATE TABLE webhook_endpoints (
    id                        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id               UUID        NOT NULL REFERENCES merchants (id),
    url                       TEXT        NOT NULL,
    enabled_events            TEXT[]      NOT NULL DEFAULT '{}',
    signing_secret_encrypted  TEXT        NOT NULL,  -- must be recoverable to sign, so encrypt, don't hash
    status                    TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISABLED')),
    created_at                TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_webhook_endpoints_merchant ON webhook_endpoints (merchant_id);

CREATE TABLE webhook_deliveries (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    endpoint_id        UUID        NOT NULL REFERENCES webhook_endpoints (id),
    event_id           BIGINT      NOT NULL REFERENCES outbox_events (id),
    status             TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'DEAD')),
    attempt_count      INT         NOT NULL DEFAULT 0,
    next_attempt_at    TIMESTAMPTZ,
    last_response_code INT,
    last_error         TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (endpoint_id, event_id)
);
CREATE INDEX idx_webhook_deliveries_due ON webhook_deliveries (next_attempt_at)
    WHERE status IN ('PENDING', 'FAILED');


-- ---------------------------------------------------------------------
-- 6. Audit log (append-only)
-- ---------------------------------------------------------------------
CREATE TABLE audit_log (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    merchant_id  UUID REFERENCES merchants (id),
    actor_type   TEXT        NOT NULL CHECK (actor_type IN ('USER', 'API_KEY', 'SYSTEM')),
    actor_id     TEXT,
    action       TEXT        NOT NULL,      -- api_key.created, refund.created, login.failed ...
    target_type  TEXT,
    target_id    TEXT,
    ip           INET,
    metadata     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_merchant_created ON audit_log (merchant_id, created_at DESC);

CREATE TRIGGER trg_audit_log_append_only
    BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();


-- =====================================================================
-- Integrity checks (NOT part of the migration; run as tests or in a scheduled job)
-- =====================================================================
-- 1) Every ledger transaction balances (must return zero rows):
--    SELECT transaction_id
--      FROM ledger_entries
--     GROUP BY transaction_id
--    HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0;
--
-- 2) Cached balances match the entries (must return zero rows):
--    SELECT a.id, a.balance_minor,
--           COALESCE(SUM(CASE WHEN e.direction = a.normal_side THEN e.amount_minor ELSE -e.amount_minor END), 0) AS derived
--      FROM accounts a
--      LEFT JOIN ledger_entries e ON e.account_id = a.id
--     GROUP BY a.id, a.balance_minor
--    HAVING a.balance_minor <> COALESCE(SUM(CASE WHEN e.direction = a.normal_side THEN e.amount_minor ELSE -e.amount_minor END), 0);
