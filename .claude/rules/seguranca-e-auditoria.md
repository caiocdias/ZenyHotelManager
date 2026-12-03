---
paths:
  - "src/main/kotlin/com/zeny/hotel/*/application/**"
  - "src/main/kotlin/com/zeny/hotel/*/*Permissions.kt"
---
- Toda escrita `@Transactional` leva `@Audited("<módulo>.<entidade>.<verbo>")`; autoinvocação (`this.`) pula o proxy.
- Autorize pela porta `Authorization` do `shared`, nunca importando `iam`, antes de qualquer checagem que revele estado.
- Filtro `OWN` na SQL antes de paginar; sem a permissão, `403`, nunca lista vazia.
- Código de permissão publicado não muda; permissão nova atualiza a lista exata do `AuthorizationTest`.
- Ação sensível chama `requireOrApproval` com `action` igual ao código do `@Audited`.
- Retrato de auditoria, log, evento e notificação sem segredo, texto livre nem dado de hóspede.
- Listener, job e realm não chamam `Authorization`.

Detalhes: docs/modules/iam.md e docs/modules/audit.md.
