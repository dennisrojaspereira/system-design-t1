# ADR 0006 · Reconciliação periódica com o PSP

**Status:** aceita

## Decisão
O PSP é a fonte de verdade sobre cobranças. A reconciliação consulta por referência (intent) e corrige: confirma
pagamentos desconhecidos, estorna cobranças de pedidos cancelados/expirados e duplicadas, reenvia estornos pendentes com
a mesma chave. Roda a cada 5 s no laboratório (em produção: minutos/horas e arquivos de liquidação).

## Consequências
Timeouts e webhooks perdidos deixam de ser incidentes: viram atraso. Divergências ficam visíveis em métricas.
