---
paths:
  - "src/main/kotlin/com/zeny/hotel/payments/**"
  - "src/main/resources/db/migration/payments/**"
  - "src/test/kotlin/com/zeny/hotel/payments/**"
---
- Nunca chame o provedor dentro de transação nem em `afterCommit`: `start*`/`request*`/`enqueue*` na transação de quem chama, `send*`/`check*` depois.
- Operação sobre algo existente vai pelo provedor gravado, nunca por `PaymentProviders.pix()`/`card()`.
- Nenhum texto do provedor em log, exceção, trilha ou tabela: só `ProviderFailure`, status HTTP e operação.
- Só a consulta confirma; o webhook é gatilho. Estado final é imutável; observação contrária vira divergência gravada.
- Tabela append-only nova entra em `PaymentsAppendOnlyTablesConfiguration`; linha de fluxo ganha o gatilho `refuse_delete`.
- Mudou `HOLDING_PENDING`? Atualize as duas listas SQL de `PixChargePersistence`.
- Testes herdam `FakePspIntegrationTest` e chamam os jobs direto.

Detalhes: docs/modules/payments.md.
