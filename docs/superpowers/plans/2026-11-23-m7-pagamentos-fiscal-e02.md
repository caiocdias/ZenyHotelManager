# E02 do M7 — Pix no provedor: cobrança, confirmação e expiração: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** cobrar por Pix no provedor a partir de uma intenção de qualquer alvo (QR Code e copia-e-cola), confirmar o pagamento automaticamente por webhook ou por consulta periódica, expirar as cobranças vencidas e expor `retry`/`dismiss` dos pedidos ao provedor, tudo no `payments`. O recebimento na conta, o turno (H4) e a devolução com aprovação são da E15 (H10).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E02", H3 (webhook como gatilho autenticado e confirmação pela consulta), H10, "Restrições e invariantes" e os handoffs da E01 e da E14 (notas para a E02). SPEC §5.11 (RF-PAG-01, 02, 06), §8.2.8 e §8.3. ARCHITECTURE §3.1, §7, §8.1 (credencial de serviço), §8.3, §12 e §12.2, §13. Brain: `ZenyHotelManager - Segurança, autenticação e autorização` (realms de serviço), `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo printing` (realm do agente) e as capturas pendentes `… m7-pagamentos-fiscal E01` e `… E14`. Código-modelo: `printing/infrastructure/PrintAgentRealm.kt` e `PrintAgent.hashOf` (token opaco por SHA-256, `ServicePrincipal`), `shared/web/ServiceCredentialSecurity.kt`, `fnrh/web/FnrhSubmissionsController.kt` (`retry`/`dismiss`/lista), `fnrh/infrastructure/FnrhSubmissionJob.kt`; no `payments`: `PaymentConfirmations`, `ProviderObservations.fromCharge`, `PaymentRequests`, `PaymentRequestSender`, `PaymentRequestRecorder`, `ProviderRequestHandlers`, `PaymentProviderSettingsService`.

**Architecture:** tudo no `payments`; nenhuma aresta nova (`shared`, `notifications`).
- `PaymentPixCharges.start` cria a intenção com o provedor Pix selecionado, `providerReference` = `newServerReference()` (o txid) e `expiresAt`, e enfileira `CREATE_PIX_CHARGE` na transação de quem chama; `PaymentPixCharges.send` (fora de transação) envia logo depois e devolve a cobrança. O handler de `CREATE_PIX_CHARGE` passa a devolver o copia-e-cola, gravado em `payments.pix_charge` pelo recorder na mesma transação do `SENT`.
- Confirmação: uma função única `PixChargeChecks.check(intentId)` consulta o provedor (`charge(txid)`) e aplica `PaymentConfirmations.confirm` ou `expire`; o webhook, o polling e a expiração usam só ela (H3: o corpo do webhook nunca confirma).
- Webhook: `PixWebhookRealm` (`ServiceCredentialRealm`) com um segredo por provedor gerado pelo servidor e guardado só como SHA-256; `POST /api/v1/payments/webhooks/{code}/pix` com a lista de txids.
- Job `payments-pix-checks` (ShedLock) para polling e expiração.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Security 7, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, WireMock e Testcontainers nos testes.

