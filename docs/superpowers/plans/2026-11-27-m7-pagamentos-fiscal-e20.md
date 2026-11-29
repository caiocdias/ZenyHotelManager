# E20 do M7 — Token de cartão para garantia: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** guardar o token que o componente do provedor gerou para a garantia de uma reserva (RF-PAG-04), sem PAN nem CVV, com o token e o titular cifrados em campo, associado à reserva pelo `reservations` (H16), legível sem o token do provedor, removível, e expurgado pela finalidade (fim da reserva mais uma janela), com a validade do cartão como teto (LGPD).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E20", **H16** (decisão do usuário: aresta `reservations → payments`, endpoint no `reservations.web`, dono `RESERVATION` + id), H14 d, "Restrições e invariantes" e os handoffs da E21 (guarda de PAN), da E03 e da E22. SPEC §5.11 (RF-PAG-04), §8.2.8 (`CardToken`), RNF-10, RF-RES-08, RN-20. ARCHITECTURE §3.1 (tabela e regra por camadas), §7, §8.3 (cifragem de campo, rotação e a pendência da M8 E15, PCI, LGPD), §11, §12.2, §13. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (parte `payments`), `ZenyHotelManager - Tipos do kernel` (cifragem de campo), a nota do módulo `reservations`, `ZenyHotelManager - Arquitetura e estrutura de módulos`, `ZenyHotelManager - Eventos e jobs` e as capturas pendentes do M7 (E21, E03, E18, E22). Código-modelo: `shared/FieldEncryption.kt` (`FieldCipher`, `EncryptedStringConverter`), `shared/CardNumbers.kt`, `payments/domain/PaymentProviderSettings.kt` e `infrastructure/PaymentProviderSettingsPersistence.kt` (credencial cifrada), `payments/application/CardPayments.kt` (`CardReport`, defesa de PAN no domínio, `toString` sem dados), `payments/application/TerminalOperations.kt` (`configuredProvider`), `payments/infrastructure/TefExpiryJob.kt` (job, trava da linha, isolamento), as migrações da E03/E14 (trigger de imutabilidade), `reservations/web/ReservationConfirmationController.kt` (subrecurso), `billing/web/ReceiptRequestDtos.kt` (`StrictCardResultBody`, corpo estrito), `reservations/ReservationsEvents.kt` (`ReservationCancelled`, `GuestCheckedOut`, `ReservationMarkedNoShow`), `reservations/ReservationsModule.kt`, `ModularityTest`, `architecture/CardNumberGuardArchitectureTest.kt`.

