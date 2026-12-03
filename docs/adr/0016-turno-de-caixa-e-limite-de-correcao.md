# 0016. Turno de caixa por usuário e limite cumulativo de correção

- Status: Aceita
- Data: 2026-10-19

## Contexto

Recebimentos precisam cair num turno de caixa conferível; correções fracionadas (dividir, transferir, estornar em partes) escapavam do teto `maxAmount` do operador.

## Decisão

- Todo recebimento ou captura exige o turno aberto do próprio usuário, travado antes da conta (`requireOpenShift`; H13 do M3).
- O limite de correção soma as correções de toda a linhagem do lançamento, de qualquer usuário, mais as taxas vinculadas, sob `lockLineage`.

## Consequências

- O fechamento do turno espera o recebimento em curso.
- Um operador com teto pode precisar de aprovação para estornar o resto de um lançamento que o Gerente já ajustou.
- Ordem das travas em `docs/modules/billing.md`.
