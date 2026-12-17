-- O mesmo processo simula DOIS provedores com contratos diferentes:
--   payflow  → API /v1 (o PSP original da aula)
--   novapay  → API /novapay/v2 (outro formato de dinheiro, estados, erros e webhooks)
ALTER TABLE charges        ADD COLUMN provider text NOT NULL DEFAULT 'payflow';
ALTER TABLE refunds        ADD COLUMN provider text NOT NULL DEFAULT 'payflow';
ALTER TABLE webhook_events ADD COLUMN provider text NOT NULL DEFAULT 'payflow';
CREATE INDEX charges_provider_idx ON charges (provider, reference);

-- Cada provedor tem o seu próprio espaço de Idempotency-Key: a mesma chave em PSPs diferentes são DUAS cobranças.
ALTER TABLE charges DROP CONSTRAINT charges_idempotency_key_key;
ALTER TABLE charges ADD CONSTRAINT charges_provider_idempotency_key_key UNIQUE (provider, idempotency_key);
ALTER TABLE refunds DROP CONSTRAINT refunds_idempotency_key_key;
ALTER TABLE refunds ADD CONSTRAINT refunds_provider_idempotency_key_key UNIQUE (provider, idempotency_key);
