---
paths:
  - "src/main/kotlin/com/zeny/hotel/**/*Listener*.kt"
  - "src/main/kotlin/com/zeny/hotel/**/infrastructure/*Job*.kt"
  - "src/main/kotlin/com/zeny/hotel/*/*Events.kt"
---
- Listener idempotente, decidindo pelo estado atual relido.
- Evento sem ouvinte não vai ao outbox; a forma de um evento com ouvinte não muda de modo incompatível.
- `@Scheduled` com `fixedDelay` e `@SchedulerLock` de nome único, devolvendo `Unit`; uma transação curta por item.
- Log de falha só com `ExceptionClasses.chain`, nunca a mensagem.
- Job novo é adiado nos testes (`src/test/resources/config/application.yaml`).
- Escrita num `afterCommit` usa `REQUIRES_NEW`; chamada a provedor externo nunca dentro de transação nem em `afterCommit`.

Detalhes: docs/platform/eventos-e-jobs.md e ADR 0007.
