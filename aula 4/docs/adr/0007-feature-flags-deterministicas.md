# ADR 0007 · Feature flags com bucket determinístico e versão gravada no pedido

**Status:** aceita

## Decisão
`bucket = crc32(flag + ":" + cliente) % 100`; ligado se `bucket < rollout`. Kill switch vence tudo. O pedido grava
`checkout_version`, e transações em andamento terminam na versão em que começaram. Contratos mobile evoluem só por adição.

## Consequências
Rollout reprodutível e reversível sem deploy; apps antigos continuam funcionando.
