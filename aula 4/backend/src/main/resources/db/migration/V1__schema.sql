-- TechShop — Aula 04: Checkout, Pagamentos e Carteira Digital
-- Um banco, um esquema por domínio seria o próximo passo; aqui as tabelas são agrupadas por módulo.

-- ============ Catálogo e clientes ============
CREATE TABLE customers (
    id   text PRIMARY KEY,
    name text NOT NULL
);

CREATE TABLE products (
    sku         text PRIMARY KEY,
    name        text   NOT NULL,
    price_cents bigint NOT NULL CHECK (price_cents > 0),
    currency    char(3) NOT NULL DEFAULT 'BRL'
);

-- ============ Inventory ============
CREATE TABLE inventory (
    sku        text PRIMARY KEY REFERENCES products (sku),
    available  int    NOT NULL CHECK (available >= 0),
    version    bigint NOT NULL DEFAULT 0,          -- lock otimista (@Version)
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- ============ Orders ============
CREATE TABLE orders (
    id               uuid PRIMARY KEY,
    customer_id      text   NOT NULL REFERENCES customers (id),
    sku              text   NOT NULL REFERENCES products (sku),
    quantity         int    NOT NULL CHECK (quantity > 0),
    amount_cents     bigint NOT NULL CHECK (amount_cents > 0),
    currency         char(3) NOT NULL,
    status           text   NOT NULL,
    cancel_reason    text,
    saga_mode        text   NOT NULL,
    checkout_version text   NOT NULL,
    correlation_id   text,
    app_version      text,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX orders_customer_idx ON orders (customer_id, created_at DESC);

CREATE TABLE inventory_reservations (
    id            uuid PRIMARY KEY,
    order_id      uuid NOT NULL REFERENCES orders (id),
    sku           text NOT NULL REFERENCES products (sku),
    quantity      int  NOT NULL,
    status        text NOT NULL,              -- RESERVED | CONFIRMED | RELEASED | EXPIRED
    strategy      text NOT NULL,              -- NAIVE | ATOMIC | OPTIMISTIC | PESSIMISTIC
    stock_read    int,
    rows_affected int,
    expires_at    timestamptz NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);
-- Uma reserva ativa por pedido: protege contra reentregas do evento OrderCreated na saga coreografada
CREATE UNIQUE INDEX reservations_one_active_per_order
    ON inventory_reservations (order_id) WHERE status IN ('RESERVED', 'CONFIRMED');
CREATE INDEX reservations_expiry_idx ON inventory_reservations (status, expires_at);

-- ============ Payments ============
CREATE TABLE payment_intents (
    id                  uuid PRIMARY KEY,
    order_id            uuid   NOT NULL UNIQUE REFERENCES orders (id),  -- uma intenção por pedido
    customer_id         text   NOT NULL,
    amount_cents        bigint NOT NULL CHECK (amount_cents > 0),
    currency            char(3) NOT NULL,
    status              text   NOT NULL,
    psp_idempotency_key text,
    psp_charge_id       text,
    last_error          text,
    checkout_version    text   NOT NULL DEFAULT 'v1',
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX payment_intents_status_idx ON payment_intents (status, updated_at);

CREATE TABLE payment_attempts (
    id                  uuid PRIMARY KEY,
    intent_id           uuid NOT NULL REFERENCES payment_intents (id),
    attempt_no          int  NOT NULL,
    psp_idempotency_key text NOT NULL,
    status              text NOT NULL,        -- SENT | SUCCEEDED | DECLINED | TIMEOUT | UNAVAILABLE
    source              text,
    psp_charge_id       text,
    http_status         int,
    error               text,
    duration_ms         bigint,
    created_at          timestamptz NOT NULL DEFAULT now(),
    finished_at         timestamptz,
    UNIQUE (intent_id, attempt_no)
);

CREATE TABLE refunds (
    id                  uuid PRIMARY KEY,
    intent_id           uuid   NOT NULL REFERENCES payment_intents (id),
    order_id            uuid   NOT NULL,
    charge_id           text   NOT NULL UNIQUE,          -- no máximo um estorno por cobrança
    amount_cents        bigint NOT NULL CHECK (amount_cents > 0),
    currency            char(3) NOT NULL,
    status              text   NOT NULL,                 -- PENDING | SUCCEEDED
    reason              text,
    psp_idempotency_key text   NOT NULL UNIQUE,
    psp_refund_id       text,
    attempts            int    NOT NULL DEFAULT 0,
    last_error          text,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE idempotency_keys (
    scope               text NOT NULL,
    idempotency_key     text NOT NULL,
    request_fingerprint text NOT NULL,
    status              text NOT NULL,        -- IN_PROGRESS | COMPLETED | RETRYABLE
    resource_id         text,
    response_status     int,
    response_body       jsonb,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (scope, idempotency_key)
);

-- Deduplicação persistente dos webhooks (modo corrigido)
CREATE TABLE webhook_events (
    event_id    text PRIMARY KEY,
    type        text NOT NULL,
    reference   text,
    payload     jsonb NOT NULL,
    result      text NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now()
);
-- Toda entrega recebida, inclusive duplicadas e rejeitadas (visibilidade)
CREATE TABLE webhook_receipts (
    id          bigserial PRIMARY KEY,
    event_id    text,
    type        text,
    reference   text,
    result      text NOT NULL,
    detail      text,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- ============ Wallet e Ledger ============
CREATE TABLE accounts (
    id            uuid PRIMARY KEY,
    code          text   NOT NULL UNIQUE,
    name          text   NOT NULL,
    type          text   NOT NULL CHECK (type IN ('ASSET', 'LIABILITY')),
    currency      char(3) NOT NULL,
    balance_cents bigint NOT NULL DEFAULT 0,   -- projeção; a verdade são os lançamentos
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE wallets (
    customer_id   text PRIMARY KEY REFERENCES customers (id),
    account_id    uuid   NOT NULL REFERENCES accounts (id),
    balance_cents bigint NOT NULL DEFAULT 0,
    held_cents    bigint NOT NULL DEFAULT 0 CHECK (held_cents >= 0),
    updated_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE wallet_holds (
    intent_id    uuid PRIMARY KEY,
    customer_id  text   NOT NULL,
    amount_cents bigint NOT NULL,
    status       text   NOT NULL,     -- ACTIVE | CAPTURED | RELEASED
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ledger_transactions (
    id              uuid PRIMARY KEY,
    idempotency_key text NOT NULL UNIQUE,   -- idempotência financeira
    type            text NOT NULL,          -- FUNDING | PAYMENT | REFUND
    reference       text,                   -- payment intent
    external_id     text,                   -- cobrança ou estorno no PSP
    description     text NOT NULL,
    correlation_id  text,
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ledger_entries (
    id             bigserial PRIMARY KEY,
    transaction_id uuid   NOT NULL REFERENCES ledger_transactions (id),
    account_id     uuid   NOT NULL REFERENCES accounts (id),
    direction      text   NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_cents   bigint NOT NULL CHECK (amount_cents > 0),
    currency       char(3) NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ledger_entries_tx_idx ON ledger_entries (transaction_id);
CREATE INDEX ledger_entries_account_idx ON ledger_entries (account_id);

-- Histórico imutável: UPDATE e DELETE são proibidos. Correção = lançamento compensatório.
CREATE FUNCTION ledger_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'Ledger imutável: % em % não é permitido. Use um lançamento compensatório.', TG_OP, TG_TABLE_NAME;
END
$$ LANGUAGE plpgsql;

CREATE TRIGGER ledger_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER ledger_transactions_immutable BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_immutable();

-- Partidas dobradas garantidas pelo banco: no COMMIT, cada transação precisa ter débitos = créditos por moeda.
CREATE FUNCTION ledger_check_balanced() RETURNS trigger AS $$
DECLARE
    d bigint;
    c bigint;
BEGIN
    SELECT coalesce(sum(amount_cents) FILTER (WHERE direction = 'DEBIT'), 0),
           coalesce(sum(amount_cents) FILTER (WHERE direction = 'CREDIT'), 0)
      INTO d, c
      FROM ledger_entries
     WHERE transaction_id = NEW.transaction_id AND currency = NEW.currency;
    IF d <> c THEN
        RAISE EXCEPTION 'Transação % desbalanceada em %: débitos=% créditos=%', NEW.transaction_id, NEW.currency, d, c;
    END IF;
    RETURN NULL;
END
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER ledger_entries_balanced AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- ============ Outbox e Kafka ============
CREATE TABLE outbox_events (
    id              uuid PRIMARY KEY,
    aggregate_type  text  NOT NULL,
    aggregate_id    text  NOT NULL,
    event_type      text  NOT NULL,
    topic           text  NOT NULL,
    message_key     text  NOT NULL,
    payload         jsonb NOT NULL,
    status          text  NOT NULL DEFAULT 'PENDING',   -- PENDING | PUBLISHED
    attempts        int   NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    correlation_id  text,
    kafka_partition int,
    kafka_offset    bigint,
    created_at      timestamptz NOT NULL DEFAULT now(),
    published_at    timestamptz
);
CREATE INDEX outbox_pending_idx ON outbox_events (status, next_attempt_at, created_at);

CREATE TABLE processed_events (
    consumer_group text NOT NULL,
    event_id       uuid NOT NULL,
    event_type     text NOT NULL,
    processed_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_group, event_id)
);

CREATE TABLE consumed_log (
    id             bigserial PRIMARY KEY,
    consumer_group text NOT NULL,
    event_id       text,
    event_type     text,
    topic          text,
    kafka_partition int,
    kafka_offset   bigint,
    result         text NOT NULL,     -- APPLIED | DUPLICATE | SKIPPED
    detail         text,
    consumed_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE analytics_counters (
    event_type text PRIMARY KEY,
    total      bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE dlt_reprocessed (
    topic           text   NOT NULL,
    kafka_partition int    NOT NULL,
    kafka_offset    bigint NOT NULL,
    reprocessed_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (topic, kafka_partition, kafka_offset)
);

-- ============ Saga ============
CREATE TABLE saga_instances (
    id           uuid PRIMARY KEY,
    order_id     uuid NOT NULL UNIQUE REFERENCES orders (id),
    mode         text NOT NULL,      -- ORCHESTRATED | CHOREOGRAPHED
    status       text NOT NULL,      -- RUNNING | WAITING_PAYMENT | COMPLETED | COMPENSATING | COMPENSATED | REFUNDING
    current_step text,
    last_error   text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE saga_steps (
    id         bigserial PRIMARY KEY,
    saga_id    uuid NOT NULL REFERENCES saga_instances (id),
    step       text NOT NULL,
    status     text NOT NULL,       -- STARTED | DONE | FAILED | COMPENSATED | SKIPPED
    actor      text NOT NULL,
    detail     text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- ============ Notifications ============
CREATE TABLE notifications (
    id          uuid PRIMARY KEY,
    event_id    uuid NOT NULL UNIQUE,
    customer_id text NOT NULL,
    channel     text NOT NULL,
    message     text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- ============ Reconciliation ============
CREATE TABLE reconciliation_runs (
    id          uuid PRIMARY KEY,
    trigger     text NOT NULL,
    status      text NOT NULL,      -- RUNNING | OK | FAILED
    checked     int  NOT NULL DEFAULT 0,
    findings    int  NOT NULL DEFAULT 0,
    error       text,
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);

CREATE TABLE reconciliation_findings (
    id           bigserial PRIMARY KEY,
    run_id       uuid NOT NULL REFERENCES reconciliation_runs (id),
    type         text NOT NULL,
    reference    text,
    charge_id    text,
    amount_cents bigint,
    action       text NOT NULL,
    detail       text,
    created_at   timestamptz NOT NULL DEFAULT now()
);

-- ============ Feature flags ============
CREATE TABLE feature_flags (
    flag_key        text PRIMARY KEY,
    description     text    NOT NULL,
    enabled         boolean NOT NULL,
    rollout_percent int     NOT NULL CHECK (rollout_percent BETWEEN 0 AND 100),
    kill_switch     boolean NOT NULL DEFAULT false,
    allowlist       text    NOT NULL DEFAULT '',
    version         bigint  NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL DEFAULT now()
);

-- ============ Laboratório ============
CREATE TABLE lab_settings (
    setting_key   text PRIMARY KEY,
    setting_value text NOT NULL,
    updated_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE timeline_events (
    id                 bigserial PRIMARY KEY,
    at                 timestamptz NOT NULL DEFAULT clock_timestamp(),
    type               text NOT NULL,
    component          text NOT NULL,
    flow               text,
    title              text NOT NULL,
    detail             text,
    level              text NOT NULL DEFAULT 'info',
    correlation_id     text,
    order_id           text,
    payment_attempt_id text,
    event_id           text,
    customer_id        text
);
