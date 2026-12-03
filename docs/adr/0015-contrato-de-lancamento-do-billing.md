# 0015. Lançamentos idempotentes por `sourceReference` e códigos por chave estável

- Status: Aceita
- Data: 2026-10-23

## Contexto

Outros módulos (check-out, fechamento, PDV) lançam na conta pela `BillingApi`, às vezes repetindo a mesma operação. O código curto do lançamento é editável pelo usuário.

## Decisão

- Uma `sourceReference` já lançada devolve o lançamento existente em silêncio, mesmo com outro valor e com a conta encerrada (H14 do M5); check-out e fechamento usam a mesma chave.
- Outros módulos acham o código de lançamento pela `TransactionCodeKey`, nunca pelo código curto (H5, 2026-10-17).

## Consequências

- Quem chama confere o valor devolvido. Há proposta aberta de sinalizar "criado ou existente".
- Detalhes em `docs/modules/billing.md`.
