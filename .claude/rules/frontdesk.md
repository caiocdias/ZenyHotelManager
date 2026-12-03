---
paths:
  - "src/main/kotlin/com/zeny/hotel/frontdesk/**"
---
- Nunca importe `fnrh` nem `iam`; nunca use `GuestsApi.fnrhData`.
- Ordem das travas: reserva → turno → conta → UH.
- `checkOut` e `moveRoom` sempre com `expectedVersion`; ocupe a UH só por `markOccupiedIfReady`.
- O texto do recado nunca vai à trilha nem ao log.

Detalhes: docs/modules/frontdesk.md.
