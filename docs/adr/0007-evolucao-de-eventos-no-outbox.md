# 0007. Evolução de eventos com publicações guardadas no outbox

- Status: Aceita
- Data: 2026-11-26

## Contexto

O Spring Modulith só grava a publicação de um evento que tem ouvinte, e o reenvio desserializa o payload guardado. Mudar a forma de um evento com publicações pendentes ou falhas quebra o reenvio.

## Decisão

- Campo novo de evento entra antes de existir o ouvinte que o usa (o `refundedAt` e o `failedAt` entraram assim no M7).
- A forma de um evento que já tem ouvinte não muda de modo incompatível; mudança incompatível é um evento novo.
- Valor monetário trafega como texto, não como número.

## Consequências

- Detalhes em `docs/platform/eventos-e-jobs.md`.