**Architecture:** o token vive no `payments` (tabela própria, cifrada em campo, sem chamada ao provedor) atrás da `PaymentsApi`, com dono opaco `RESERVATION` + id; o `payments` passa a ler o fuso do hotel (aresta `payments → hotel`, Plataforma, permitida pela regra por camadas). O `reservations` expõe `/reservations/{id}/card-tokens`, confere a reserva e a permissão, chama a `PaymentsApi` pela aresta `reservations → payments` (H16) e, ouvindo os próprios eventos de fim de reserva, agenda o expurgo dos tokens dela. A ligação com a garantia (`GuaranteeMethod`) e a cobrança sobre o token ficam para depois (E04 ou M8).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1 (ouvintes de eventos), Hibernate 7.4, Flyway 12, ShedLock 7, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** o token do provedor e o nome do titular, cifrados em campo e nunca na resposta, no log nem na trilha (o titular só na leitura); um PAN mandado no lugar do token ou do titular, com qualquer separador (Tasks 1 e 3).
- **autenticação ou autorização:** quem associa, lista e remove (`reservations.reservations.manage` e `.read`) e o token de outra reserva (Task 3).
- **parsing de entrada externa não confiável:** o corpo do token (formato, bandeira, 4 últimos, titular, validade) com entrada estrita (Tasks 1 e 3).
- **concorrência:** remoção × expurgo; duas remoções; registro × fim da reserva (Tasks 1, 2 e 3).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.card_token`; o expurgo que apaga o token e o titular (Tasks 1 e 2).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só o token do provedor, a bandeira, os 4 últimos, o titular e a validade. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração. Todo texto do corpo novo leva `@NoCardNumber` e `@Valid` em cascata; o domínio recusa o token que pareça número de cartão também com `_`, `.` ou `:` como separador, ou que seja só de dígitos com 13 ou mais, e o titular que pareça número de cartão: `400 CARD_NUMBER_NOT_ACCEPTED`; depois disso, qualquer outro dígito no titular é formato inválido (`400 PAYMENT_CARD_TOKEN_INVALID`).
- Coerência com o M3 e a E03: bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$`.
- Cifragem (§8.3): o token e o titular com o `FieldCipher` do `shared` (AES-GCM, id da chave para rotação), nunca em claro no banco; a resposta nunca traz o token do provedor; a trilha, o log e os `toString` nunca trazem o token nem o titular.
- Grafo (§3.1): a aresta `reservations → payments` (H16) e a aresta `payments → hotel` (Plataforma) entram no módulo, no `ModularityTest` (`allowed` e `publicApis`) e na tabela da §3.1 na mesma mudança; `payments` não conhece `reservations` (o dono é opaco).
- Concorrência: toda transição de situação do token (`ACTIVE → REMOVED | PURGED`, o prazo de expurgo) sob a trava da linha (`FOR UPDATE` e nova conferência, como o `TefExpiryJob`): uma vence, a outra dá `409 CARD_TOKEN_NOT_ACTIVE` (API) ou é ignorada (job), com uma só entrada na trilha.
- API: entrada estrita (desserializador próprio, como o `StrictCardResultBody`); enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; **sem `DELETE`** (a remoção é `POST …/remove`); `POST` de escrita com `Idempotency-Key`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem token nem titular.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_27_1500`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final de trailers.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN no lugar do token ou do titular** (16 dígitos com Luhn, com espaço, hífen, `_`, `.` ou `:`, seguido de CVV ou da validade, só dígitos com 20) → `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, nada gravado nem logado. Tasks 1 e 3.
2. **O token nunca sai:** nem na resposta do `POST`, nem na leitura, nem na resposta guardada pela `Idempotency-Key`, nem na trilha, nem no log, nem num `toString`; no banco, só cifrado. Tasks 1 e 3.
3. **Reserva que não aceita token** (`CHECKED_OUT`, `CANCELLED`, `NO_SHOW`), inexistente, ou token de outra reserva na remoção → recusado com `code` estável, nada gravado; o registro e o fim da reserva ao mesmo tempo não deixam token ativo sem prazo de expurgo. Tasks 2 e 3.
4. **Expurgo:** pelo fim da reserva mais a janela, ou pela validade mais a retenção, o que vier primeiro; uma vez; isolado por token; remoção e expurgo ao mesmo tempo → uma transição. Tasks 1 e 2.
5. **Removido ou expurgado** não volta como ativo (o banco recusa) e não é removido de novo sem `code` estável. Task 1.

## Decisões do plano

