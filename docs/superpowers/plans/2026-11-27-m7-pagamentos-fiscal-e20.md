# E20 do M7 — Token de cartão para garantia: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** guardar o token que o componente do provedor gerou para a garantia de uma reserva (RF-PAG-04), sem PAN nem CVV, com o token e o titular cifrados em campo, associado à reserva pelo `reservations` (H16), legível sem o token do provedor, removível e expurgado depois da validade do cartão (LGPD).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E20", **H16** (decisão do usuário: aresta `reservations → payments`, endpoint no `reservations.web`, dono `RESERVATION` + id), H14 d, "Restrições e invariantes" e os handoffs da E21 (guarda de PAN) e da E03. SPEC §5.11 (RF-PAG-04), §8.2.8 (`CardToken`), RNF-10, RF-RES-08. ARCHITECTURE §3.1 (tabela de dependências e regra por camadas), §7, §8.3 (cifragem de campo, rotação e a pendência da M8 E15, PCI, LGPD), §12.2, §13. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (parte `payments`), `ZenyHotelManager - Tipos do kernel` (cifragem de campo), `ZenyHotelManager - Módulo reservations (inventário, disponibilidade e reserva…)`, `ZenyHotelManager - Arquitetura e estrutura de módulos` e as capturas pendentes do M7 (E21, E03, E18). Código-modelo: `shared/FieldEncryption.kt` (`FieldCipher`), `payments/domain/PaymentProviderSettings.kt` e `infrastructure/PaymentProviderSettingsPersistence.kt` (credencial cifrada em campo), `payments/application/CardPayments.kt` (`CardReport` e a defesa de PAN no domínio), `payments/infrastructure/TefExpiryJob.kt` (job com ShedLock), `reservations/web/ReservationConfirmationController.kt` (subrecurso de reserva), `reservations/ReservationsModule.kt`, `ModularityTest`, `architecture/CardNumberGuardArchitectureTest.kt`.

