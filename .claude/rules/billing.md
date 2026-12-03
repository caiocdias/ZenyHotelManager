---
paths:
  - "src/main/kotlin/com/zeny/hotel/billing/**"
---
- Data do lançamento só por `BillingOperations.stamp()`.
- Nunca `UPDATE`/`DELETE` em posting ou payment: corrija por estorno ou ajuste.
- Ordem das travas: pedido → turno → contas (por texto do UUID) → linhagem → data operacional; trave a conta por `folioForUpdate`/`foliosForUpdate`.
- `billing.payment` só recebe linha confirmada.
- Outros módulos acham código de lançamento por `TransactionCodeKey`.
- Motivo e descrição nunca vão à trilha, às views nem ao log.

Detalhes: docs/modules/billing.md.
