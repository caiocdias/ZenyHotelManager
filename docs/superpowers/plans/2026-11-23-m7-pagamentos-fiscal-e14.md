# E14 do M7 — Envio de pedidos ao provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** toda escrita no provedor de pagamentos (criar cobrança Pix, devolver; iniciar operação de terminal fica para a E03) vira um pedido idempotente em `payments.provider_request`, enviado fora de transação pelo job `payments-requests-send` ou logo depois do commit, com tomada atômica, retry com backoff limitado, resultado incerto conciliado pela consulta antes de repetir, falha parada e visível com `retry`/`dismiss` de domínio e alerta `notifications.integration-failure` (ARCHITECTURE §12).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E14", H2, H9, "Restrições e invariantes" e o handoff da E01. Plano da E01 (`docs/superpowers/plans/2026-11-21-m7-pagamentos-fiscal-e01.md`): D4 e D5, que passaram pela revisão de arquitetura com o conteúdo desta etapa, e a nota 5 da revisão ("a revisão da E14 confere a tomada atômica, o `reconciling_until` e o teste concorrente"). ARCHITECTURE §3.1 (`payments` → `shared`, `notifications`), §7, §12, §13 e §16. Brain: `ZenyHotelManager - Módulo fnrh` ("Envio assíncrono"), `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo notifications`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (seção do `payments`). Código-modelo: `FnrhSubmission` (`recordFailure`, `retry`, `dismiss`), `FnrhRetryPolicy`, `FnrhSubmissionSender`, `FnrhSubmissionRecorder` (alerta depois do commit), `FnrhSubmissionJob`/`FnrhSubmissionConfiguration`, `FnrhSubmissionPersistence`, `FnrhSubmissionsService` (`retry`/`dismiss` com permissão).

**Architecture:** tudo no `payments` (H2: o `fnrh` é referência e não é tocado; a política de retry é copiada, regra de três decidida na E06).
- `PaymentProviderRequest` (domínio) guarda operação, provedor, intenção, devolução opcional, a referência idempotente que o servidor escolhe e repete, situação, tentativas, próxima tentativa, marca de escrita em curso (`in_flight`), prazo de conciliação (`reconciling_until`), id remoto e código da última falha.
- Quem enfileira é o `application` (`PaymentRequests.enqueue`), na transação de quem cria a intenção ou a devolução (E02 é o primeiro chamador real).
- `PaymentRequestSender` (`send(id)` e `sendDue()`) recusa rodar dentro de transação, toma o pedido por compare-and-set em transação própria, chama o provedor pela porta da E01 por um `ProviderRequestHandler` por operação e grava o resultado em transação própria. A marca já presente leva à conciliação pela consulta, também tomada por compare-and-set com prazo.
- Falha permanente ou 8ª falha temporária → `FAILED` e alerta depois do commit, em transação própria, a quem tem `payments.integration.manage`.
- Status e métrica contam os pedidos por situação; o job entra na ARCHITECTURE §13.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, Micrometer, WireMock e Testcontainers nos testes.