**Riscos:**
- **autenticação ou autorização:** endpoint chamado por terceiro numa cadeia de credencial de serviço; geração do segredo; `retry`/`dismiss` e lista (Tasks 2 e 3).
- **dado pessoal ou segredo:** segredo do webhook só em hash e devolvido uma vez; copia-e-cola e corpo do provedor fora do log e da trilha (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** corpo do webhook (só txids, tamanho limitado, entrada estrita) e respostas da consulta (Tasks 2 e 3).
- **concorrência:** webhook e polling simultâneos na mesma cobrança; envio direto × job da E14; confirmação × expiração (Tasks 1 e 3).
- **cálculo de valor monetário:** valor da cobrança igual ao da intenção; divergência de valor vira linha de divergência (Tasks 1 e 3).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.pix_charge` e coluna nova em `payments.provider_settings` (Tasks 1 e 2).

## Global Constraints

- H3: o webhook é só gatilho autenticado; o pagamento só é confirmado depois da consulta ao provedor pela porta, pelo mesmo caminho do polling. Sem segredo válido, `401`; nada é consultado nem gravado.
- Segredo do webhook: gerado pelo servidor (32 bytes aleatórios, codificação URL-safe, prefixo próprio como o `zpa_` do agente), devolvido uma única vez na geração, guardado só como SHA-256 hex, nunca em log, trilha, exceção ou resposta posterior (só `webhookSecretSet`). Trocar gera outro e invalida o anterior.
- A cadeia do realm é a da §8.1: `Authorization: Bearer`, prefixo exclusivo `/api/v1/payments/webhooks/`; o `ApiSecurityTest` cobre o realm novo e nenhuma rota pública ou de usuário casa com o prefixo. O provedor do principal precisa ser o `{code}` do caminho (senão `403`, sem efeito).
- Corpo do webhook: entrada estrita (§7), só `pix[].txid` no padrão `[a-zA-Z0-9]{26,35}`, no máximo 50 itens (`400` acima); campos extras ignorados sem serem lidos; o corpo nunca vai a log nem trilha. Txid desconhecido é ignorado sem revelar existência (mesma resposta `204`).
- Toda chamada ao provedor fora de transação do banco; `PaymentPixCharges.send` e `PixChargeChecks.check` recusam transação ativa. Quem chama `start` numa transação chama `send` depois que ela retorna (nunca num `afterCommit`).
- Idempotência: confirmação pelo `endToEndId` (E01, D2); webhook e polling simultâneos geram um `PaymentSucceeded`. Expirar só depois de a consulta dizer que não foi pago; pago depois do vencimento vira divergência (`PAID_AFTER_EXPIRY`, E01).
- Copia-e-cola: até 512 caracteres ASCII imprimíveis (`CHECK`), gravado com o `SENT`, nunca em log nem trilha; é a única informação do provedor persistida além dos ids (é o que o pagador lê).
- Sem `PaymentSucceeded` com alvo do `billing` nesta etapa (H10): testes usam `PaymentPurpose`/alvo próprio de teste; o `PaymentSucceededListener` do `billing` ainda falha de propósito (H1).
- Contrato: `x-extensible-enum` para enum de resposta que cresce; `pattern` ECMA-262; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `check-api-breaking.sh` sem `ERR`.
- Auditoria: escrita `@Transactional` pública com `@Audited` (inclusive ação de sistema); retrato sem segredo, sem copia-e-cola, sem referência do provedor.
- Migração na pasta `payments`, versão posterior a `V2026_11_23_1000`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Webhook e polling ao mesmo tempo na mesma cobrança:** um `PaymentSucceeded`, nenhum `500`. Teste concorrente na Task 3.
2. **Webhook forjado ou de outro provedor:** sem segredo, segredo antigo depois da troca, segredo do provedor A no caminho do B → `401`/`403`, nenhuma consulta no WireMock e nenhuma trilha. Task 2.
3. **Corpo hostil no webhook:** JSON malformado, 51 txids, txid fora do padrão, campos gigantes → `400` sem eco do corpo; txid desconhecido → `204` sem consulta. Task 2.
4. **Cobrança vencida:** consulta antes de expirar; pago antes do vencimento e notado depois confirma; pago depois do vencimento vira divergência. Task 3.
5. **Envio da cobrança para intenção que já não está `PENDING`** (cancelada ou expirada antes do envio): nenhuma cobrança viva no PSP (`REQUEST_INVALID` sem chamada). Task 1.

## Decisões do plano

- **D1 — iniciar e enviar a cobrança** (`payments/application/PaymentPixCharges.kt`):
  - `start(NewPixCharge(purpose, target, amount, expiresIn)): PixChargeView` — `@Transactional` + `@Audited(payments.pix-charge.start)`: exige o provedor Pix selecionado (`PaymentProviders.pix()`; sem ele `422 PAYMENT_PIX_NOT_CONFIGURED`), `expiresIn` entre 1 min e 7 dias (`400 PAYMENT_INTENT_INVALID`), cria a intenção pelo `PaymentIntentService` com o provedor selecionado, `providerReference = newServerReference()` e `expiresAt = now + expiresIn`, e chama `PaymentRequests.enqueueCharge`. Devolve a cobrança `PENDING` sem copia-e-cola.
  - `send(intentId): PixChargeView` — fora de transação: `PaymentRequestSender.send(requestId)` e relê; a cobrança volta com copia-e-cola se `SENT`, ou sem ele com a situação do pedido.
  - `PaymentsApi` ganha `startPixCharge`, `sendPixCharge` e `pixCharge(intentId): PixChargeView?` (sem conferir permissão, como o resto da `PaymentsApi`; o `billing` confere na E15).
  - `PixChargeView`: `intentId`, `txid`, `amount`, `expiresAt`, `copyAndPaste?`, `status` (`PENDING`, `SUCCEEDED`, `FAILED`, `EXPIRED`), `requestStatus`.
- **D2 — `payments.pix_charge`** (intent_id PK/FK, txid, copy_and_paste, created_at): *append-only* (`REVOKE UPDATE, DELETE, TRUNCATE` e `AppendOnlyTables`), gravada pelo `PaymentRequestRecorder.sent` quando o resultado traz copia-e-cola. `ProviderWriteResult` ganha `copyAndPaste: String?`; o handler de `CREATE_PIX_CHARGE` o preenche da resposta e o `Found` da conciliação também.
- **D3 — verificações no envio** (notas da E01 e da E14): no caminho de escrita (sem marca prévia ou depois de `NotFound` + `renewForResend`), `CREATE_PIX_CHARGE` exige intenção `PENDING` e `REFUND` exige devolução `REQUESTED`; senão `REQUEST_INVALID` sem chamada. Falha de gravação persistente (nota da revisão final da E14): quando a gravação do resultado lança, o sender chama `recorder.failed(INTERNAL_ERROR, temporary = true, keepMark = true)` em transação própria, gastando uma tentativa (assim o pedido chega a `FAILED` e alerta na 8ª em vez de consultar para sempre); se essa gravação também lançar, só log.
- **D4 — confirmação pela consulta** (`payments/application/PixChargeChecks.kt`):
  - `check(intentId): PixCheckOutcome` — fora de transação; intenção Pix `PENDING` com pedido `SENT` (ou já `SUCCEEDED`/`EXPIRED`, para registrar divergência); consulta `pixCharges(intent.provider).charge(txid)`; `ProviderObservations.fromCharge` → `PaymentConfirmations.confirm`; se `StillPending` e `now ≥ expiresAt`, `PaymentIntentService.expire(intentId)` (`@Audited payments.payment-intent.expire`, condicionado a ainda `PENDING`).
  - `PaymentConfirmations` (notas da E01): `succeededAt` = `paidAt` limitado a `[createdAt, now]`; o mesmo `endToEndId` já usado por outra intenção vira divergência `DUPLICATE_END_TO_END_ID` (kind novo no `CHECK`); `ConfirmationOutcome.Unchanged` tratado.
  - Falha da consulta → log com a falha e nada gravado (a próxima verificação tenta de novo).
- **D5 — webhook** (`payments/infrastructure/PixWebhookRealm.kt` e `payments/web/PixWebhookController.kt`):
  - realm `payments-webhook`, `pathPrefix = "/api/v1/payments/webhooks/"`, `openApiScheme = "paymentsWebhookToken"`; `authenticate(token)` só com o prefixo `zpw_`, procura `provider_settings.webhook_secret_hash = sha256(token)` e devolve `ServicePrincipal(name, settingsId, stamp)`, `stamp` = geração do segredo.
  - `POST /api/v1/payments/webhooks/{code}/pix` com `{"pix":[{"txid":"…"}]}` → para cada txid conhecido do provedor, `PixChargeChecks.check`; resposta `204` sempre que autenticado e corpo válido. `{code}` diferente do provedor do principal → `403`.
  - Geração: `POST /api/v1/payment-providers/{code}/settings/webhook-secret` com `If-Match` (`payments.settings.manage`, `@Audited payments.provider-settings.webhook-secret`), devolve `201` com o segredo uma única vez; coluna nova `webhook_secret_hash` e `webhook_secret_generation` em `provider_settings`; `GET` da configuração ganha `webhookSecretSet`. `clear-credentials` também apaga o segredo do webhook.
- **D6 — job e modo** (`payments/infrastructure/PixChecksJob.kt`): `payments-pix-checks`, `@SchedulerLock(lockAtMostFor = "PT30M")`, `zeny.payments.pix.checks.interval` `PT1M`, `initial-delay` `PT1M`, `batch-size` 50; `zeny.payments.pix.polling-enabled` (padrão `true`): ligado, verifica as cobranças `PENDING` com pedido `SENT`, das mais antigas para as mais novas; desligado, só as vencidas (expiração não depende do modo). ARCHITECTURE §13.
- **D7 — pedidos pela API** (`payments/web/PaymentProviderRequestsController.kt`): `GET /api/v1/payment-provider-requests` (cursor, filtro `status`, `payments.integration.manage`), `POST /api/v1/payment-provider-requests/{id}/retry` e `/dismiss`, como o `FnrhSubmissionsController`; resposta sem referência nem id remoto; `404 PAYMENT_REQUEST_NOT_FOUND`, `409 PAYMENT_REQUEST_INVALID_TRANSITION`.

## Revisão de arquitetura

(preenchida depois da revisão)

---

### Task 1: Cobrança Pix: iniciar, enviar e guardar o copia-e-cola

**Objetivo:** implementar D1, D2 e D3.

**Áreas tocadas:**
- novo `payments/application/PaymentPixCharges.kt` (`start`, `send`, `pixCharge`, `PixChargeView`);
- `payments/PaymentsApi.kt` (`startPixCharge`, `sendPixCharge`, `pixCharge`, `NewPixCharge`), `payments/application/PaymentIntentService.kt` (implementa as novas da `PaymentsApi`);
- `payments/application/PaymentRequestRecorder.kt` (`ProviderWriteResult.copyAndPaste`, gravação da `pix_charge`), `payments/application/ProviderRequestHandlers.kt` (copia-e-cola no `send` e no `Found`; D3), `payments/application/PaymentRequestSender.kt` (D3: gravação que lança);
- novo `payments/infrastructure/PixChargePersistence.kt`; `payments/infrastructure/PaymentsPersistence.kt` (`AppendOnlyTables`);
- `payments/application/PaymentsAudit.kt`, `payments/PaymentsErrorCodes.kt`;
- migração nova `payments/V2026_11_23_1100__create_pix_charges.sql`;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentRequests.enqueueCharge`, `PaymentRequestSender.send`, `PaymentProviders.pix()`, `PaymentIdentifiers.newServerReference`.
- Produz: `PaymentsApi.startPixCharge(charge: NewPixCharge): PixChargeView`, `sendPixCharge(intentId: PaymentIntentId): PixChargeView`, `pixCharge(intentId: PaymentIntentId): PixChargeView?`; `ProviderWriteResult(remoteRef: String, copyAndPaste: String? = null)`; `PixChargeStore.find(intentId)`.

**Critérios de aceite:**
- `start` + `send` pelo `FAKE_PSP` (WireMock) devolvem txid, copia-e-cola e vencimento; a intenção tem `providerReference` = txid e `expiresAt`; uma intenção já `EXPIRED` ou `FAILED` antes do envio → `REQUEST_INVALID` sem `PUT`; provedor Pix não selecionado → `422 PAYMENT_PIX_NOT_CONFIGURED`; `expiresIn` fora de 1 min..7 dias → `400`. Teste: `PaymentPixChargesTest` (`@IntegrationTest`).
- Conciliação depois de timeout grava o copia-e-cola encontrado na consulta. Teste no `PaymentPixChargesTest`.
- `payments.pix_charge`: *append-only* pelo dono e pelo papel da aplicação; `CHECK` do copia-e-cola; nada do copia-e-cola no log nem na trilha. Teste: `PixChargeMigrationTest` e asserções no `PaymentPixChargesTest`.
- Gravação do resultado que lança → `INTERNAL_ERROR` temporária com a marca, sem segundo `PUT`. Teste no `PaymentRequestSenderTest` ou num teste novo.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 2: Webhook: realm, segredo e endpoint

**Objetivo:** implementar D5 e a parte de `PaymentConfirmations`/`PixChargeChecks.check` que o webhook usa (D4 sem o job).

**Áreas tocadas:**
- novos `payments/application/PixChargeChecks.kt`, `payments/infrastructure/PixWebhookRealm.kt`, `payments/web/PixWebhookController.kt`;
- `payments/application/PaymentConfirmations.kt` (limites do `succeededAt`, `DUPLICATE_END_TO_END_ID`), `payments/domain/ConfirmationDiscrepancy.kt`;
- `payments/domain/PaymentProviderSettings.kt`, `payments/application/PaymentProviderSettingsService.kt`, `payments/web/PaymentProviderSettingsController.kt` (segredo do webhook);
- `payments/application/PaymentsAudit.kt`;
- migração nova `payments/V2026_11_23_1200__add_webhook_secret.sql` (colunas em `provider_settings` e o `kind` novo no `CHECK` de `confirmation_discrepancy`);
- `src/test/kotlin/com/zeny/hotel/shared/web/ApiSecurityTest.kt` (o realm novo na lista esperada);
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração e o contrato.

**Depende de:** Task 1.

**Interfaces:**
- Consome: `PaymentConfirmations.confirm`, `ProviderObservations.fromCharge`, `PaymentProviders.pixCharges(code)`, `PixChargeStore`.
- Produz: `PixChargeChecks.check(intentId: PaymentIntentId): PixCheckOutcome` (`Confirmed`, `AlreadyConfirmed`, `Expired`, `StillPending`, `Discrepancy`, `QueryFailed`, `NotApplicable`); `PixWebhookRealm`.

**Critérios de aceite:**
- Webhook com o segredo certo → consulta e confirma a intenção uma única vez, com um `PaymentSucceeded`; repetido → nenhum evento novo. Teste: `PixWebhookTest` (`@IntegrationTest`, MockMvc com `Authorization: Bearer`, WireMock).
- Sem `Authorization`, segredo errado, segredo anterior à troca → `401`; segredo do provedor A no caminho do B → `403`; em todos, nenhuma requisição no WireMock e nenhuma trilha. Corpo malformado, 51 itens ou txid fora do padrão → `400` sem eco; txid desconhecido → `204` sem consulta. Teste: `PixWebhookAttackTest`.
- O realm consta no `ApiSecurityTest` e nenhuma rota pública ou de usuário casa com o prefixo; o esquema `paymentsWebhookToken` no contrato.
- Segredo: `201` com o valor uma vez, `If-Match` exigido, sem `payments.settings.manage` → `403`; banco guarda só o hash; `GET` mostra só `webhookSecretSet`; `clear-credentials` o apaga; trilha sem o segredo. Teste no `PaymentProviderSettingsApiTest` ou num teste novo.
- `succeededAt` fora de `[createdAt, now]` limitado; o mesmo `endToEndId` em outra intenção → `DUPLICATE_END_TO_END_ID` sem confirmar. Teste no `PaymentConfirmationsTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.iam.*' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Polling, expiração, `retry`/`dismiss` pela API e documentação

**Objetivo:** implementar D4 (expiração e seleção), D6 e D7, a §12.2/§13 e o teste concorrente webhook × polling.

**Áreas tocadas:**
- novo `payments/infrastructure/PixChecksJob.kt`; `payments/application/PixChargeChecks.kt` (`checkDue()`), `payments/application/PaymentIntentService.kt` (`expire` auditado), `payments/infrastructure/PaymentsProperties.kt` (`pix.*`), `application.yaml`;
- novo `payments/web/PaymentProviderRequestsController.kt`; `payments/application/PaymentRequests.kt` (lista paginada);
- `docs/ARCHITECTURE.md` §12.2 (webhook, polling, expiração) e §13 (job);
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 7 arquivos de produção, mais o documento e o contrato.

**Depende de:** Task 2.

**Interfaces:**
- Consome: `PixChargeChecks.check`, `PaymentRequests.retry/dismiss`, `PaymentProviderRequestStore`.
- Produz: `PixChargeChecks.checkDue(): PixCheckRun`; `PixChecksJob.run()` com `LOCK_NAME = "payments-pix-checks"`.

**Critérios de aceite:**
- Polling ligado e webhook sem segredo: o job confirma a cobrança paga no `FAKE_PSP`; polling desligado: só as vencidas são verificadas. Teste: `PixChecksJobTest` (`@IntegrationTest`, relógio controlado).
- Webhook e `checkDue()` simultâneos na mesma cobrança paga (barreira) → um `PaymentSucceeded`, nenhum erro. Teste: `PixConfirmationConcurrencyTest`.
- Vencida: `ACTIVE` depois de `expiresAt` → `EXPIRED` auditado; pago antes de vencer e notado depois → confirma; pago depois de `EXPIRED` → divergência `PAID_AFTER_EXPIRY`, sem evento. Teste: `PixExpirationTest`.
- `GET`/`retry`/`dismiss` dos pedidos: `payments.integration.manage` (`403` sem ela), `404`/`409` com `code` estável, auditados, sem referência nem id remoto na resposta. Teste: `PaymentProviderRequestsApiTest`.
- ARCHITECTURE §12.2 e §13 escritas; contrato regenerado sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

## Notas para as próximas etapas

- **E15:** `POST` de recebimento na conta chama `startPixCharge` na transação do `billing` e `sendPixCharge` depois que ela retorna; a leitura HTTP da cobrança é do `billing` (com a permissão dele); a confirmação e a falha de devolução já em estado final viram divergência; a verificação do estado da devolução no provedor é dela.
- **E06 / M8 E08:** seguem o padrão do webhook (realm por integração, segredo do servidor em hash, corpo só como aviso, confirmação pela consulta).
- **E09:** o PSP real pode exigir outro esquema de autenticação do webhook (mTLS, assinatura): autenticador próprio no adaptador, sem mudar a regra de confirmar pela consulta.
