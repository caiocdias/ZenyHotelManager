# 0020. `RoomStatusSource` congelado e liberação do OOO pela OS

- Status: Aceita
- Data: 2026-11-19

## Contexto

Cada módulo que muda o status da UH queria registrar a própria origem no enum publicado e no CHECK do banco.

## Decisão

- O enum `RoomStatusSource` e o CHECK não ganham valores por módulo; a proveniência fica na trilha do módulo chamador (U1).
- A OS de manutenção libera o OOO com origem `MANUAL`, e concluir a OS não pede aprovação de superior (U3; decisão do orquestrador, pendente de confirmação do usuário).

## Consequências

- Concluir uma OS libera o OOO sem aprovação, enquanto cancelar pede: ressalva aberta ao usuário.
- Detalhes em `docs/modules/rooms.md` e `docs/modules/maintenance.md`.
