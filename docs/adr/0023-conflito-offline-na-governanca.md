# 0023. Conflito de posse offline na governança (RN-22)

- Status: Aceita
- Data: 2026-11-18

## Contexto

Uma camareira offline pode enviar comandos de uma tarefa que foi redistribuída enquanto estava sem conexão.

## Decisão

- Há histórico de posse (`task_assignment`, só as atribuições).
- O comando de uma ex-dona é registrado em `task_conflict`, com resumo sem texto livre e sem vincular as fotos, e não muda tarefa nem UH; quem nunca foi dona recebe `REJECTED` (H18 b, confirmada pela H22 c e d).

## Consequências

- Ainda não há leitura nem resolução dos conflitos registrados. Detalhes em `docs/modules/housekeeping.md`.
