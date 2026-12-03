---
paths:
  - "src/main/kotlin/com/zeny/hotel/**/*Offline*.kt"
  - "src/main/resources/db/migration/**/*offline*.sql"
---
- O trigger de mudanças vai na migração do próprio módulo; a entidade nunca mapeia `change_seq` nem `change_xid`.
- O `data` da fonte não leva dado de hóspede nem texto livre (exceção: texto do modelo de checklist, ADR 0022).
- O tipo do comando nunca muda; o handler é `@Audited` e `@Transactional`; registro criado offline usa o `commandId` como id.
- Decimal trafega como texto; recusa é `DomainException`; o caso RN-22 aplica com alerta.

Detalhes: docs/platform/offline.md.
