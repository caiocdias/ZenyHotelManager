# E02 do M7 — Pix no provedor: cobrança, confirmação e expiração: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** cobrar por Pix no provedor a partir de uma intenção de qualquer alvo (copia-e-cola, que o cliente desenha como QR Code), confirmar o pagamento automaticamente por webhook ou por consulta periódica, expirar as cobranças vencidas e expor `retry`/`dismiss` dos pedidos ao provedor, tudo no `payments`. O recebimento na conta, o turno (H4) e a devolução com aprovação são da E15 (H10).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E02", H3 (webhook como gatilho autenticado e confirmação pela consulta), H10, "Restrições e invariantes" e os handoffs da E01 e da E14 (notas para a E02). SPEC §5.11 (RF-PAG-01, 02, 06), §8.2.8 e §8.3; RNF-02 (servidor sem portas abertas: o polling é o modo de produção sem webhook). ARCHITECTURE §3.1, §7, §8.1 (credencial de serviço), §8.3, §12 e §12.2, §13, §16. Brain: `ZenyHotelManager - Segurança, autenticação e autorização` (realms de serviço), `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo printing` (realm do agente) e as capturas pendentes `… m7-pagamentos-fiscal E01` e `… E14`. Código-modelo: `printing/infrastructure/PrintAgentRealm.kt` e `PrintAgent.hashOf`, `shared/web/ServiceCredentialSecurity.kt`, `fnrh/web/FnrhSubmissionsController.kt` (`retry`/`dismiss`/lista), `fnrh/infrastructure/FnrhSubmissionJob.kt`; no `payments`: `PaymentConfirmations`, `ProviderObservations.fromCharge`, `PaymentRequests`, `PaymentRequestSender`, `PaymentRequestRecorder`, `ProviderRequestHandlers`, `PaymentProviderSettingsService`, `PaymentIntentFixtures` (criação da intenção integrada pelo domínio).

**Architecture:** tudo no `payments`; nenhuma aresta nova (`shared`, `notifications`).
- `PaymentPixCharges.start` cria a intenção integrada **pelo domínio** (`PaymentIntent.start` + `markPending(txid)` com o `PaymentIntentStore`, sem passar por `PaymentProviders.of`, que só conhece o `MANUAL`), grava a cadência de verificação e enfileira `CREATE_PIX_CHARGE`, tudo na transação de quem chama; `PaymentPixCharges.send` (fora de transação) envia e devolve a cobrança. O `PaymentIntentService` (implementação da `PaymentsApi`) delega ao `PaymentPixCharges`, sem dependência de volta.
- O handler de `CREATE_PIX_CHARGE` devolve o copia-e-cola, gravado em `payments.pix_charge` pelo recorder na transação do `SENT`.
- Confirmação: uma função única `PixChargeChecks.check(intentId)` consulta o provedor e aplica `PaymentConfirmations.confirm` ou `expire`. O webhook, o polling e a expiração usam só ela (H3: o corpo do webhook nunca confirma).
- Webhook **assíncrono**: autentica, marca "verificar já" nas cobranças `PENDING` dos txids recebidos, responde `204` e despacha as verificações para um executor limitado; o que não couber fica para o job.
- Job `payments-pix-checks` (ShedLock) com cadência por cobrança.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Security 7, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, WireMock e Testcontainers nos testes.

