---
paths:
  - "src/main/kotlin/com/zeny/hotel/fnrh/**"
  - "src/test/kotlin/com/zeny/hotel/fnrh/**"
---
- Nenhuma chamada ao Serpro dentro de transação.
- `in_flight` só muda por `markInFlight` ou `FnrhRemoteIds.save*`, ambos em `REQUIRES_NEW`.
- Nunca interpole `Cpf` em texto (o `toString` devolve os dígitos).
- Nenhum texto do Serpro em tabela; a mensagem saneada vai só ao log e à exceção, sem causa encadeada.
- Campo sensível novo no validador entra em `SENSITIVE_FIELDS`; o recorder só aplica resultado a `PENDING`.

Detalhes: docs/modules/fnrh.md.
