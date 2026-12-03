---
paths:
  - "src/main/kotlin/com/zeny/hotel/*/web/**"
---
- Controller com `@ApiV1Controller`, `@Tag` e `operationId` único.
- Lista no corpo como `List<@Valid T>`, nunca `@field:Valid` na `List`.
- Enum de resposta que pode crescer leva `@field:ExtensibleEnum`.
- DTO de request de `billing.web`, `payments.web` e da caução do `frontdesk` leva `@NoCardNumber` com `@Valid` em cascata.
- Alteração lê `If-Match` com `required = false` e chama `ETags.expectedVersion`.
- Efeito financeiro ou externo leva `@Idempotent`, com handler síncrono e corpo JSON; resposta com dado pessoal nunca é `@Idempotent`.
- Referência inexistente no corpo é `400 …_UNKNOWN_…`; regra de negócio violada é `422`.
- Nenhum endpoint `DELETE`. Mudou a API: `./gradlew updateOpenApi` e versione `api/openapi.yaml`.

Detalhes: docs/platform/api.md.