- **D1 — `payments.card_token`** (mutável: o token e o titular somem na remoção e no expurgo; não é pagamento, RN-03 não se aplica): `id`; `owner_type` (`RESERVATION`, `CHECK` com a lista); `owner_id`; `provider` e `environment` (o código e o ambiente do provedor de cartão escolhido, com conexão, no registro; um token de homologação não serve em produção); `token_ciphertext` e `holder_ciphertext` (anuláveis só fora de `ACTIVE`); `brand`; `last4`; `expiry_month` (1 a 12); `expiry_year` (2000 a 2099); `status` (`ACTIVE`, `REMOVED`, `PURGED`; `CHECK` de coerência: `ACTIVE` ⇔ cifrados presentes); `purge_after` (anulável: o prazo pelo fim do dono); `created_at`, `created_by`; `ended_at`, `ended_by` (anulável: o sistema no expurgo). Trigger: dono, provedor, ambiente, bandeira, 4 últimos, validade e criação nunca mudam; `REMOVED`/`PURGED` nunca voltam a `ACTIVE` (molde das migrações da E14/E03). `REVOKE DELETE, TRUNCATE` do papel da aplicação. Índices `(owner_type, owner_id, created_at)` e os do expurgo.
- **D2 — domínio e API (`payments`):** `NewCardToken(owner: CardTokenOwner, token, brand, last4, holderName, expiryMonth, expiryYear)` confere no `init`: token `^[A-Za-z0-9_.:-]{8,255}$` e recusado como PAN se, trocando `_`, `.` e `:` por espaço, passa no `looksLikeCardNumber`, ou se é só de dígitos com 13 ou mais; bandeira e 4 últimos nos formatos do M3; titular de 1 a 100 caracteres, só letras (Unicode), espaço e `.'-`, sem dígitos; validade não vencida no fuso do hotel (o cartão vale até o fim do mês) — fora disso `400 PAYMENT_CARD_TOKEN_INVALID` com o campo (PAN: `400 CARD_NUMBER_NOT_ACCEPTED`). `toString` sem token nem titular (como o `CardReport`). `PaymentsApi.registerCardToken(token: NewCardToken): CardTokenView`, `cardTokens(owner): List<CardTokenView>` (do mais novo ao mais antigo), `removeCardToken(owner, id: CardTokenId): CardTokenView` (`ACTIVE → REMOVED` sob trava da linha, apaga token e titular; de outro dono → `404 CARD_TOKEN_NOT_FOUND`; já removido ou expurgado → `409 CARD_TOKEN_NOT_ACTIVE`). `CardTokenView(id, owner, provider, environment, brand, last4, holderName /* nulo fora de ACTIVE */, expiryMonth, expiryYear, status, purgeAfter, createdAt, endedAt)`: **nunca o token**. O provedor é o de `zeny.payments.card-provider` com conexão (como o `TerminalOperations.configuredProvider`; senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`): até a E10 só o `FAKE_PSP` emite token, e um hotel só com TEF não guarda token — registrado na §12.2 com as alternativas (o código vindo no corpo e conferido; uma seleção própria quando houver capacidade de tokenização), para a E10 decidir. Sem chamada ao provedor. Não confere permissão. Trilha `payments.card-token.register` e `payments.card-token.remove`, retrato sem token nem titular.
- **D3 — retenção (LGPD, ruling do orquestrador, revisável pelo usuário):** pela finalidade — `PaymentsApi.scheduleCardTokenPurge(owner, endedAt: Instant)` grava, sob trava, `purge_after = endedAt + zeny.payments.card-tokens.retention-after-end` (`P30D`, para a multa de no-show e o chargeback do M8) em todo token `ACTIVE` do dono que ainda não tenha prazo (idempotente); o teto é a validade do cartão (fim do mês, no fuso do hotel) mais `zeny.payments.card-tokens.retention` (`P30D`). `PaymentsApi.cancelCardTokenPurge(owner)` limpa, sob trava, o `purge_after` dos tokens `ACTIVE` do dono (a reserva reativada volta a precisar da garantia; o teto pela validade continua). Ambos `@Audited` (`payments.card-token.schedule-purge`, `payments.card-token.cancel-purge`), ator sistema. Job `payments-card-token-purge` (ShedLock, `lockAtMostFor` `PT10M`, `zeny.payments.card-tokens.purge.interval` `PT1H`, `batch-size` 50): o token `ACTIVE` com `purge_after` vencido ou com o teto vencido vira `PURGED`, com token e titular apagados, sob trava e isolado por token, com trilha de ator sistema. A remoção pelo operador apaga na hora. *Alternativas descartadas:* remoção imediata no fim da reserva (o M8 teria de reabrir a regra para a multa de no-show); só a validade como âncora (anos de retenção de dado pessoal e de credencial cobrável depois da estadia).
- **D4 — `reservations` (H16):** a aresta `reservations → payments` no `ReservationsModule` (KDoc), no `ModularityTest` (`allowed` e `publicApis`) e na tabela da §3.1. Ouvinte dos próprios eventos (`ReservationCancelled`, `GuestCheckedOut`, `ReservationMarkedNoShow`) que chama `scheduleCardTokenPurge(RESERVATION + id, instante do evento)`, idempotente, e de `ReservationReactivated`, que chama `cancelCardTokenPurge(RESERVATION + id)`. O ouvinte é assíncrono e sem ordem garantida (e uma publicação falhada é reprocessada): por isso ele decide pela **situação atual** da reserva, relida, e não pelo evento — `CHECKED_OUT`, `CANCELLED` ou `NO_SHOW` agenda o expurgo com o instante do evento; ativa, limpa o prazo. A trava do registro casa com o mecanismo de trava que o cancelamento e o no-show já usam na reserva. Novo `ReservationCardTokensController` em `/reservations/{id}/card-tokens`: `GET` (`reservations.reservations.read`) pela `PaymentsApi.cardTokens`; `POST` (`reservations.reservations.manage`, `Idempotency-Key`, `201`) com o corpo estrito `CardTokenRequest { token, brand, last4, holderName, expiryMonth, expiryYear }` (desserializador próprio; todo texto `@NoCardNumber`; o tipo e o `@RequestBody` do controller entram no `CardNumberGuardArchitectureTest`, também na trava do `@Valid`); `POST /{tokenId}/remove` (`reservations.reservations.manage`, `Idempotency-Key`). O serviço `ReservationCardTokens` (`@Transactional`, `@Audited` `reservations.card-token.register`/`remove`, retrato sem token nem titular) trava a reserva no registro (contra o fim simultâneo), confere a situação (inexistente → `404 RESERVATION_NOT_FOUND`; `CHECKED_OUT`, `CANCELLED` ou `NO_SHOW` → `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED`; a listagem e a remoção valem em qualquer situação) e chama a `PaymentsApi` com o dono `RESERVATION` + id. As respostas de escrita (`POST` e `remove`) **não** trazem o titular (a resposta guardada pela `Idempotency-Key` por 24 h não o leva); só o `GET` o traz, no `ACTIVE`. `CardTokenResponse` sem o token (situação como `x-extensible-enum`). Nenhuma mudança na garantia da reserva.
- **D5 — documentação:** ARCHITECTURE §3.1 (cada aresta na fatia que a cria); §8.3 (o token e o titular na lista de campos cifrados e na pendência de rotação da M8 E15; o tópico PCI passa a "token, bandeira, 4 últimos, titular e validade"; o titular sai em claro na leitura da reserva, ao contrário do documento, que nenhuma listagem decifra; a LGPD com o expurgo pela finalidade); §12.2 (subseção "Token de cartão para garantia (M7 E20)": D1 a D4, a origem do provedor e as alternativas, custos aceitos); §13 (o job); `docs/payments/provider-port-matrix.md` (o tipo de token reutilizável e o formato real do token a conferir na E10; a regra de PAN no token falha fechada). Na linha "Arquitetura" do "Contexto confirmado" do roadmap, a aresta `payments → hotel`.

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus).
- **Rodada 0:** bloqueado, 4 Importantes: a aresta `payments → hotel` não declarada; a guarda de PAN fraca no token e no titular; a retenção ancorada na validade do cartão (que o revisor disse caber ao usuário e o orquestrador decidiu pela opção recomendada, retenção pela finalidade, revisável pelo usuário: D3; na rodada 1, o revisor julgou que o ruling pode seguir sem o usuário — é a opção mais protetora, o que resta de decisão é configuração e uma coluna anulável, e não há token real em produção antes da E10); a concorrência fora dos Riscos. Os 10 Menores entraram.
- **Rodada 1:** bloqueado, 1 Importante: a reativação deixava o token da reserva de novo confirmada com prazo de expurgo (agora `cancelCardTokenPurge` pelo `ReservationReactivated`). Os Menores entraram (a §3.1 na fatia de cada aresta; o código de erro do titular; a trilha das duas operações novas; a asserção do `delete`).
- **Rodada 2:** aprovado com notas, 3 Menores aplicados: o ouvinte decide pela situação atual da reserva (contra a ordem dos eventos); as Interfaces da Task 2; este resumo.
- **Não verificado pelo revisor:** o mecanismo de trava do cancelamento e do no-show na reserva (o desenvolvedor casa com ele); a entrega dos eventos do próprio módulo ao ouvinte; o formato real do token (E10).

### Task 1: Token de cartão no `payments`

**Objetivo:** implementar D1, D2 e o expurgo pelo teto da D3 (a validade), com a aresta `payments → hotel`.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1600__create_card_tokens.sql` (tabela, trigger, `REVOKE`; renumerada para `V2026_11_29_1000` em 2026-11-29, `1f17d73`, acima da maior migração da `main`, e a `_1700` da Task 2 para `V2026_11_29_1100`);
- novo `payments/domain/CardToken.kt`, novo `payments/application/CardTokens.kt` (serviço e a interface `CardTokenStore`), novo `payments/infrastructure/CardTokenPersistence.kt`, novo `payments/infrastructure/CardTokenPurgeJob.kt`, `payments/PaymentsApi.kt` e `payments/application/PaymentIntentService.kt` (delegação), `payments/application/PaymentsAudit.kt`, `payments/PaymentsErrorCodes.kt`, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.card-tokens.*`), `payments/PaymentsModule.kt` (aresta `hotel` e KDoc);
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` (o teste do `payments`); `docs/ARCHITECTURE.md` §3.1 (a linha do `payments` com `hotel`) e a linha "Arquitetura" do "Contexto confirmado" do roadmap;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `FieldCipher`, `CardNumbers`, `PaymentProviders.card()` e a conexão, `HotelApi.timezone()`, `AuditContext`, `CurrentActor`, `Clock`.
- Produz: `CardTokenId`; `CardTokenOwner(type: CardTokenOwnerType /* RESERVATION */, id: UUID)`; `NewCardToken`; `CardTokenView`; `CardTokenStatus { ACTIVE, REMOVED, PURGED }`; `PaymentsApi.registerCardToken`, `cardTokens`, `removeCardToken`; `CardTokenStore` (com a trava da linha e as devidas do expurgo, que a Task 2 estende com o `purge_after`); códigos `PAYMENT_CARD_TOKEN_INVALID`, `CARD_TOKEN_NOT_FOUND`, `CARD_TOKEN_NOT_ACTIVE`; `CardTokenPurgeJob` com `LOCK_NAME = "payments-card-token-purge"`.

**Critérios de aceite:**
- Registro grava só token e titular cifrados (o texto do banco não contém o token nem o titular em claro e decifra pelo `FieldCipher`), bandeira, 4 últimos, validade, dono, provedor e ambiente; a view, a trilha, o log e o `toString` nunca trazem o token; a trilha e o `toString` não trazem o titular (Review Focus 2). Teste: `CardTokensTest` (`@IntegrationTest`).
- PAN no token (espaço, hífen, `_`, `.`, `:`; seguido de CVV; colado à validade, 20 dígitos) ou no titular → `400 CARD_NUMBER_NOT_ACCEPTED` sem gravar; titular com dígito, token fora do formato, bandeira, 4 últimos ou validade inválidos ou cartão vencido → `400 PAYMENT_CARD_TOKEN_INVALID` com o campo; sem provedor de cartão → `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED` (Review Focus 1). Teste no `CardTokensTest`.
- Remoção: `ACTIVE → REMOVED` com token e titular apagados; de outro dono → `404 CARD_TOKEN_NOT_FOUND`; de novo → `409 CARD_TOKEN_NOT_ACTIVE`; duas remoções simultâneas → uma transição, uma entrada na trilha (Review Focus 5). Teste no `CardTokensTest` e `CardTokenConcurrencyTest` (duas transações reais).
- Expurgo pelo teto: só depois da validade mais a retenção, no fuso do hotel; uma vez; uma falha numa linha não para as outras; remoção e expurgo simultâneos → uma transição. Teste: `CardTokenPurgeJobTest` (relógio controlado) e `CardTokenConcurrencyTest`.
- Migração: sem colunas de PAN; `CHECK` de coerência; o trigger recusa voltar a `ACTIVE` e mudar o dono; sem `DELETE` pelo papel da aplicação. Teste: `CardTokenMigrationTest`.
- `ApplicationModules.verify()` com `payments → shared, notifications, hotel`. Teste: `ModularityTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Retenção pela finalidade

**Objetivo:** implementar o prazo de expurgo pelo fim da reserva (D3) e o ouvinte do `reservations` (parte da D4), com a aresta `reservations → payments`.

**Áreas tocadas:**
- `payments/application/CardTokens.kt` (`scheduleCardTokenPurge` e `cancelCardTokenPurge`), `payments/infrastructure/CardTokenPersistence.kt` (o `purge_after` nas devidas), `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação), `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`retention-after-end`);
- `payments/application/PaymentsAudit.kt` (os dois códigos de trilha);
- `reservations/ReservationsModule.kt` (aresta e KDoc), novo `reservations/application/ReservationCardTokenRetention.kt` (o ouvinte dos quatro eventos);
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` (o teste do `reservations`: `allowed` e `publicApis`); `docs/ARCHITECTURE.md` §3.1 (a linha do `reservations` com `payments`);
- testes.

