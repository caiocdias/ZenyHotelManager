# 0021. Notificações sem dado de hóspede e FCM por cliente próprio

- Status: Aceita
- Data: 2026-10-16

## Contexto

O push passa pelo Google e aparece na tela de bloqueio do aparelho.

## Decisão

- Título e texto de notificação só com UH, código, tarefa ou OS; nunca dado de hóspede.
- O envio ao FCM usa `RestClient` + Nimbus, sem o SDK do Firebase (H7).

## Consequências

- Nenhuma dependência nova; a classificação de erros do FCM é própria.
- Detalhes em `docs/modules/notifications.md`.
