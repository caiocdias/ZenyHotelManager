# 0022. Offline: texto do modelo de checklist nas fontes e retenção do `commandId`

- Status: Aceita
- Data: 2026-10-16

## Contexto

As fontes de download offline não levam texto livre; os comandos offline são idempotentes por `commandId` (D11).

## Decisão

- Exceção: a fonte offline dos modelos de checklist leva o texto do modelo, que é configuração do gestor (2026-10-16).
- O resultado do comando é esvaziado em 30 dias e o `commandId` apagado em 365; a expiração usa o instante corrigido, e um id "do futuro" é aceito (2026-10-15).

## Consequências

- Assimetria e risco residual descritos em `docs/platform/offline.md`.
