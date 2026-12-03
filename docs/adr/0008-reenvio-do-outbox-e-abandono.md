# 0008. Outbox sem reenvio no boot e com abandono pelas datas da publicação

- Status: Aceita
- Data: 2026-10-16

## Contexto

Reenviar todas as publicações pendentes no boot de cada processo duplica trabalho e pode reprocessar eventos velhos sem controle (H13 do roadmap do M2).

## Decisão

- `republish-outstanding-events-on-restart: false`; o job de reenvio considera parada a publicação sem conclusão depois de 10 min e a abandona 24 h depois da publicação, com backoff de 1 min a 1 h.
- Publicação abandonada só volta por reenvio manual.

## Consequências

- Alerta `ZenyOutboxAbandonedPublications` e métricas `zeny_outbox_publications*`.
- Procedimento de reenvio manual em `docs/platform/eventos-e-jobs.md`.