**Riscos:**
- **autenticação ou autorização:** endpoint chamado por terceiro numa cadeia de credencial de serviço; geração do segredo; `retry`/`dismiss` e lista (Tasks 2 e 3).
- **dado pessoal ou segredo:** segredo do webhook só em hash e devolvido uma vez; copia-e-cola e corpo do provedor fora do log e da trilha (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** corpo do webhook (só txids, tamanho limitado, entrada estrita) e respostas da consulta (Tasks 2 e 3).
- **concorrência:** webhook e polling simultâneos na mesma cobrança; envio direto × job da E14; confirmação × expiração; expiração × envio de pedido nunca enviado (Tasks 1, 2 e 3).
- **cálculo de valor monetário:** valor da cobrança igual ao da intenção; divergência de valor vira linha de divergência (Tasks 1 e 3).
- **migração ou escrita destrutiva de dados:** tabelas novas `payments.pix_charge` e `payments.pix_charge_check`, colunas novas em `payments.provider_settings`, índice único parcial em `payment_intent.end_to_end_id` sobre dados existentes (Tasks 1, 2 e 3).

## Global Constraints

- H3: o webhook é só gatilho autenticado; o pagamento só é confirmado depois da consulta ao provedor pela porta, pelo mesmo caminho do polling. Sem segredo válido, `401`; nada é consultado nem gravado.
- Segredo do webhook: gerado pelo servidor (32 bytes aleatórios, URL-safe, prefixo `zpw_`), devolvido uma única vez na geração (`201`, `Cache-Control: no-store`, **sem** `@Idempotent`, porque a resposta guardada traria o segredo em claro, precedente do `zpa_` na §8.1), guardado só como SHA-256 hex (único), nunca em log, trilha, exceção ou resposta posterior (só `webhookSecretSet`). Trocar gera outro, com `webhook_credential_id` novo, e invalida o anterior; `clear-credentials` também o apaga. Trocar de ambiente não invalida o segredo (inócuo: o webhook só dispara a consulta no ambiente vigente).
- Cadeia do realm (§8.1): `Authorization: Bearer`, prefixo exclusivo `/api/v1/payments/webhooks/`; o `ApiSecurityTest` cobre o realm novo e nenhuma rota pública ou de usuário casa com o prefixo. O principal carrega o `webhook_credential_id` (UUID); a `application` o resolve para o código do provedor e compara com o `{code}` do caminho (diferente → `403`, sem efeito).
- Corpo do webhook: entrada estrita (§7), só `pix[].txid` no padrão `[a-zA-Z0-9]{26,35}`, no máximo 50 itens (`400` acima); o corpo nunca vai a log nem trilha; o tamanho do corpo é limitado pelo proxy (§ do compose) e pela aplicação (`413` acima de 16 KiB). Txids repetidos contam uma vez; txid desconhecido, de cobrança `SUCCEEDED`/`FAILED`, ou de cobrança `EXPIRED` fora da janela tardia (D5) não gera consulta; a resposta é sempre `204` quando autenticado e o corpo é válido (não revela existência).
- Toda chamada ao provedor fora de transação do banco; `PaymentPixCharges.send` e `PixChargeChecks.check` recusam transação ativa. Quem chama `start` numa transação chama `send` depois que ela retorna (nunca num `afterCommit`).
- Idempotência: confirmação pelo `endToEndId` (E01, D2); webhook e polling simultâneos geram um `PaymentSucceeded`. Expirar só com prova: consulta que diz não pago e vencido além da margem (`zeny.payments.pix.expiry-grace`, padrão `PT2M`), ou pedido nunca enviado (sem `SENT` e sem marca). Pagamento observado numa intenção já `EXPIRED` vira divergência (`PAID_AFTER_EXPIRY`, E01); pago enquanto ainda `PENDING` confirma.
- Copia-e-cola: até 512 caracteres ASCII imprimíveis, validado no tipo da porta (fora disso a resposta é `UNKNOWN_OUTCOME`) e por `CHECK`; gravado com o `SENT`; nunca em log, trilha ou `toString`.
- Sem `PaymentSucceeded` com alvo do `billing` nesta etapa (H10): os testes usam alvo próprio de teste (o `PaymentSucceededListener` filtra `targetType`).
- Contrato: `x-extensible-enum` para enum de resposta que cresce; `pattern` ECMA-262; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `check-api-breaking.sh` sem `ERR`.
- Auditoria: escrita `@Transactional` pública com `@Audited` (inclusive ação de sistema); retrato sem segredo, sem copia-e-cola, sem referência do provedor.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_23_1000`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Webhook e polling ao mesmo tempo na mesma cobrança:** um `PaymentSucceeded`, nenhum `500`. Teste concorrente na Task 3.
2. **Webhook forjado ou de outro provedor:** sem segredo, segredo anterior à troca, segredo do provedor A no caminho do B → `401`/`403`, nenhuma consulta no WireMock e nenhuma trilha. Task 2.
3. **Corpo hostil no webhook:** JSON malformado, 51 txids, txid fora do padrão, corpo acima do limite → `400`/`413` sem eco; txid desconhecido ou de cobrança já paga → `204` sem consulta. Task 2.
4. **Cobrança vencida em todos os estados do pedido:** `SENT` (consulta antes de expirar), nunca enviado (expira sem consulta), marcado sem `SENT` (consulta; `NOT_FOUND` prova inexistência), `FAILED`/`DISMISSED`. Task 3.
5. **Envio de cobrança ou devolução cuja linha local já não está `PENDING`/`REQUESTED`:** nenhuma cobrança viva nem devolução no PSP (`REQUEST_INVALID` sem chamada). Task 1.

## Decisões do plano

- **D1 — iniciar e enviar a cobrança** (`payments/application/PaymentPixCharges.kt`):
  - `start(request: PixChargeRequest(purpose, target, amount, expiresIn)): PixChargeView` — `@Transactional` + `@Audited(payments.pix-charge.start)`: exige provedor Pix selecionado (`PaymentProviders.pix()`) **com conexão** (`PaymentProviderConnectionSource.current`), senão `422 PAYMENT_PIX_NOT_CONFIGURED`; `expiresIn` entre 1 min e 7 dias (`400 PAYMENT_INTENT_INVALID`); cria a intenção pelo domínio (`PaymentIntent.start` com o código do provedor e `expiresAt = now + expiresIn`, depois `markPending(PaymentIdentifiers.newServerReference())`) com o `PaymentIntentStore`; grava a linha de cadência (D6) e chama `PaymentRequests.enqueueCharge`. Devolve a cobrança `PENDING` sem copia-e-cola.
  - `send(intentId): PixChargeView` — fora de transação: `PaymentRequestSender.send(requestId)` e relê.
  - `PaymentsApi` ganha `startPixCharge(PixChargeRequest)`, `sendPixCharge(intentId)` e `pixCharge(intentId): PixChargeView?` (sem conferir permissão, como o resto da `PaymentsApi`; o `billing` confere na E15); o `PaymentIntentService` delega ao `PaymentPixCharges`.
  - `PixChargeView`: `intentId`, `txid`, `amount`, `expiresAt`, `copyAndPaste?`, `status` (`PENDING`, `SUCCEEDED`, `FAILED`, `EXPIRED`), `requestStatus`.
- **D2 — `payments.pix_charge`** (intent_id PK/FK, copy_and_paste, created_at): *append-only* (`REVOKE UPDATE, DELETE, TRUNCATE` e `AppendOnlyTables`), gravada pelo `PaymentRequestRecorder.sent` quando o resultado traz copia-e-cola. `ProviderWriteResult(remoteRef, copyAndPaste: String? = null)` com `toString` sem o copia-e-cola; o handler de `CREATE_PIX_CHARGE` o preenche da resposta e do `Found`. `PixChargeStatus.copyAndPaste` validado na porta (ASCII imprimível, ≤ 512).
- **D3 — verificações no envio** (notas da E01 e da E14): no caminho de escrita (sem marca prévia ou depois de `NotFound` + `renewForResend`), `CREATE_PIX_CHARGE` exige intenção `PENDING` e `REFUND` exige devolução `REQUESTED`; senão `REQUEST_INVALID` sem chamada. Quando a gravação do resultado lança, o sender chama `recorder.failed(INTERNAL_ERROR, temporary = true, keepMark = true)` em transação própria, gastando uma tentativa (o pedido chega a `FAILED` e alerta na 8ª em vez de consultar para sempre); se essa também lançar, só log.
- **D4 — verificação pela consulta** (`payments/application/PixChargeChecks.kt`):
  - `check(intentId): PixCheckOutcome` (`Confirmed`, `AlreadyConfirmed`, `Expired`, `StillPending`, `Discrepancy`, `QueryFailed`, `NotApplicable`) — fora de transação. Intenção `PENDING` (ou `EXPIRED`, para registrar divergência; nunca `SUCCEEDED`):
    - intenção `EXPIRED` com aviso tardio: consulta; paga → divergência `PAID_AFTER_EXPIRY` (E01); senão nada;
    - pedido `SENT`: consulta `pixCharges(intent.provider).charge(txid)`; `fromCharge` → `confirm`; `StillPending` e `now ≥ expiresAt + expiry-grace` → `expire`;
    - pedido marcado sem `SENT` e vencido além da margem: consulta pelo txid; `NOT_FOUND` prova inexistência → `expire`; achou paga → `confirm`; achou `ACTIVE` → `expire`, como no ramo `SENT`; falha → espera;
    - pedido sem marca e nunca `SENT` (inclui `PENDING` sem conexão, `FAILED` local, `DISMISSED`) e vencido: `expire` sem consulta, numa transação que trava a linha do pedido e confere `in_flight = false` (o sender que tomar depois cai no `REQUEST_INVALID` da D3).
  - `expire` pelo `PaymentIntentService.expire(intentId)` (`@Audited payments.payment-intent.expire`, condicionado a ainda `PENDING`, com `SELECT … FOR UPDATE`).
  - Falha da consulta → log com a falha (sem corpo) e a cadência segue; nada gravado na intenção.
  - Na Task 2 a variante `Expired` ainda não acontece (o `check` só confirma); a expiração entra na Task 3.
- **D5 — webhook** (`payments/infrastructure/PixWebhookRealm.kt` e `payments/web/PixWebhookController.kt`):
  - realm `payments-webhook`, `pathPrefix = "/api/v1/payments/webhooks/"`, `openApiScheme = "paymentsWebhookToken"`; `authenticate(token)` só com o prefixo `zpw_`, procura `provider_settings.webhook_secret_hash = sha256(token)` (índice único) e devolve `ServicePrincipal(name, webhookCredentialId, generation)`.
  - `POST /api/v1/payments/webhooks/{code}/pix` com `{"pix":[{"txid":"…"}]}` → `PixWebhooks.receive` (orquestrador sem transação) resolve o principal para o código e compara com `{code}`; deduplica os txids; numa transação própria, marca `requested_at = now` e `next_check_at = now` nas linhas de cadência das intenções do provedor com esses txids que estão `PENDING`, ou `EXPIRED` há no máximo `zeny.payments.pix.late-notice-window` (padrão `P1D`) e sem divergência `PAID_AFTER_EXPIRY` gravada (aviso tardio: vira divergência, nunca é descartado, risco do roadmap); `SUCCEEDED`/`FAILED` ficam fora. Depois que essa transação retorna (nunca numa sincronização `afterCommit`), despacha `check(intentId)` de cada uma para o executor `paymentsPixChecksExecutor` (2 threads, fila 50, descarta o excedente com log; o job o atende); responde `204`. Nos testes, o executor é síncrono.
  - O executor segue a convenção da §13 (`EndOfDayExecutionConfiguration`, `SchedulingConfiguration`): bean com `defaultCandidate = false` e injeção por qualificador, para não tirar o `applicationTaskExecutor` dos ouvintes do Modulith.
  - Geração: `POST /api/v1/payment-providers/{code}/settings/webhook-secret` com `If-Match` (`payments.settings.manage`, `@Audited payments.provider-settings.webhook-secret`), `201` com `{secret}` e o `ETag` novo; colunas novas em `provider_settings`: `webhook_secret_hash` (única), `webhook_credential_id` (UUID, novo a cada geração), `webhook_secret_generation`; `GET` da configuração ganha `webhookSecretSet`.
- **D6 — cadência e job** (`payments.pix_charge_check`: intent_id PK, `next_check_at`, `checks`, `requested_at` nulo; mutável, sem dado do provedor):
  - criada no `start` com `next_check_at = now + 30 s`; depois de cada `check`, `checks + 1`, `next_check_at = now + max(30 s, min(idade/10, 30 min))` e `requested_at` limpo **só se** for anterior ao início dessa verificação (um aviso que chegou durante ela continua pendente); a seleção ignora intenção que não está `PENDING`, salvo `EXPIRED` com `requested_at` (aviso tardio).
  - job `payments-pix-checks` (`@SchedulerLock(lockAtMostFor = "PT30M")`, `zeny.payments.pix.checks.interval` `PT1M`, `initial-delay` `PT1M`, `batch-size` 50), por `next_check_at`: com `zeny.payments.pix.polling-enabled = true` (padrão), as devidas; com `false`, só as com `requested_at` e as vencidas. Isolado por intenção (uma falha não para o lote).
- **D7 — pedidos pela API** (`payments/web/PaymentProviderRequestsController.kt`): `GET /api/v1/payment-provider-requests` (cursor, filtro `status`), `POST /api/v1/payment-provider-requests/{id}/retry` e `/dismiss`, todos com `payments.integration.manage`, como o `FnrhSubmissionsController`; resposta sem referência nem id remoto; `404 PAYMENT_REQUEST_NOT_FOUND`, `409 PAYMENT_REQUEST_INVALID_TRANSITION`.
- **D8 — confirmação endurecida** (notas da E01): `succeededAt` = `paidAt` limitado a `[createdAt, now]`; o mesmo `endToEndId` já usado por outra intenção vira divergência `DUPLICATE_END_TO_END_ID` (kind novo no `CHECK`), com índice único parcial em `payment_intent.end_to_end_id` (não nulo) como rede contra a corrida entre duas intenções.
- **D9 — documentação:** ARCHITECTURE §8.1 (o `paymentsWebhookToken`: `zpw_`, SHA-256, `webhook_credential_id`, troca, `clear-credentials`, sem `@Idempotent`, `no-store`), §12 (regra geral do webhook de entrada: realm por integração, segredo do servidor em hash, corpo só como aviso, confirmação pela consulta, assíncrono com fallback pelo job; alternativas descartadas: corpo assinado confiável e mTLS no proxy (H3), consulta síncrona sem limite), §12.2 (polling, cadência, expiração com prova) e §13 (job).

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus). Neste lote o usuário delegou ao orquestrador a revisão humana da E02; esta revisão julgou explicitamente o padrão do webhook, que a E06 e a M8 E08 repetem.
- **Rodada 0:** bloqueado, 8 Importantes:
  - a intenção não podia ser criada pelo `PaymentIntentService` (só conhece o `MANUAL`) e haveria ciclo de beans;
  - o principal do webhook não tinha UUID;
  - o webhook síncrono com até 50 consultas ao PSP (amplificação e prazo do PSP);
  - intenção cujo pedido nunca chega a `SENT` não vencia;
  - polling sem cadência por cobrança;
  - a verificação da devolução `REQUESTED` sem critério, e um teste do testador afirmando o contrário;
  - Task 2 subdimensionada e áreas incompletas;
  - o padrão do webhook fora da ARCHITECTURE.
  Mais 12 Menores. Corrigidos: criação pelo domínio, `webhook_credential_id`, webhook assíncrono com fallback pelo job, expiração com prova em todos os estados do pedido, `payments.pix_charge_check`, inversão do teste pelo testador, rebalanço e D9.
- **Rodada 1:** bloqueado por 1 Importante novo (o webhook descartava o aviso de cobrança `EXPIRED`, contra o risco do roadmap) e 5 Menores; corrigidos (janela `late-notice-window`, `requested_at`, executor qualificado, ramo marcado sem `SENT`, despacho fora de `afterCommit`).
- **Rodada 2:** aprovado com notas; 1 Menor incorporado: a busca do `endToEndId` em outra intenção fica no `PaymentIntentStore`, que a E03 também usa.
- **Notas:** sem ADRs no projeto; não verificado: como a aplicação produz o `413` e se o proxy do compose já limita o corpo (a Task 2 decide e registra); métricas de webhook adiadas para a E12.

---

### Task 1: Cobrança Pix: iniciar, enviar, guardar o copia-e-cola e verificar o envio

**Objetivo:** implementar D1, D2 e D3, e as tabelas `pix_charge` e `pix_charge_check` (a cadência é gravada aqui; quem a usa são as Tasks 2 e 3).

**Áreas tocadas:**
- novo `payments/application/PaymentPixCharges.kt` (`start`, `send`, `pixCharge`, `PixChargeRequest`, `PixChargeView`);
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação);
- `payments/application/PaymentRequestRecorder.kt` (`ProviderWriteResult.copyAndPaste`, gravação da `pix_charge`), `payments/application/ProviderRequestHandlers.kt` (copia-e-cola; D3), `payments/application/PaymentRequestSender.kt` (D3: gravação que lança), `payments/application/PaymentProviders.kt` (validação do copia-e-cola no `PixChargeStatus`);
- novo `payments/infrastructure/PixChargePersistence.kt` (as duas tabelas); `payments/infrastructure/PaymentsPersistence.kt` (`AppendOnlyTables`);
- `payments/application/PaymentsAudit.kt` (inclui já o código `payments.payment-intent.expire`, usado na Task 3), `payments/PaymentsErrorCodes.kt`;
- migração nova `payments/V2026_11_23_1100__create_pix_charges.sql`;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração.

**Depende de:** nenhuma. Antes dela, o testador inverte o teste `PaymentRequestSendGapsTest` "a refund already failed locally while its request is still pending is still sent to the provider" para afirmar `REQUEST_INVALID` sem `PUT` (fica vermelho até esta fatia).

**Interfaces:**
- Consome: `PaymentRequests.enqueueCharge`, `PaymentRequestSender.send`, `PaymentProviders.pix()`, `PaymentProviderConnectionSource.current`, `PaymentIdentifiers.newServerReference`, `PaymentIntentStore`.
- Produz: `PaymentsApi.startPixCharge(request: PixChargeRequest): PixChargeView`, `sendPixCharge(intentId: PaymentIntentId): PixChargeView`, `pixCharge(intentId: PaymentIntentId): PixChargeView?`; `ProviderWriteResult(remoteRef: String, copyAndPaste: String? = null)`; `PixChargeStore` (`find`, `checkOf`, `saveCheck`).

**Critérios de aceite:**
- `start` + `send` pelo `FAKE_PSP` (WireMock) devolvem txid, copia-e-cola e vencimento; a intenção tem `providerReference` = txid e `expiresAt`; a linha de cadência nasce com `next_check_at = now + 30 s`; provedor Pix não selecionado ou sem conexão → `422 PAYMENT_PIX_NOT_CONFIGURED`; `expiresIn` fora de 1 min..7 dias → `400`. Teste: `PaymentPixChargesTest` (`@IntegrationTest`).
- Intenção já `EXPIRED` ou `FAILED` antes do envio → `REQUEST_INVALID` sem `PUT`; devolução já `FAILED` com o pedido `PENDING` → `REQUEST_INVALID` sem `PUT` (o teste invertido do testador fica verde). Teste no `PaymentPixChargesTest` e o `PaymentRequestSendGapsTest`.
- Conciliação depois de timeout grava o copia-e-cola encontrado na consulta; copia-e-cola fora do padrão na resposta → `UNKNOWN_OUTCOME`. Teste no `PaymentPixChargesTest`.
- `payments.pix_charge` *append-only* pelo dono e pelo papel da aplicação; `CHECK` do copia-e-cola; nada do copia-e-cola no log, na trilha nem em `toString`. Teste: `PixChargeMigrationTest` e asserções no `PaymentPixChargesTest`.
- Gravação do resultado que lança → `INTERNAL_ERROR` temporária com a marca e uma tentativa gasta, sem segundo `PUT`. Teste num teste novo do sender.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 2: Webhook: realm, segredo, endpoint assíncrono e verificação que confirma

**Objetivo:** implementar D5 e o `PixChargeChecks.check` que confirma (D4 sem a expiração).

**Áreas tocadas:**
- novos `payments/application/PixChargeChecks.kt` (`check`), `payments/application/PixWebhooks.kt` (resolução do principal, marcação e despacho), `payments/infrastructure/PixWebhookRealm.kt`, `payments/web/PixWebhookController.kt`;
- `payments/domain/PaymentProviderSettings.kt`, `payments/application/PaymentProviderSettingsService.kt`, `payments/web/PaymentProviderSettingsController.kt`, `payments/infrastructure/PaymentProviderSettingsPersistence.kt` (segredo do webhook e busca pelo hash);
- `payments/infrastructure/PixChargePersistence.kt` (marcação `requested_at`), `payments/infrastructure/PaymentsProperties.kt` (executor e `late-notice-window`), `payments/application/PaymentsAudit.kt`;
- migração nova `payments/V2026_11_23_1200__add_webhook_secret.sql`;
- `src/test/kotlin/com/zeny/hotel/shared/web/ApiSecurityTest.kt` (o realm novo);
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o contrato.

**Depende de:** Task 1.

**Interfaces:**
- Consome: `PaymentConfirmations.confirm`, `ProviderObservations.fromCharge`, `PaymentProviders.pixCharges(code)`, `PixChargeStore`.
- Produz: `PixChargeChecks.check(intentId: PaymentIntentId): PixCheckOutcome`; `PixWebhookRealm`; `PixWebhooks.receive(principal, code, txids)`.

**Critérios de aceite:**
- Webhook com o segredo certo → `204`, e a verificação (executor síncrono no teste) confirma a intenção uma única vez, com um `PaymentSucceeded`; repetido → nenhum evento novo e nenhuma consulta (a intenção já não está `PENDING`); txids repetidos no corpo → uma consulta. Teste: `PixWebhookTest` (`@IntegrationTest`, MockMvc com `Authorization: Bearer`, WireMock).
- Sem `Authorization`, segredo errado, segredo anterior à troca → `401`; segredo do provedor A no caminho do B → `403`; em todos, nenhuma requisição no WireMock e nenhuma trilha. Corpo malformado, 51 itens, txid fora do padrão → `400` sem eco; acima de 16 KiB → `413`; txid desconhecido → `204` sem consulta. Teste: `PixWebhookAttackTest`.
- O realm consta no `ApiSecurityTest` e nenhuma rota pública ou de usuário casa com o prefixo; o esquema `paymentsWebhookToken` no contrato.
- Segredo: `201` com o valor uma vez, `Cache-Control: no-store`, `ETag` novo, `If-Match` exigido, sem `payments.settings.manage` → `403`; banco guarda só o hash (único); `GET` mostra só `webhookSecretSet`; `clear-credentials` o apaga; trilha sem o segredo. Teste: `PixWebhookSecretApiTest`.
- Executor cheio → o excedente fica com `requested_at` e o job o atende (teste de unidade do despacho); aviso que chega durante uma verificação não é perdido (teste); o executor é qualificado e o `applicationTaskExecutor` continua o padrão (o `endofday.*` entra na verificação).
- Aviso de cobrança `EXPIRED` dentro da janela e paga no provedor → `PAID_AFTER_EXPIRY` gravada, sem evento; fora da janela ou já com a divergência → `204` sem consulta. Teste no `PixWebhookTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.iam.*' --tests 'com.zeny.hotel.endofday.EndOfDayEngineTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Polling com cadência, expiração com prova, confirmação endurecida, `retry`/`dismiss` pela API e documentação

**Objetivo:** implementar D4 (expiração), D6 (job), D7, D8 e D9, e o teste concorrente webhook × polling.

**Áreas tocadas:**
- novo `payments/infrastructure/PixChecksJob.kt`; `payments/application/PixChargeChecks.kt` (`checkDue()`, expiração), `payments/application/PaymentIntentService.kt` (`expire` auditado), `payments/infrastructure/PixChargePersistence.kt` (seleção por cadência), `payments/infrastructure/PaymentsProperties.kt` (`pix.*`), `application.yaml`;
- `payments/application/PaymentConfirmations.kt`, `payments/domain/ConfirmationDiscrepancy.kt` (D8); a busca "o mesmo `endToEndId` em outra intenção" fica no `PaymentIntentStore` (`payments/infrastructure/PaymentsPersistence.kt`), porque a E03 também confirma por ela;
- novo `payments/web/PaymentProviderRequestsController.kt`; `payments/application/PaymentRequests.kt` e `payments/infrastructure/PaymentProviderRequestPersistence.kt` (lista paginada);
- migração nova `payments/V2026_11_23_1300__harden_pix_confirmation.sql` (`kind` novo e índice único parcial do `end_to_end_id`);
- `docs/ARCHITECTURE.md` §8.1, §12, §12.2 e §13;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração, o documento e o contrato.

**Depende de:** Task 2.

**Interfaces:**
- Consome: `PixChargeChecks.check`, `PaymentRequests.retry/dismiss`, `PaymentProviderRequestStore`, `PixChargeStore`.
- Produz: `PixChargeChecks.checkDue(): PixCheckRun`; `PixChecksJob.run()` com `LOCK_NAME = "payments-pix-checks"`.

**Critérios de aceite:**
- Polling ligado e webhook sem segredo: o job confirma a cobrança paga no `FAKE_PSP`; polling desligado: só as `requested` e as vencidas; mais cobranças devidas que o lote → as mais atrasadas primeiro e nenhuma fica sem vez (cadência). Teste: `PixChecksJobTest` (`@IntegrationTest`, relógio controlado).
- Webhook e `checkDue()` simultâneos na mesma cobrança paga (barreira) → um `PaymentSucceeded`, nenhum erro. Teste: `PixConfirmationConcurrencyTest`.
- Vencida: `SENT` e `ACTIVE` além da margem → `EXPIRED` auditado; paga enquanto `PENDING` e notada depois do vencimento → confirma; paga depois de `EXPIRED` → `PAID_AFTER_EXPIRY`, sem evento; pedido nunca enviado (sem conexão, `FAILED` local, `DISMISSED`) → `EXPIRED` sem consulta, e o envio posterior cai em `REQUEST_INVALID`; marcado sem `SENT` → consulta, `404` expira. Teste: `PixExpirationTest`.
- `succeededAt` limitado a `[createdAt, now]`; o mesmo `endToEndId` em outra intenção → `DUPLICATE_END_TO_END_ID` sem confirmar; o índice único parcial aplica sobre as linhas existentes. Teste no `PaymentConfirmationsTest` e no `PaymentsMigrationTest`.
- `GET`/`retry`/`dismiss` dos pedidos: `payments.integration.manage` (`403` sem ela), `404`/`409` com `code` estável, auditados, sem referência nem id remoto na resposta. Teste: `PaymentProviderRequestsApiTest`.
- ARCHITECTURE §8.1, §12, §12.2 e §13 escritas (D9); contrato regenerado sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

## Notas para as próximas etapas

- **E15:** o `POST` de recebimento na conta chama `startPixCharge` na transação do `billing` e `sendPixCharge` depois que ela retorna; a leitura HTTP da cobrança é do `billing` (com a permissão dele) e só mostra o QR com a cobrança `PENDING` (numa janela pequena o `send` pode devolver copia-e-cola de intenção já `EXPIRED`); não há evento de vencimento (lê `pixCharge().status`); a confirmação e a falha de devolução já em estado final viram divergência; a verificação da devolução no provedor é dela.
- **E06 / M8 E08:** seguem o padrão do webhook da §12 (realm por integração, segredo do servidor em hash, corpo só como aviso, confirmação pela consulta, assíncrono com fallback pelo job).
- **E09:** o PSP real pode exigir outro esquema de autenticação do webhook (mTLS, assinatura): isso mexe na cadeia do `shared` (hoje só `Bearer`), não só no adaptador; a regra de confirmar pela consulta não muda.
- Adiado: métricas de webhooks recebidos e de verificações (§16), a conferir na E12.