**Riscos:**
- **concorrência:** envio direto e job no mesmo pedido; duas conciliações; conciliação abandonada (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** a resposta da consulta na conciliação é ambígua ou incompleta e precisa falhar fechado (Task 2).
- **migração ou escrita destrutiva de dados:** tabela nova com triggers de colunas fixas e de transição (Task 1).
- **autenticação ou autorização:** `retry`/`dismiss` exigem `payments.integration.manage` (Task 1); o alerta vai só a quem tem a permissão (Task 2).
- **dado pessoal ou segredo:** o pedido, a trilha, o log e o alerta não levam credencial, texto do provedor nem dado pessoal (Tasks 1 e 2).
- **cálculo de valor monetário:** nenhum cálculo novo; o valor enviado é o da intenção ou da devolução, sem arredondar (Task 2).

## Global Constraints

- RN-03: pedidos não são apagados; correção é linha nova ou transição permitida. Colunas fixas (`id`, `operation`, `provider`, `payment_intent_id`, `refund_id`, `idempotency_reference`, `created_at`) imutáveis por trigger; só as transições da D2 abaixo são aceitas pelo banco, tanto pelo dono quanto pelo papel da aplicação; exclusão recusada por trigger.
- Identificadores gerados pelo servidor: `[a-z]{32}` (`PaymentIdentifiers.newServerReference()`); a referência idempotente é única por `(provider, operation, idempotency_reference)` e repetida em toda tentativa.
- Resultado incerto (§12): um timeout de leitura numa escrita (`UNKNOWN_OUTCOME`) nunca é reenviado às cegas. Reenvio só com a mesma referência idempotente ou depois de conciliar pela consulta; a conciliação ambígua falha fechado. A marca de escrita em curso é tomada por compare-and-set em transação própria antes da chamada e só some quando o id remoto é gravado ou quando a consulta prova que nada foi criado.
- Toda chamada ao provedor acontece fora de transação do banco (`TransactionSynchronizationManager.isActualTransactionActive()` → recusa).
- Motivo de falha persistido é **código estável** (`ProviderFailure.name`), nunca texto do provedor. O log leva id do pedido, operação, provedor e falha; nunca credencial, corpo nem dado pessoal.
- Grafo §3.1: `payments` passa a depender de `shared` e `notifications` (`PaymentsModule.allowedDependencies` e `ModularityTest` na Task 2); não chama `billing`, `frontdesk`, `pos` nem `hotel`.
- Alerta: chamada direta a `NotificationsApi.notify` com `NotificationsTypes.INTEGRATION_FAILURE` e `NotificationRecipients.withPermission(PaymentsPermissions.INTEGRATION_MANAGE)`, texto sem dado pessoal, depois do commit e em transação própria. O resultado fica gravado mesmo se o alerta falhar.
- Backoff: `initial-backoff × 2^(n−1)` até `max-backoff`, com `n` = tentativas feitas; `FAILED` na tentativa `max-attempts`. Propriedades `zeny.payments.requests.*` com os padrões da FNRH: `interval` `PT1M`, `initial-delay` `PT1M`, `batch-size` 50, `max-attempts` 8, `initial-backoff` `PT1M`, `max-backoff` `PT1H`.
- Sem configuração ou desligado (`PaymentProviderConnectionSource.current(code) == null`, ou o adaptador lança `NOT_CONFIGURED`): nada sai, nenhuma tentativa é gasta, o pedido segue `PENDING` sem marca.
- Saúde: status por endpoint e métrica por `MeterBinder`; nenhum `HealthIndicator`; `ActuatorExposureTest` intacto; nenhum `WARN` com banco vazio.
- Contrato: enum de resposta que cresce sai como `x-extensible-enum`; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `.github/scripts/check-api-breaking.sh` sem `ERR`.
- Auditoria: escrita `@Transactional` pública leva `@Audited` (regra do `LayerArchitectureTest`), inclusive ação de sistema (ator nulo); retrato só com id, operação, provedor, situação, tentativas e código da falha.
- Migração na pasta `payments`, versão posterior a `V2026_11_21_1200`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Envio direto e job no mesmo pedido ao mesmo tempo:** uma só chamada de criação no WireMock; o perdedor não chama nem gasta tentativa. Teste concorrente com barreira na Task 2 (e o compare-and-set isolado na Task 1).
2. **Queda entre a chamada e a gravação do resultado** (marca presente, id remoto ausente): a próxima execução concilia pela consulta antes de qualquer repetição; consulta que acha o recurso grava `SENT` sem segunda criação; consulta ambígua deixa o pedido marcado e não chama a criação. Task 2.
3. **Conciliação abandonada** (`reconciling_until` vencido): é retomada por outra execução; dentro do prazo, uma segunda conciliação não roda. Tasks 1 e 2.
4. **Provedor desligado ou sem credencial no meio da fila:** nada sai, nenhuma tentativa é gasta, e o envio volta sozinho quando a configuração é ligada. Task 2.
5. **Alerta que falha** (o `notifications` lança): o `FAILED` e a tentativa ficam gravados; só o log registra a classe da exceção. Task 2.

## Decisões do plano

- **D1 — tabela `payments.provider_request`** (refina a D4 da E01):
  - colunas: `id` UUID; `operation` (`CREATE_PIX_CHARGE`, `REFUND`, `START_TERMINAL_OPERATION`; `CHECK`); `provider` (padrão do `PaymentProviderCode`, `<> 'MANUAL'`); `payment_intent_id` (FK); `refund_id` (FK opcional; obrigatório só em `REFUND`, `CHECK`); `idempotency_reference` (`^[a-z]{32}$`); `status`; `attempts` (≥ 0); `next_attempt_at`; `in_flight` boolean; `reconciling_until` timestamptz nulo; `remote_ref` (mesmo `CHECK` de formatos do `integration_call.remote_ref`); `last_failure` (`^[A-Z][A-Z0-9_]{0,39}$` ou nulo); `created_at`, `updated_at`, `sent_at`; `version`;
  - único `(provider, operation, idempotency_reference)`; índice parcial para a fila: `(next_attempt_at) WHERE status = 'PENDING'`;
  - situação: `PENDING → SENT | FAILED`, `FAILED → PENDING` (`retry`), `FAILED → DISMISSED` (`dismiss`). `SENT` e `DISMISSED` são finais. **Refinamento da D4:** `dismiss` só de `FAILED`, como no `fnrh` (`FnrhSubmission.dismiss`); encerrar um `PENDING` poderia abandonar uma escrita em curso sem conciliação;
  - `SENT` exige `remote_ref` e `in_flight = false`; `FAILED` exige `last_failure` e `in_flight = false` (`CHECK`).
- **D2 — domínio `PaymentProviderRequest`:** `markSent(remoteRef, now)`, `recordFailure(failure: ProviderFailure, now, policy)` (temporária: `attempts + 1`, `next_attempt_at = now + policy.delayAfter(attempts)`, `FAILED` ao chegar em `maxAttempts`; permanente: `FAILED`; `UNKNOWN_OUTCOME` mantém `in_flight = true` para a próxima execução conciliar; as demais limpam a marca), `releaseUnsent(now)` (consulta provou que nada foi criado: limpa marca e prazo, sem gastar tentativa), `retry(now)` (`FAILED → PENDING`, `attempts = 0`, `next_attempt_at = now`, como `FnrhSubmission.retry`), `dismiss(now)` (`FAILED → DISMISSED`). Transição inválida → `PaymentRequestTransitionException` (`409 PAYMENT_REQUEST_INVALID_TRANSITION`).
- **D3 — tomada atômica** (D4 da E01), na persistência, cada uma em transação própria (`REQUIRES_NEW`):
  - `tryClaim(id, now): Boolean` → `UPDATE … SET in_flight = true, updated_at = :now WHERE id = :id AND status = 'PENDING' AND in_flight = false AND next_attempt_at <= :now`;
  - `tryClaimReconciliation(id, now, until): Boolean` → `UPDATE … SET reconciling_until = :until WHERE id = :id AND status = 'PENDING' AND in_flight = true AND (reconciling_until IS NULL OR reconciling_until < :now)`;
  - `dueIds(now, limit)`: `PENDING` com `next_attempt_at <= now`, por `next_attempt_at`, `created_at`.
  - O prazo da conciliação é `now + 2 × read-timeout` do provedor (`PaymentsProperties`).
- **D4 — envio** (`PaymentRequestSender`, no `application`):
  - `send(id): RequestSendOutcome` e `sendDue(): RequestSendRun` (contagens por resultado). Ambos recusam transação ativa (`IllegalStateException`).
  - Antes de tomar: sem conexão (`connections.current(provider) == null`) → `Skipped(NOT_CONFIGURED)`, sem tocar o pedido.
  - Pedido sem marca → `tryClaim`; perdeu → `Skipped(NOT_CLAIMED)`. Ganhou → `handler.send(request)` fora de transação → `markSent(remoteRef)` ou `recordFailure(failure)`; `NOT_CONFIGURED` lançado pelo adaptador → solta a marca sem gastar tentativa.
  - Pedido com marca → `tryClaimReconciliation`; perdeu → `Skipped(RECONCILING)`. Ganhou → `handler.reconcile(request)`: `Found(remoteRef)` → `markSent`; `NotFound` (consulta devolve `NOT_FOUND`) → `releaseUnsent` e envia na mesma execução com a mesma referência; `Ambiguous` (qualquer outra falha, ou resposta que não casa com o pedido) → mantém marca e prazo, conta uma tentativa com `UNKNOWN_OUTCOME` e não chama a criação.
  - Gravação do resultado em transação própria, com `@Audited(payments.request.send)` (ator sistema).
  - `RequestSendOutcome`: `Sent(remoteRef)`, `Retrying(failure, nextAttemptAt)`, `Failed(failure)`, `Skipped(reason)`.
- **D5 — handlers por operação** (`ProviderRequestHandler`: `operation`, `send(request): String` (id remoto), `reconcile(request): Reconciliation`):
  - `CREATE_PIX_CHARGE`: `PixChargeProvider.createCharge(NewPixCharge(txid = reference, amount = intent.amount, expiresIn = intent.expiresAt − now, correlationRef = request.id))` pelo provedor do pedido (`PaymentProviders.of(code)` com a capacidade; não pela seleção, RF-PAG-06); consulta por `charge(txid)`. Intenção já expirada ou sem `expiresAt` → falha permanente `VALIDATION` sem chamada.
  - `REFUND`: `RefundProvider.refund(NewProviderRefund(endToEndId = intent.endToEndId, refundId = reference, amount = refund.amount, …))`; consulta por `refundStatus`. Intenção sem `endToEndId` → `VALIDATION` sem chamada.
  - `START_TERMINAL_OPERATION`: sem handler nesta etapa (E03); `enqueue` recusa (`IllegalArgumentException`).
  - O que fazer com a resposta (QR, situação da devolução) é da E02: o handler só devolve o id remoto, e a E02 estende o handler.
- **D6 — alerta:** `PaymentRequestAlerts.failed(request)` registra uma sincronização `afterCommit` que notifica em transação própria (`TransactionTemplate` `REQUIRES_NEW`), como `FnrhSubmissionRecorder.alertAfterCommit`; título "Falha no envio ao provedor de pagamento"; texto com a operação em português, o provedor e o código da falha. Falha do `notifications` → `log.warn` com id, operação e classe da exceção.
- **D7 — `retry`/`dismiss`** (`PaymentRequests.retry(id)`/`dismiss(id)`): `authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)`, `@Audited(payments.request.retry | payments.request.dismiss)`, devolvem o resumo do pedido. Endpoints na E02.
- **D8 — observabilidade:** `PaymentProviderStatusService.status(code)` ganha `requests` (contagem por situação: `pending`, `sent`, `failed`, `dismissed`); a resposta do `GET /api/v1/payment-providers/{code}/status` ganha o objeto (mudança aditiva). Métrica `zeny_payments_provider_requests{provider,status}` (gauge, lida numa consulta agregada por raspagem; `0` sem linhas). Job `payments-requests-send` (`@SchedulerLock`, `lockAtMostFor = "PT1H"`, mesmo motivo do `FnrhSubmissionJob`) na ARCHITECTURE §13.

## Revisão de arquitetura

(preenchida depois da revisão)

---

### Task 1: Pedido ao provedor: tabela, domínio, tomada atômica e `retry`/`dismiss`

**Objetivo:** implementar D1, D2, D3 e D7, com a política de retry, o `enqueue` e as propriedades `zeny.payments.requests.*`.

**Áreas tocadas:**
- migração nova `payments/V2026_11_2x_…__create_payment_provider_requests.sql`;
- novos `payments/domain/PaymentProviderRequest.kt` e `payments/domain/PaymentRetryPolicy.kt`;
- novo `payments/application/PaymentRequests.kt` (`enqueue`, `retry`, `dismiss`, resumo) e a porta `PaymentProviderRequestStore` no mesmo arquivo;
- novo `payments/infrastructure/PaymentProviderRequestPersistence.kt` (repositório, `tryClaim`, `tryClaimReconciliation`, `dueIds`, contagem por situação);
- `payments/application/PaymentsAudit.kt`, `payments/PaymentsErrorCodes.kt`, `payments/infrastructure/PaymentsProperties.kt`, `application.yaml`;
- testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~50 min; 8 arquivos de produção, mais a migração.

**Depende de:** nenhuma (parte da E01 integrada).

**Interfaces:**
- Consome: `PaymentIdentifiers`, `PaymentProviderCode`, `ProviderFailure`, `PaymentsPermissions.INTEGRATION_MANAGE`, `PaymentsProperties`.
- Produz:
  - `PaymentRequests.enqueue(operation: ProviderRequestOperation, provider: PaymentProviderCode, intentId: PaymentIntentId, refundId: UUID?, reference: String): PaymentProviderRequest` (idempotente pela chave única: repetir devolve o existente);
  - `PaymentRequests.retry(id: UUID): ProviderRequestSummary` e `dismiss(id: UUID): ProviderRequestSummary`;
  - `PaymentProviderRequestStore` com `find`, `save`, `tryClaim(id, now)`, `tryClaimReconciliation(id, now, until)`, `dueIds(now, limit)`, `countByStatus(provider)`;
  - `PaymentRetryPolicy(maxAttempts, initialBackoff, maxBackoff).delayAfter(attempts)`;
  - `ProviderRequestOperation`, `ProviderRequestStatus`, `PaymentRequestTransitionException`.

**Critérios de aceite:**
- Domínio: todas as transições da D2, válidas e inválidas (`PAYMENT_REQUEST_INVALID_TRANSITION`); backoff `1 min × 2^(n−1)` até `1 h` (n = 1..8 e acima) e `FAILED` na 8ª falha temporária; permanente → `FAILED` na 1ª; `UNKNOWN_OUTCOME` mantém a marca; `retry` zera tentativas. Teste: `PaymentProviderRequestTest` e `PaymentRetryPolicyTest`, sem Spring.
- Banco: colunas fixas imutáveis, transições fora da D1 recusadas, exclusão recusada, `CHECK`s de formato, tanto pelo dono quanto pelo papel da aplicação; chave única. Teste: `PaymentProviderRequestMigrationTest` (`@IntegrationTest`).
- Tomada atômica: duas threads com barreira no mesmo pedido → exatamente uma `tryClaim` verdadeira; idem `tryClaimReconciliation`; com o prazo vencido, a conciliação é retomada; dentro do prazo, não. Teste: `PaymentProviderRequestClaimTest` (`@IntegrationTest`).
- `enqueue` repetido com a mesma chave devolve o mesmo pedido; `START_TERMINAL_OPERATION` recusado; `REFUND` sem devolução recusado. `retry`/`dismiss`: sem `payments.integration.manage` → `403 PERMISSION_DENIED`; transição inválida → `409 PAYMENT_REQUEST_INVALID_TRANSITION`; cada um com uma entrada de trilha sem dado pessoal. Teste: `PaymentRequestsTest` (`@IntegrationTest`).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 2: Envio, conciliação, alerta e a aresta `payments → notifications`

**Objetivo:** implementar D4, D5 e D6 e acrescentar a aresta `notifications` ao `PaymentsModule` e ao `ModularityTest`.

**Áreas tocadas:**
- novos `payments/application/PaymentRequestSender.kt`, `payments/application/ProviderRequestHandlers.kt` (interface e os handlers de `CREATE_PIX_CHARGE` e `REFUND`) e `payments/application/PaymentRequestAlerts.kt`;
- `payments/PaymentsModule.kt` (`allowedDependencies = ["shared", "notifications"]`);
- `payments/application/PaymentsAudit.kt` (`payments.request.send`);
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` (a aresta exata);
- `payments/infrastructure/fake/FakePspPaymentProvider.kt`: uma exceção de `connections.current(code)` (banco fora, falha ao decifrar) vira `PaymentProviderException(INTERNAL_ERROR)` sem causa, como manda a D5 da E01 (Menor M1 da Task 3 da E01);
- testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 6 arquivos de produção.

**Depende de:** Task 1.

**Interfaces:**
- Consome: as da Task 1; `PaymentProviders.of(code)` e as capacidades `PixChargeProvider`/`RefundProvider`; `PaymentProviderConnectionSource.current(code)`; `NotificationsApi.notify`.
- Produz:
  - `PaymentRequestSender.send(id: UUID): RequestSendOutcome` e `sendDue(): RequestSendRun`;
  - `interface ProviderRequestHandler { val operation: ProviderRequestOperation; fun send(request: PaymentProviderRequest): String; fun reconcile(request: PaymentProviderRequest): Reconciliation }` e `sealed interface Reconciliation { Found(remoteRef); NotFound; Ambiguous(failure) }`.

**Critérios de aceite:**
- Pelo WireMock (`FAKE_PSP`): sucesso → `SENT` com o id remoto; `503` → `PENDING` com `attempts = 1` e `next_attempt_at = now + 1 min`, depois `+2 min`, …, até `FAILED` na 8ª; `400` → `FAILED` na 1ª e uma notificação `notifications.integration-failure` a quem tem `payments.integration.manage` (e a ninguém sem ela); com o `NotificationsApi` lançando, o `FAILED` fica gravado. Teste: `PaymentRequestSenderTest` (`@IntegrationTest`, relógio controlado).
- `fixedDelay` acima do `read-timeout` num `PUT` → marca mantida, nenhuma segunda criação na próxima execução: a consulta acha a cobrança → `SENT`; a consulta devolve `404` → envia de novo com a mesma referência (`txid` igual no WireMock); a consulta devolve `503` ou resposta que não casa → nada é criado e o pedido segue marcado. Conciliação com prazo vencido é retomada sem segunda criação. Teste: `PaymentRequestReconciliationTest`.
- Envio direto (`send(id)`) e `sendDue()` ao mesmo tempo no mesmo pedido, com barreira → exatamente uma chamada `PUT /cob/{txid}` no WireMock. Teste: `PaymentRequestConcurrencyTest`.
- Provedor desligado ou sem credencial → nenhuma requisição no WireMock e `attempts` inalterado; depois de ligar, a próxima execução envia. Chamado dentro de transação → `IllegalStateException`. Teste no `PaymentRequestSenderTest`.
- Log e trilha sem credencial, corpo ou texto do provedor; retrato de `payments.request.send` só com id, operação, provedor, situação, tentativas e falha. Teste no `PaymentRequestSenderTest`.
- `connections.current(code)` lançando dentro do `FAKE_PSP` → `PaymentProviderException(INTERNAL_ERROR)` sem causa, e o pedido segue o caminho de falha temporária. Teste no `FakePspGatewayEdgeTest` ou no `PaymentRequestSenderTest`.
- `ApplicationModules.verify()` com `payments` dependendo de `shared` e `notifications`, e o `ModularityTest` conferindo a aresta exata.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.notifications.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 3: Job, status, métrica e documentação

**Objetivo:** implementar D8: o job com ShedLock, as contagens no status e na métrica, o contrato regenerado e a ARCHITECTURE §13 e §12.

**Áreas tocadas:**
- novo `payments/infrastructure/PaymentRequestJob.kt`;
- `payments/application/PaymentProviderStatusService.kt`, `payments/web/PaymentProviderStatusController.kt` (DTO), `payments/infrastructure/PaymentsMetrics.kt`;
- `docs/ARCHITECTURE.md` §13 (linha do job) e §12 (envio com tomada atômica, conciliação, `retry`/`dismiss`);
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~40 min; 4 arquivos de produção, mais documentos e contrato.

**Depende de:** Task 2.

**Interfaces:**
- Consome: `PaymentRequestSender.sendDue()`, `PaymentProviderRequestStore.countByStatus(provider)`.
- Produz: `PaymentRequestJob.send()` com `LOCK_NAME = "payments-requests-send"`; `requests` no status.

**Critérios de aceite:**
- O job roda `sendDue()` sob o ShedLock `payments-requests-send`, com `fixedDelayString`/`initialDelayString` de `zeny.payments.requests.*`; nos testes, o agendamento fica desligado como no `FnrhSubmissionJob`. Teste: `PaymentRequestJobTest` (anotações e um `send()` que envia o devido).
- `GET /api/v1/payment-providers/{code}/status` traz `requests` com as quatro contagens (zeros sem pedidos); `zeny_payments_provider_requests{provider,status}` aparece em `/actuator/prometheus` com `0` sem linhas, sem `WARN` com banco vazio. Teste: `PaymentProviderStatusApiTest` e `PaymentsMetricsTest`, com `ActuatorExposureTest` verde.
- ARCHITECTURE §13 com a linha do job (intervalo `1 min`, backoff de 1 min a 1 h e `FAILED` na 8ª) e §12 com o envio; contrato regenerado e `check-api-breaking.sh` sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.
