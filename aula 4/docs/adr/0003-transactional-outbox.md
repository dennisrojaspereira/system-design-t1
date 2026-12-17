# ADR 0003 · Transactional Outbox em vez de dual write

**Status:** aceita

## Decisão
Eventos são gravados em `outbox_events` na mesma transação do estado. Um worker publica com
`FOR UPDATE SKIP LOCKED`, backoff exponencial (até 30 s) e ordem por chave. Consumidores deduplicam por `eventId`.

## Alternativas
Dual write (perde eventos, demonstrado no LAB 06); CDC com Debezium (melhor em produção, pesado para o laboratório).

## Consequências
Nenhum evento perdido; entrega at-least-once com latência de até ~500 ms.
