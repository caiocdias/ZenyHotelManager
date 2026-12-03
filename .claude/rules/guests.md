---
paths:
  - "src/main/kotlin/com/zeny/hotel/guests/**"
---
- Nenhuma listagem ou busca decifra; só revelar, `fnrhData` e exportação.
- Trilha, `toString` e log sem dado pessoal (só `changedFields`); documento nunca na URL.
- Mover linha entre perfis por `JdbcClient` depois do `flush` (o `orphanRemoval` apagaria).
- Nunca chame a `GuestsApi` numa transação que alterou o perfil.
- Módulo novo que grava `guest_id` escuta `GuestsMerged` e publica um `GuestPersonalDataContributor` (ADR 0003).

Detalhes: docs/modules/guests.md.
