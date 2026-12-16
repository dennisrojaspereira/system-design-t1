-- fake-psp: armazenamento PRÓPRIO, separado do TechShop. É a fronteira transacional externa.
CREATE TABLE psp_settings (
    setting_key   text PRIMARY KEY,
    setting_value text NOT NULL
);

CREATE TABLE charges (
    id              text PRIMARY KEY,
    idempotency_key text UNIQUE,
    fingerprint     text   NOT NULL,
    reference       text   NOT NULL,
    customer        text,
    amount_cents    bigint NOT NULL,
    currency        char(3) NOT NULL,
    status          text   NOT NULL,     -- APPROVED | DECLINED
    refunded_cents  bigint NOT NULL DEFAULT 0,
    description     text,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX charges_reference_idx ON charges (reference);

CREATE TABLE refunds (
    id              text PRIMARY KEY,
    idempotency_key text UNIQUE,
    charge_id       text   NOT NULL REFERENCES charges (id),
    amount_cents    bigint NOT NULL,
    status          text   NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE webhook_events (
    id           text PRIMARY KEY,
    type         text NOT NULL,
    reference    text,
    charge_id    text,
    payload      text NOT NULL,
    status       text NOT NULL,      -- SCHEDULED | DELIVERED | FAILED | DROPPED
    deliveries   int  NOT NULL DEFAULT 0,
    last_http    int,
    last_error   text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    delivered_at timestamptz
);