**Tamanho:** ~45 min; 9 arquivos de produção.

**Depende de:** Task 1.

**Interfaces:**
- Consome: `CardTokenStore` (Task 1), `ReservationCancelled`, `GuestCheckedOut`, `ReservationMarkedNoShow`, `ReservationReactivated` e a leitura da situação atual da reserva.
- Produz: `PaymentsApi.scheduleCardTokenPurge(owner: CardTokenOwner, endedAt: Instant): Int` (quantos tokens ganharam prazo) e `PaymentsApi.cancelCardTokenPurge(owner: CardTokenOwner): Int`.

**Critérios de aceite:**
- Cancelar, fazer o check-out ou marcar no-show de uma reserva com token ativo grava `purge_after = instante do evento + P30D` nos tokens dela; o evento repetido não muda o prazo; o job expurga no prazo, e não antes (Review Focus 4). Teste: `ReservationCardTokenRetentionTest` (`@IntegrationTest`, relógio controlado).
- Reativar a reserva cancelada limpa o prazo: cancelar, reativar e passar do prazo → o token segue `ACTIVE` (só o teto pela validade vale); reprocessar o `ReservationCancelled` depois da reativação não dá prazo ao token (o ouvinte decide pela situação atual). Teste no `ReservationCardTokenRetentionTest`.
- `scheduleCardTokenPurge` sob trava, concorrente com a remoção → uma transição coerente (o removido não ganha prazo). Teste no `CardTokenConcurrencyTest`.
- `ApplicationModules.verify()` passa com a aresta `reservations → payments`. Teste: `ModularityTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.reservations.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 3: Token na reserva e documentação

**Objetivo:** implementar o subrecurso da D4 e a D5.

**Áreas tocadas:**
- novo `reservations/web/ReservationCardTokensController.kt`, novo `reservations/web/ReservationCardTokenDtos.kt` (corpo estrito e resposta), novo `reservations/application/ReservationCardTokens.kt`, `reservations/ReservationsErrorCodes.kt`, os códigos de trilha do `reservations`;
- `src/test/kotlin/com/zeny/hotel/architecture/CardNumberGuardArchitectureTest.kt` (o tipo e o `@RequestBody` novos);
- `api/openapi.yaml`, `docs/ARCHITECTURE.md` §8.3, §12.2, §13, `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~60 min; 5 arquivos de produção, mais o teste de arquitetura, o contrato e os documentos.

