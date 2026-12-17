-- Camada anticorrupção com dois PSPs (PayFlow e NovaPay).
-- O provedor é decidido pelo Flagsmith no PRIMEIRO pagamento e gravado no intent: retries, consultas e estornos
-- usam o mesmo provedor, porque a Idempotency-Key só vale dentro de um PSP.
ALTER TABLE payment_intents  ADD COLUMN psp_provider text;
ALTER TABLE payment_attempts ADD COLUMN psp_provider text;
ALTER TABLE payment_attempts ADD COLUMN routing_source text;   -- flagsmith | sticky | flag-off | fallback | default
ALTER TABLE refunds          ADD COLUMN psp_provider text;
COMMENT ON COLUMN payment_intents.psp_provider IS 'payflow | novapay: fixado na primeira tentativa (modo corrigido)';