**Architecture:** o token vive no `payments` (tabela própria, cifrada em campo, sem chamada ao provedor) atrás da `PaymentsApi`, com dono opaco `RESERVATION` + id; o `reservations` expõe o subrecurso `/reservations/{id}/card-tokens`, confere a reserva e a permissão, e chama a `PaymentsApi` pela aresta nova `reservations → payments` (camada inferior, acíclica, H16). A ligação com a garantia (`GuaranteeMethod`) e a cobrança sobre o token ficam para depois (E04 ou M8).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** o token do provedor e o nome do titular, cifrados em campo e nunca na resposta, no log nem na trilha (o titular só na leitura); um PAN mandado no lugar do token (Tasks 1 e 2).
- **autenticação ou autorização:** quem associa, lista e remove (`reservations.reservations.manage` e `.read`) e a reserva de outro dono (Task 2).
- **parsing de entrada externa não confiável:** o corpo do token (formato do token, bandeira, 4 últimos, titular, validade) com entrada estrita (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.card_token`; o expurgo que apaga o token e o titular (Task 1).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só o token do provedor, a bandeira, os 4 últimos, o titular e a validade. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração. Todo texto do corpo novo leva `@NoCardNumber` e `@Valid` em cascata, e o domínio recusa token ou titular que pareça número de cartão (`CardNumbers.looksLikeCardNumber`): `400 CARD_NUMBER_NOT_ACCEPTED`.
- Coerência com o M3 e a E03: bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$`.
- Cifragem (§8.3): o token e o titular com o `FieldCipher` do `shared` (AES-GCM, id da chave para rotação), nunca em claro no banco; a resposta nunca traz o token do provedor; a trilha e o log nunca trazem o token nem o titular.
- Grafo (§3.1, H16): a aresta `reservations → payments` entra no `ReservationsModule`, no `ModularityTest` e na tabela da §3.1 na mesma mudança; `payments` não conhece `reservations` (o dono é opaco).
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; **sem `DELETE`** (a remoção é uma ação `POST …/remove`); `POST` de escrita com `Idempotency-Key`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem token nem titular.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_27_1500`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final de trailers.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN no lugar do token** (16 dígitos com Luhn, com espaços ou hífens, seguido de CVV) ou no titular → `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, nada gravado nem logado. Tasks 1 e 2.
2. **O token nunca sai:** nem na resposta do `POST`, nem na leitura, nem na resposta guardada pela `Idempotency-Key`, nem na trilha, nem no log; no banco, só cifrado. Tasks 1 e 2.
3. **Reserva que não aceita token** (`CHECKED_OUT`, `CANCELLED`, `NO_SHOW`), inexistente, ou token de outra reserva na remoção → recusado com `code` estável, nada gravado. Task 2.
4. **Validade:** cartão já vencido, mês fora de 1 a 12, ano fora do formato → `400`; o expurgo apaga o token e o titular só depois da validade mais a retenção, uma vez, isolado por token. Task 1.
5. **Removido ou expurgado** não volta na leitura como ativo e não pode ser removido de novo sem `code` estável. Tasks 1 e 2.

## Decisões do plano

- **D1 — `payments.card_token`** (mutável: o token e o titular somem na remoção e no expurgo; não é pagamento, RN-03 não se aplica): `id`; `owner_type` (`RESERVATION`, `CHECK` com a lista); `owner_id`; `provider` (o código do provedor de cartão escolhido, `zeny.payments.card-provider`, com conexão; senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`); `token_ciphertext` (anulável só fora de `ACTIVE`); `brand`; `last4`; `holder_ciphertext` (anulável só fora de `ACTIVE`); `expiry_month` (1 a 12); `expiry_year` (2000 a 2099); `status` (`ACTIVE`, `REMOVED`, `PURGED`; `CHECK` de coerência: `ACTIVE` ⇔ cifrados presentes); `created_at`, `created_by`; `ended_at`, `ended_by` (anulável: o sistema no expurgo). Índice `(owner_type, owner_id, created_at)` e `(status, expiry_year, expiry_month)` para o expurgo. Sem `DELETE` pelo papel da aplicação (`REVOKE DELETE, TRUNCATE`).
- **D2 — domínio e API (`payments`):** `NewCardToken(owner: CardTokenOwner, token, brand, last4, holderName, expiryMonth, expiryYear)` confere no `init`: token `^[A-Za-z0-9_.:-]{8,255}$` e não `looksLikeCardNumber` (nem só de dígitos com 13 a 19); bandeira e 4 últimos nos formatos do M3; titular de 1 a 100 caracteres imprimíveis, sem quebra de linha e não `looksLikeCardNumber`; validade não vencida no fuso do hotel (o cartão vale até o fim do mês) — fora disso `400 PAYMENT_CARD_TOKEN_INVALID` com o campo (PAN: `400 CARD_NUMBER_NOT_ACCEPTED`). `PaymentsApi.registerCardToken(token: NewCardToken): CardTokenView`, `cardTokens(owner: CardTokenOwner): List<CardTokenView>` (todos, do mais novo ao mais antigo), `removeCardToken(owner: CardTokenOwner, id: CardTokenId): CardTokenView` (`ACTIVE → REMOVED`, apaga token e titular; de outro dono → `404 CARD_TOKEN_NOT_FOUND`; já removido ou expurgado → `409 CARD_TOKEN_NOT_ACTIVE`). `CardTokenView(id, owner, provider, brand, last4, holderName /* nulo fora de ACTIVE */, expiryMonth, expiryYear, status, createdAt, endedAt)`: **nunca o token**. Sem chamada ao provedor (o token chega pronto do componente do provedor; conferir o tipo do token na E10). Não confere permissão (o `reservations` confere). Trilha `payments.card-token.register` e `payments.card-token.remove`, retrato com dono, provedor, bandeira, 4 últimos, validade e situação — sem token nem titular.
- **D3 — expurgo (LGPD):** job `payments-card-token-purge` (ShedLock, `lockAtMostFor` `PT10M`, `zeny.payments.card-tokens.purge.interval` `PT1H`, `batch-size` 50, `zeny.payments.card-tokens.retention` `P30D`): o token `ACTIVE` cuja validade (fim do mês, no fuso do hotel) mais a retenção já passou vira `PURGED`, com token e titular apagados, isolado por token; trilha com ator sistema. A remoção pelo operador apaga na hora. Custo aceito: o titular de uma reserva já encerrada fica cifrado até a remoção ou o expurgo (a remoção automática no fim da estadia é da E04/M8, que liga o token à garantia).
- **D4 — `reservations` (H16):** a aresta `reservations → payments` no `ReservationsModule` (KDoc), no `ModularityTest` e na tabela da §3.1. Novo `ReservationCardTokensController` em `/reservations/{id}/card-tokens`: `GET` (`reservations.reservations.read`) lista pela `PaymentsApi.cardTokens`; `POST` (`reservations.reservations.manage`, `Idempotency-Key`, `201`) com o corpo estrito `CardTokenRequest { token, brand, last4, holderName, expiryMonth, expiryYear }` (todo texto `@NoCardNumber`; o DTO entra na lista do `CardNumberGuardArchitectureTest`); `POST /{tokenId}/remove` (`reservations.reservations.manage`, `Idempotency-Key`). Um serviço `ReservationCardTokens` (`@Transactional`, `@Audited` `reservations.card-token.register`/`remove`, retrato sem token nem titular) confere a reserva (inexistente → `404` do `reservations`; `CHECKED_OUT`, `CANCELLED` ou `NO_SHOW` → `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED` no registro; a listagem e a remoção valem em qualquer situação) e chama a `PaymentsApi` com o dono `RESERVATION` + id. A resposta `CardTokenResponse` espelha o `CardTokenView` (situação como `x-extensible-enum`), sem o token. Nenhuma mudança na garantia da reserva (`GuaranteeMethod`) nesta etapa.
- **D5 — documentação:** ARCHITECTURE §8.3 (o token de cartão e o titular na lista de campos cifrados e na pendência de rotação da M8 E15; a LGPD com o expurgo), §12.2 (subseção "Token de cartão para garantia (M7 E20)": D1 a D4, custos aceitos), §13 (o job), §3.1 (a aresta); `docs/payments/provider-port-matrix.md` (o tipo de token reutilizável a conferir na E10).

## Revisão de arquitetura

(a preencher pelo orquestrador depois da revisão do `revisor-arquitetura`)

### Task 1: Token de cartão no `payments` e o expurgo

**Objetivo:** implementar D1 a D3 e a parte do `payments` da D5.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1600__create_card_tokens.sql`;
- novo `payments/domain/CardToken.kt`, novo `payments/application/CardTokens.kt` (serviço e a interface `CardTokenStore`), novo `payments/infrastructure/CardTokenPersistence.kt`, novo `payments/infrastructure/CardTokenPurgeJob.kt`, `payments/PaymentsApi.kt` e `payments/application/PaymentIntentService.kt` (delegação), `payments/application/PaymentsAudit.kt`, `payments/PaymentsErrorCodes.kt`, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.card-tokens.*`);
- `docs/ARCHITECTURE.md` §8.3, §12.2, §13; `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração e os documentos.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `FieldCipher`, `CardNumbers`, `PaymentProviders.card()` e a conexão (como `TerminalOperations.configuredProvider`), `HotelApi` (fuso, para a validade), `AuditContext`, `CurrentActor`, `Clock`.
- Produz: `CardTokenId`; `CardTokenOwner(type: CardTokenOwnerType /* RESERVATION */, id: UUID)`; `NewCardToken`; `CardTokenView`; `CardTokenStatus { ACTIVE, REMOVED, PURGED }`; `PaymentsApi.registerCardToken`, `cardTokens`, `removeCardToken`; códigos `PAYMENT_CARD_TOKEN_INVALID`, `CARD_TOKEN_NOT_FOUND`, `CARD_TOKEN_NOT_ACTIVE`; `CardTokenPurgeJob` com `LOCK_NAME = "payments-card-token-purge"`.

**Critérios de aceite:**
- Registro grava só token e titular cifrados (o texto do banco não contém o token nem o titular em claro e decifra pelo `FieldCipher`), bandeira, 4 últimos, validade e dono; a view e a trilha nunca trazem o token; a trilha não traz o titular (Review Focus 2). Teste: `CardTokensTest` (`@IntegrationTest`).
- PAN (com e sem separadores, seguido de CVV) no token ou no titular → `400 CARD_NUMBER_NOT_ACCEPTED` sem gravar; token fora do formato, bandeira, 4 últimos ou validade inválidos ou cartão vencido → `400 PAYMENT_CARD_TOKEN_INVALID` com o campo; sem provedor de cartão → `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED` (Review Focus 1 e 4). Teste no `CardTokensTest`.
- Remoção: `ACTIVE → REMOVED` com token e titular apagados; de outro dono → `404 CARD_TOKEN_NOT_FOUND`; de novo → `409 CARD_TOKEN_NOT_ACTIVE` (Review Focus 5). Teste no `CardTokensTest`.
- Expurgo: só depois da validade mais a retenção, no fuso do hotel; uma vez; uma falha numa linha não para as outras. Teste: `CardTokenPurgeJobTest` (relógio controlado).
- Migração: sem colunas de PAN; `CHECK` de coerência da situação; sem `DELETE` pelo papel da aplicação. Teste: `CardTokenMigrationTest`.
- Documentos: `grep -n "payments-card-token-purge" docs/ARCHITECTURE.md` e `grep -n "Token de cartão para garantia (M7 E20)" docs/ARCHITECTURE.md` devolvem as linhas.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Token na reserva

**Objetivo:** implementar D4 e a parte do `reservations` da D5.

**Áreas tocadas:**
- `reservations/ReservationsModule.kt` (aresta e KDoc), novo `reservations/web/ReservationCardTokensController.kt`, novo `reservations/web/ReservationCardTokenDtos.kt` (corpo estrito e resposta), novo `reservations/application/ReservationCardTokens.kt`, `reservations/ReservationsErrorCodes.kt`, o arquivo de códigos de trilha do `reservations`;
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` (aresta), `src/test/kotlin/com/zeny/hotel/architecture/CardNumberGuardArchitectureTest.kt` (o DTO novo na lista);
- `api/openapi.yaml`, `docs/ARCHITECTURE.md` §3.1 e §12.2;
- testes.

**Tamanho:** ~50 min; 6 arquivos de produção, mais dois testes de arquitetura, o contrato e o documento.

**Depende de:** Task 1 (`PaymentsApi.registerCardToken`, `cardTokens`, `removeCardToken`).

**Interfaces:**
- Consome: `PaymentsApi` (Task 1), a leitura da reserva no `reservations`, `ReservationsPermissions.RESERVATIONS_READ`/`RESERVATIONS_MANAGE`.
- Produz: `GET /api/v1/reservations/{id}/card-tokens` (`listReservationCardTokens`), `POST /api/v1/reservations/{id}/card-tokens` (`registerReservationCardToken`), `POST /api/v1/reservations/{id}/card-tokens/{tokenId}/remove` (`removeReservationCardToken`); `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED`.

**Critérios de aceite:**
- Associar, listar e remover pela reserva, com a permissão certa (sem ela → `403`); a resposta (inclusive a guardada pela `Idempotency-Key`) nunca traz o token; a lista traz o titular só no `ACTIVE` (Review Focus 2). Teste: `ReservationCardTokensApiTest`.
- Corpo com PAN em qualquer campo de texto → `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, nada gravado; corpo estrito (campo desconhecido, número no lugar de texto) → `400 VALIDATION_FAILED` (Review Focus 1). Teste no `ReservationCardTokensApiTest`.
- Reserva inexistente → `404`; `CHECKED_OUT`, `CANCELLED` ou `NO_SHOW` → `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED` no registro; remoção de token de outra reserva → `404 CARD_TOKEN_NOT_FOUND` (Review Focus 3). Teste no `ReservationCardTokensApiTest`.
- `ApplicationModules.verify()` passa com a aresta `reservations → payments`, que está na tabela da §3.1; o `CardNumberGuardArchitectureTest` cobre o DTO novo. Teste: `ModularityTest`, `CardNumberGuardArchitectureTest`.
- Contrato: `./gradlew checkOpenApi` sem diff; `.github/scripts/check-api-breaking.sh` sem `ERR`; sem `DELETE` no contrato novo.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.reservations.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E04 / M8:** ligar o token à garantia da reserva (`GuaranteeMethod` cresce) e remover o token no fim da estadia; a cobrança sobre o token (uma capacidade nova da porta).
- **E10:** o tipo de token reutilizável do provedor real (o token de uso único não serve para garantia); a validação do token no provedor.
- **M8 E15:** o job de rotação de chave passa a re-cifrar também `payments.card_token`.