**Depende de:** Task 2.

**Interfaces:**
- Consome: `PaymentsApi.registerCardToken`, `cardTokens`, `removeCardToken`; a leitura e a trava da reserva no `reservations`.
- Produz: `GET /api/v1/reservations/{id}/card-tokens` (`listReservationCardTokens`), `POST /api/v1/reservations/{id}/card-tokens` (`registerReservationCardToken`), `POST /api/v1/reservations/{id}/card-tokens/{tokenId}/remove` (`removeReservationCardToken`); `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED`.

**Critérios de aceite:**
- Associar, listar e remover pela reserva, com a permissão certa (sem ela → `403`); as respostas de escrita (inclusive a guardada pela `Idempotency-Key`) não trazem o token nem o titular; a lista traz o titular só no `ACTIVE`, nunca o token (Review Focus 2). Teste: `ReservationCardTokensApiTest`.
- Corpo com PAN em qualquer campo de texto → `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, nada gravado; corpo estrito (campo desconhecido, número no lugar de texto, texto no lugar de número) → `400 VALIDATION_FAILED` (Review Focus 1). Teste no `ReservationCardTokensApiTest`.
- Reserva inexistente → `404 RESERVATION_NOT_FOUND`; `CHECKED_OUT`, `CANCELLED` ou `NO_SHOW` → `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED` no registro; registro e cancelamento simultâneos → ou o token é recusado, ou ele ganha o prazo de expurgo (nunca ativo sem prazo numa reserva cancelada); remoção de token de outra reserva → `404 CARD_TOKEN_NOT_FOUND` (Review Focus 3). Teste no `ReservationCardTokensApiTest` e num teste concorrente.
- O `CardNumberGuardArchitectureTest` cobre o tipo e o `@RequestBody` novos. Teste: `CardNumberGuardArchitectureTest`.
- Contrato: `./gradlew checkOpenApi` sem diff; `.github/scripts/check-api-breaking.sh` sem `ERR`; nenhuma operação `delete` nos caminhos com `card-tokens` (asserção sobre o contrato gerado no `ReservationCardTokensApiTest`).
- Documentos: `grep -n "Token de cartão para garantia (M7 E20)" docs/ARCHITECTURE.md` e `grep -n "payments-card-token-purge" docs/ARCHITECTURE.md` devolvem as linhas.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.reservations.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E04 / M8:** ligar o token à garantia da reserva (`GuaranteeMethod` cresce); a cobrança sobre o token (uma capacidade nova da porta); a multa de no-show dentro da janela de `retention-after-end`.
- **E10:** o tipo de token reutilizável do provedor real (o token de uso único não serve para garantia), o formato real do token contra a regra de PAN, a validação do token no provedor e a origem do provedor (seleção própria de tokenização).
- **M8 E15:** o job de rotação de chave passa a re-cifrar também `payments.card_token`.
