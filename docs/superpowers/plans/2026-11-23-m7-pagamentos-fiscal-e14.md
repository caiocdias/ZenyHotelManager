# E14 do M7 — Envio de pedidos ao provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** toda escrita no provedor de pagamentos (criar cobrança Pix, devolver; iniciar operação de terminal fica para a E03) vira um pedido idempotente em `payments.provider_request`, enviado fora de transação pelo job `payments-requests-send` ou logo depois do commit, com tomada atômica **com prazo**, retry com backoff limitado, resultado incerto conciliado pela consulta antes de repetir, falha parada e visível com `retry`/`dismiss` de domínio e alerta `notifications.integration-failure` (ARCHITECTURE §12).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E14", H2, H9, "Restrições e invariantes" e o handoff da E01. Plano da E01 (`docs/superpowers/plans/2026-11-21-m7-pagamentos-fiscal-e01.md`): D4 e D5, que passaram pela revisão de arquitetura com o conteúdo desta etapa, e a nota 5 da revisão ("a revisão da E14 confere a tomada atômica, o `reconciling_until` e o teste concorrente"). ARCHITECTURE §3.1 (`payments` → `shared`, `notifications`), §7, §12, §13 e §16. Brain: `ZenyHotelManager - Módulo fnrh` ("Envio assíncrono"), `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo notifications`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (seção do `payments`) e a captura pendente `2026-11-23 - ZenyHotelManager - atualização m7-pagamentos-fiscal E01`. Código-modelo: `FnrhSubmission` (`recordFailure`, `retry` que preserva a marca, `dismiss`), `FnrhRetryPolicy`, `FnrhSubmissionSender`, `FnrhSubmissionRecorder` (gravação em bean próprio por causa do proxy; alerta depois do commit), `FnrhSubmissionJob`/`FnrhSubmissionConfiguration`, `FnrhSubmissionPersistence`, `FnrhSubmissionsService` (`retry`/`dismiss` com permissão).

**Architecture:** tudo no `payments` (H2: o `fnrh` é referência e não é tocado; a política de retry é copiada, regra de três decidida na E06).
- `PaymentProviderRequest` (domínio) guarda operação, provedor, intenção, devolução opcional, a referência idempotente, situação, tentativas, próxima tentativa e a **tomada** (`in_flight`, `claim_token`, `claimed_until`, `claimed_environment`), além do id remoto e do código da última falha.
- Quem enfileira é o `application` (`PaymentRequests.enqueueCharge`/`enqueueRefund`), na transação de quem cria a intenção ou a devolução, derivando provedor, referência e devolução do que já está gravado (E02 é o primeiro chamador real).
- `PaymentRequestSender` (`send(id)` e `sendDue()`) recusa rodar dentro de transação, toma o pedido por compare-and-set com prazo em transação própria, chama o provedor por um `ProviderRequestHandler` por operação, e entrega o resultado ao `PaymentRequestRecorder`, que grava em transação própria só se a tomada ainda é a dela.
- A marca de escrita em curso só some quando o id remoto é gravado ou quando algo prova que nada saiu; com a marca presente e o prazo vencido, a próxima execução concilia pela consulta antes de qualquer repetição.
- Falha permanente ou 8ª falha → `FAILED` (a marca, se houver, fica) e alerta depois do commit a quem tem `payments.integration.manage`.
- Status e métrica contam os pedidos por situação; o job entra na ARCHITECTURE §13.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, Micrometer, WireMock e Testcontainers nos testes.

**Riscos:**
- **concorrência:** envio direto e job no mesmo pedido, inclusive com a escrita ainda no ar; duas conciliações; conciliação abandonada; gravação tardia de uma execução que perdeu a tomada (Tasks 1, 2 e 3).
- **parsing de entrada externa não confiável:** a resposta da consulta na conciliação é ambígua ou incompleta e precisa falhar fechado (Task 3).
- **migração ou escrita destrutiva de dados:** tabela nova com triggers de colunas fixas e de transição e restrição nova em `payments.refund` (Task 1).
- **autenticação ou autorização:** `retry`/`dismiss` exigem `payments.integration.manage` (Task 1); o alerta vai só a quem tem a permissão (Task 2).
- **dado pessoal ou segredo:** o pedido, a trilha, o log e o alerta não levam credencial, texto do provedor nem dado pessoal (Tasks 1, 2 e 3).
- **cálculo de valor monetário:** a devolução enviada é exatamente a da linha `payments.refund` da própria intenção, contra o `endToEndId` dela; nenhum arredondamento novo (Tasks 1 e 3).

## Global Constraints

- RN-03: pedidos não são apagados; correção é linha nova ou transição permitida. Colunas fixas (`id`, `operation`, `provider`, `payment_intent_id`, `refund_id`, `idempotency_reference`, `created_at`) imutáveis por trigger; só as transições da D1 são aceitas pelo banco, tanto pelo dono quanto pelo papel da aplicação; exclusão recusada por trigger.
- Identificadores gerados pelo servidor: `[a-z]{32}`. A referência idempotente de `CREATE_PIX_CHARGE` é o `provider_reference` (txid) da intenção; a de `REFUND` é a `reference` da devolução. Nunca vêm do chamador.
- Resultado incerto (§12): nada é reenviado às cegas. Reenvio só com a mesma referência idempotente **e** depois de a consulta provar que o recurso não existe. A conciliação ambígua falha fechado. "A marca vale para o recurso": um pedido por recurso (uma cobrança por intenção, uma devolução por linha de devolução).
- A marca de escrita em curso é tomada por compare-and-set em transação própria **com prazo** antes da chamada, e só some quando o id remoto é gravado ou quando algo prova que nada saiu: falha antes da chamada (validação local, sem configuração) ou `UNAVAILABLE` numa escrita (conexão recusada ou timeout de conexão, D5 da E01). Qualquer outra falha mantém a marca, inclusive no `FAILED`.
- Toda gravação de resultado acontece num bean próprio (`PaymentRequestRecorder`, `@Transactional` + `@Audited`), nunca por autoinvocação, e só se aplica se o pedido ainda está `PENDING` com o `claim_token` da execução; senão vai só ao log, sem trilha (`noChanges`).
- Toda chamada ao provedor acontece fora de transação do banco (`TransactionSynchronizationManager.isActualTransactionActive()` → `IllegalStateException`). Quem envia "logo depois do commit" chama `send(id)` depois que o método transacional retorna, nunca de dentro de uma sincronização `afterCommit`.
- Motivo de falha persistido é **código estável**: o nome do `ProviderFailure` ou um código local (`REQUEST_INVALID`, `CAPABILITY_MISSING`), nunca texto do provedor. O log leva id do pedido, operação, provedor e falha; nunca credencial, corpo nem dado pessoal.
- Grafo §3.1: `payments` passa a depender de `shared` e `notifications` (`PaymentsModule.allowedDependencies` e `ModularityTest` na Task 2); não chama `billing`, `frontdesk`, `pos` nem `hotel`.
- Alerta: chamada direta a `NotificationsApi.notify` com `NotificationsTypes.INTEGRATION_FAILURE` e `NotificationRecipients.withPermission(PaymentsPermissions.INTEGRATION_MANAGE)`, texto sem dado pessoal, depois do commit e em transação própria. O resultado fica gravado mesmo se o alerta falhar.
- Backoff: `initial-backoff × 2^(n−1)` até `max-backoff`, com `n` = tentativas feitas; `FAILED` na tentativa `max-attempts`. Propriedades `zeny.payments.requests.*` com os padrões da FNRH: `interval` `PT1M`, `initial-delay` `PT1M`, `batch-size` 50, `max-attempts` 8, `initial-backoff` `PT1M`, `max-backoff` `PT1H`, e `claim-margin` `PT10S`.
- Sem configuração ou desligado (`PaymentProviderConnectionSource.current(code) == null`, ou o adaptador lança `NOT_CONFIGURED`, no envio ou na consulta): nada sai, nenhuma tentativa é gasta, o prazo da tomada é devolvido.
- Saúde: status por endpoint e métrica por `MeterBinder`; nenhum `HealthIndicator`; `ActuatorExposureTest` intacto; nenhum `WARN` com banco vazio.
- Contrato: enum de resposta que cresce sai como `x-extensible-enum`; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `.github/scripts/check-api-breaking.sh` sem `ERR`.
- Auditoria: escrita `@Transactional` pública leva `@Audited` (regra do `LayerArchitectureTest`), inclusive ação de sistema (ator nulo); retrato só com id, operação, provedor, situação, tentativas, marca e código da falha.
- Migração na pasta `payments`, versão posterior a `V2026_11_21_1300`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Envio direto e job no mesmo pedido, com a escrita ainda no ar** (`fixedDelay` menor que o `read-timeout`): o job não consulta nem envia enquanto o prazo da tomada vale; exatamente um `PUT` no WireMock. Teste na Task 3 (e o compare-and-set com prazo vigente e vencido na Task 1).
2. **Queda entre a chamada e a gravação** (marca presente, prazo vencido, id remoto ausente): a próxima execução concilia antes de qualquer repetição; consulta que acha o recurso grava `SENT`; consulta ambígua deixa a marca e não chama a criação; a 8ª vira `FAILED` **com a marca**, e o `retry` concilia antes de criar. Tasks 1 e 3.
3. **Gravação tardia de quem perdeu a tomada:** um `sent`/`failed` com `claim_token` antigo não muda nada e não cria trilha. Task 2.
4. **Provedor desligado ou sem credencial no meio da fila, inclusive durante a conciliação:** nada sai, nenhuma tentativa é gasta, e o envio volta sozinho quando a configuração é ligada. Task 3.
5. **Alerta que falha** (o `notifications` lança): o `FAILED` e a tentativa ficam gravados; só o log registra a classe da exceção. Task 2.

## Decisões do plano

- **D1 — tabela `payments.provider_request`** (refina a D4 da E01):
  - colunas: `id` UUID; `operation` (`CREATE_PIX_CHARGE`, `REFUND`, `START_TERMINAL_OPERATION`; `CHECK`); `provider` (padrão do `PaymentProviderCode`, `<> 'MANUAL'`); `payment_intent_id` (FK); `refund_id` (obrigatório se e só se `REFUND`, `CHECK`; FK composta `(refund_id, payment_intent_id)` → `payments.refund (id, intent_id)`, com a restrição única `(id, intent_id)` acrescentada a `payments.refund`); `idempotency_reference` (`^[a-z]{32}$`); `status`; `attempts` (≥ 0); `next_attempt_at`; `in_flight` boolean; `claim_token` UUID nulo; `claimed_until` timestamptz nulo; `claimed_environment` (`HOMOLOGATION`/`PRODUCTION`, nulo); `remote_ref` (mesmo `CHECK` de formatos do `integration_call.remote_ref`); `last_failure` (`^[A-Z][A-Z0-9_]{0,39}$` ou nulo); `created_at`, `updated_at`, `sent_at`; `version`;
  - únicos: `(provider, operation, idempotency_reference)`; `(payment_intent_id) WHERE operation = 'CREATE_PIX_CHARGE'`; `(refund_id) WHERE operation = 'REFUND'`. Índice da fila: `(next_attempt_at) WHERE status = 'PENDING'`;
  - situação: `PENDING → SENT | FAILED`, `FAILED → PENDING` (`retry`), `FAILED → DISMISSED` (`dismiss`); `SENT` e `DISMISSED` finais. `SENT` exige `remote_ref` e `in_flight = false`; `FAILED` exige `last_failure` (a marca pode ficar);
  - **Refinamento da D4 da E01 (ruling, decisão para o usuário):** `dismiss` só de `FAILED`, como `FnrhSubmission.dismiss`; encerrar um `PENDING` poderia abandonar uma escrita em curso sem conciliação. Custo aceito: um `PENDING` de provedor desligado de vez não pode ser encerrado e fica visível no status e na métrica.
- **D2 — domínio `PaymentProviderRequest`:**
  - `markSent(remoteRef, now)` (limpa a tomada);
  - `recordFailure(code, keepMark: Boolean, temporary: Boolean, now, policy)`: temporária → `attempts + 1`, `next_attempt_at = now + policy.delayAfter(attempts)`, `FAILED` ao chegar em `maxAttempts`; permanente → `FAILED`. A tomada (`claim_token`, `claimed_until`) é sempre devolvida; `in_flight` só é limpo com `keepMark = false`;
  - `releaseClaim(clearMark: Boolean, now)` (sem configuração: devolve o prazo, não gasta tentativa; `clearMark = true` no caminho da escrita, antes do `PUT`, e `false` na conciliação);
  - `claimed_environment` é gravado com a marca, limpo junto com `in_flight` e preservado no `retry`; `CHECK (in_flight = (claimed_environment IS NOT NULL))`;
  - `retry(now)`: `FAILED → PENDING`, `attempts = 0`, `next_attempt_at = now`, **preserva `in_flight`** (como `FnrhSubmission.retry`, D-E08-15): com a marca, a próxima execução concilia;
  - `dismiss(now)`: `FAILED → DISMISSED`;
  - transição inválida → `PaymentRequestTransitionException` (`409 PAYMENT_REQUEST_INVALID_TRANSITION`).
- **D3 — tomada atômica com prazo** (substitui o `reconciling_until` da D4 da E01 por um prazo único para escrita e conciliação). Na persistência, cada uma em transação própria (`REQUIRES_NEW`), devolvendo o `claim_token` novo ou nulo:
  - `tryClaimWrite(id, now, until, environment)` → `UPDATE … SET in_flight = true, claim_token = :token, claimed_until = :until, claimed_environment = :env WHERE id = :id AND status = 'PENDING' AND in_flight = false AND next_attempt_at <= :now`;
  - `tryClaimReconciliation(id, now, until)` → `UPDATE … SET claim_token = :token, claimed_until = :until WHERE id = :id AND status = 'PENDING' AND in_flight = true AND (claimed_until IS NULL OR claimed_until < :now) AND next_attempt_at <= :now`;
  - `renewForResend(id, token, until, environment)` → `UPDATE … SET claim_token = :novo, claimed_until = :until, claimed_environment = :env WHERE id = :id AND claim_token = :token AND status = 'PENDING'` (depois de a consulta provar que nada existe);
  - `dueIds(now, limit)`: `PENDING` com `next_attempt_at <= now` e sem prazo vigente (`claimed_until IS NULL OR claimed_until < now`), por `next_attempt_at`, `created_at`.
  - Prazo: `now + connect-timeout + read-timeout + claim-margin` do provedor (`PaymentsProperties`). O `HttpClient` encerra a chamada antes do prazo; o resíduo (pausa longa da JVM além do prazo) é aceito e registrado na §12: o reenvio usa a mesma referência.
- **D4 — envio** (`PaymentRequestSender`, no `application`):
  - `send(id): RequestSendOutcome` e `sendDue(): RequestSendRun` (contagens por resultado). Ambos recusam transação ativa.
  - Sem conexão (`connections.current(provider) == null`) → `Skipped(NOT_CONFIGURED)`, sem tocar o pedido.
  - Pedido sem marca → `tryClaimWrite`; perdeu → `Skipped(NOT_CLAIMED)`. Ganhou → `handler.send(request)` fora de transação → recorder.
  - Pedido com marca → `tryClaimReconciliation`; perdeu (prazo vigente ou backoff) → `Skipped(CLAIMED)`. Ganhou → `handler.reconcile(request)`:
    - `Found(result)` → `recorder.sent`;
    - `NotFound` → `renewForResend` (perdeu → `Skipped`) e envia na mesma execução com a mesma referência;
    - `Ambiguous` → `recorder.failed(UNKNOWN_OUTCOME, keepMark = true)`; a falha original vai só ao log;
    - `NOT_CONFIGURED` → `recorder.released(clearMark = false)` (sem tentativa);
    - ambiente da conexão diferente de `claimed_environment` → `Ambiguous` sem consultar. Custo aceito: com o ambiente trocado de vez, o pedido chega a `FAILED` por `UNKNOWN_OUTCOME` e só sai com `dismiss` (registrar na §12).
  - Mapa de falha da escrita para o recorder: `UNAVAILABLE` → temporária, limpa a marca; `NOT_CONFIGURED` → `released(clearMark = true)`; `VALIDATION`/`UNAUTHORIZED`/`FORBIDDEN`/`NOT_FOUND` → permanente, **mantém a marca**; `SERVER_ERROR`/`UNKNOWN_OUTCOME`/`INTERNAL_ERROR` → temporária, mantém a marca; exceção que não é `PaymentProviderException` → `INTERNAL_ERROR` temporária, mantém a marca.
  - Falha local antes da chamada (intenção sem `expiresAt` ou já vencida, intenção sem `endToEndId`, capacidade ausente para o provedor do pedido): `recorder.failedLocally(REQUEST_INVALID | CAPABILITY_MISSING)` → `FAILED` sem marca, com alerta.
  - `RequestSendOutcome`: `Sent(remoteRef)`, `Retrying(code, nextAttemptAt)`, `Failed(code)`, `Skipped(reason)`.
- **D5 — handlers por operação** (`ProviderRequestHandler`: `operation`, `send(request): ProviderWriteResult`, `reconcile(request): Reconciliation`; `data class ProviderWriteResult(val remoteRef: String)`, que a E02 estende com o que a operação devolve e grava no recorder, na mesma transação do `SENT`):
  - `CREATE_PIX_CHARGE`: `PaymentProviders.pixCharges(code)` (novo, por código; não a seleção, RF-PAG-06) → `createCharge(NewPixCharge(txid = reference, amount = intent.amount, expiresIn = intent.expiresAt − now, correlationRef))`; consulta por `charge(txid)`; `Found` só se txid e valor casam, senão `Ambiguous`.
  - `REFUND`: `PaymentProviders.refunds(code)` → `refund(NewProviderRefund(endToEndId = intent.endToEndId, refundId = reference, amount = refund.amount, correlationRef))`; consulta por `refundStatus`; `Found` só se id e valor casam.
  - `START_TERMINAL_OPERATION`: sem handler nesta etapa (E03).
  - A consulta só devolve `NotFound` quando o adaptador lança `NOT_FOUND` para o recurso consultado; no adaptador real (E09) isso exige prova do provedor de que o recurso não existe, nunca um `404` de rota.
- **D6 — gravação e alerta** (`PaymentRequestRecorder`, bean próprio, como `FnrhSubmissionRecorder`): `sent`, `failed`, `failedLocally`, `released`, cada um `@Transactional` + `@Audited(payments.request.send)`, relendo a linha com `FOR UPDATE` e aplicando só se `status = PENDING` e `claim_token` igual ao da execução (senão `noChanges` e log). `FAILED` registra o alerta por `PaymentRequestAlerts` numa sincronização `afterCommit`, em transação própria (`REQUIRES_NEW`), título "Falha no envio ao provedor de pagamento", texto com a operação em português, o provedor e o código. Falha do `notifications` → `log.warn` com id, operação e classe da exceção.
- **D7 — `enqueue`, `retry`/`dismiss`** (`PaymentRequests`):
  - `enqueueCharge(intentId)`: intenção de provedor integrado, `PENDING`, com `expiresAt` e `provider_reference` no padrão do servidor; provedor e referência vêm da intenção.
  - `enqueueRefund(refundId)`: devolução `REQUESTED`, intenção com `endToEndId`; intenção, provedor e referência vêm da devolução.
  - Repetir devolve o pedido existente (a chave é derivada; dados diferentes não são possíveis), inclusive em dois `enqueue` simultâneos: `INSERT … ON CONFLICT DO NOTHING` e releitura, como `FnrhSubmissionStore.recordIfAbsent`. `START_TERMINAL_OPERATION` não tem `enqueue` nesta etapa.
  - `retry(id)`/`dismiss(id)`: `authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)`, `@Audited(payments.request.retry | payments.request.dismiss)`, devolvem o resumo. Endpoints na E02.
- **D8 — observabilidade:** `PaymentProviderStatusService.status(code)` ganha `requests` (contagem por situação: `pending`, `sent`, `failed`, `dismissed`, e `inFlight`); a resposta do `GET /api/v1/payment-providers/{code}/status` ganha o objeto (mudança aditiva). Métrica `zeny_payments_provider_requests{provider,status}` (gauge, uma consulta agregada por raspagem; `0` sem linhas). Job `payments-requests-send` (`@SchedulerLock`, `lockAtMostFor = "PT1H"`, mesmo motivo do `FnrhSubmissionJob`) na ARCHITECTURE §13.

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 1 (`revisor-arquitetura`, modelo opus).
- **Rodada 0:** bloqueado. 1 Crítico: a marca de escrita não tinha prazo, e o job conciliava (e podia reenviar) um pedido cujo envio direto ainda estava no ar. 5 Importantes:
  - a marca era limpa sem prova, e o `FAILED` perdia a incerteza (`retry` reenviava às cegas);
  - `NOT_CONFIGURED` e exceção local na conciliação gastavam tentativa ou limpavam a marca;
  - não havia acesso ao `PixChargeProvider` por código;
  - faltava o bean de gravação com `@Transactional`/`@Audited` (a autoinvocação pularia o proxy);
  - o `enqueue` aceitava provedor, referência e devolução livres.
  Mais 8 Menores (versão da migração, `dismiss` só de `FAILED`, resultado extensível do handler, `remote_ref` da E03, ambiente na tomada, falha local com código próprio, `afterCommit` e backoff na conciliação, sem ADRs). Tudo corrigido pelas correções sugeridas.
- **Rodada 1:** aprovado com notas; 4 Menores incorporados:
  1. `released(…, clearMark)`: a marca some no `NOT_CONFIGURED` da escrita e fica no da conciliação;
  2. ciclo de vida do `claimed_environment` e `CHECK (in_flight = (claimed_environment IS NOT NULL))`, com o custo do ambiente trocado de vez;
  3. `enqueue` concorrente com `ON CONFLICT DO NOTHING` e releitura, com teste de barreira;
  4. a Task 3 está no limite (~60 min) e concentra o risco: o testador de etapa ataca primeiro o envio, a conciliação e a concorrência.
- **Notas:** sem ADRs no projeto; julgado contra a ARCHITECTURE, o roadmap, o plano da E01 e o código. Não verificado: idempotência de um segundo `PUT /cob/{txid}` na API Pix real (E09).

---

### Task 1: Pedido ao provedor: tabela, domínio, tomada com prazo, `enqueue` e `retry`/`dismiss`

**Objetivo:** implementar D1, D2, D3 e D7, com a política de retry e as propriedades `zeny.payments.requests.*`.

**Áreas tocadas:**
- migração nova `payments/V2026_11_23_1000__create_payment_provider_requests.sql` (inclui a restrição única `(id, intent_id)` em `payments.refund`);
- novos `payments/domain/PaymentProviderRequest.kt` e `payments/domain/PaymentRetryPolicy.kt`;
- novo `payments/application/PaymentRequests.kt` (`enqueueCharge`, `enqueueRefund`, `retry`, `dismiss`, resumo) com a porta `PaymentProviderRequestStore` no mesmo arquivo;
- novo `payments/infrastructure/PaymentProviderRequestPersistence.kt` (repositório, `tryClaimWrite`, `tryClaimReconciliation`, `renewForResend`, `dueIds`, `countByStatus`);
- `payments/application/PaymentsAudit.kt`, `payments/PaymentsErrorCodes.kt`, `payments/infrastructure/PaymentsProperties.kt`, `application.yaml`;
- testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~55 min; 8 arquivos de produção, mais a migração.

**Depende de:** nenhuma (parte da E01 integrada).

**Interfaces:**
- Consome: `PaymentIdentifiers`, `PaymentProviderCode`, `PaymentIntent` (`provider`, `providerReference`, `expiresAt`, `endToEndId`, `status`), `PaymentRefund` (`intentId`, `reference`, `amount`, `status`), `PaymentsPermissions.INTEGRATION_MANAGE`, `PaymentsProperties`.
- Produz:
  - `PaymentRequests.enqueueCharge(intentId: PaymentIntentId): ProviderRequestSummary` e `enqueueRefund(refundId: UUID): ProviderRequestSummary`;
  - `PaymentRequests.retry(id: UUID): ProviderRequestSummary` e `dismiss(id: UUID): ProviderRequestSummary`;
  - `PaymentProviderRequestStore` com `find`, `findForUpdate`, `save`, `tryClaimWrite(id, now, until, environment): UUID?`, `tryClaimReconciliation(id, now, until): UUID?`, `renewForResend(id, token, until, environment): UUID?`, `dueIds(now, limit)`, `countByStatus(provider)`;
  - `PaymentProviderRequest` com `markSent`, `recordFailure(code, keepMark, temporary, now, policy)`, `releaseClaim`, `retry`, `dismiss`;
  - `PaymentRetryPolicy(maxAttempts, initialBackoff, maxBackoff).delayAfter(attempts)`;
  - `ProviderRequestOperation`, `ProviderRequestStatus`, `PaymentRequestTransitionException`.

**Critérios de aceite:**
- Domínio: todas as transições da D1/D2, válidas e inválidas (`PAYMENT_REQUEST_INVALID_TRANSITION`); backoff `1 min × 2^(n−1)` até `1 h` (n = 1..8 e acima) e `FAILED` na 8ª falha temporária; permanente → `FAILED` na 1ª; `keepMark = true` mantém `in_flight` inclusive no `FAILED`; `retry` zera tentativas e **preserva a marca** e o ambiente; `releaseClaim` não gasta tentativa e respeita `clearMark`. Teste: `PaymentProviderRequestTest` e `PaymentRetryPolicyTest`, sem Spring.
- Banco: colunas fixas imutáveis, transições fora da D1 recusadas, exclusão recusada, `CHECK`s de formato e de `refund_id`/`operation`, FK composta (devolução de outra intenção recusada), únicos por recurso (segunda `CREATE_PIX_CHARGE` da mesma intenção recusada), tanto pelo dono quanto pelo papel da aplicação; a restrição nova em `payments.refund` aplica sobre linhas preexistentes. Teste: `PaymentProviderRequestMigrationTest` (`@IntegrationTest`).
- Tomada com prazo: duas threads com barreira no mesmo pedido → exatamente um `tryClaimWrite` com token; `tryClaimReconciliation` recusado com prazo vigente, com `next_attempt_at` futuro e sem marca; aceito com prazo vencido, e só por uma de duas threads; `renewForResend` só com o token vigente; `dueIds` não devolve pedido com prazo vigente. Teste: `PaymentProviderRequestClaimTest` (`@IntegrationTest`).
- `enqueueCharge`/`enqueueRefund` derivam provedor e referência; repetir devolve o mesmo pedido, também com dois `enqueueCharge` simultâneos da mesma intenção (barreira); intenção `MANUAL`, não `PENDING`, sem `expiresAt` ou sem referência do servidor recusada; devolução não `REQUESTED` ou intenção sem `endToEndId` recusada. `retry`/`dismiss`: sem `payments.integration.manage` → `403 PERMISSION_DENIED`; transição inválida → `409 PAYMENT_REQUEST_INVALID_TRANSITION`; cada um com uma entrada de trilha sem dado pessoal. Teste: `PaymentRequestsTest` (`@IntegrationTest`).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 2: Gravação do resultado, alerta, aresta `payments → notifications`, status e métrica

**Objetivo:** implementar D6 e D8 (sem o job) e acrescentar a aresta `notifications` ao `PaymentsModule` e ao `ModularityTest`.

**Áreas tocadas:**
- novos `payments/application/PaymentRequestRecorder.kt` (`sent`, `failed`, `failedLocally`, `released`) e `payments/application/PaymentRequestAlerts.kt`;
- `payments/PaymentsModule.kt` (`allowedDependencies = ["shared", "notifications"]`);
- `payments/application/PaymentsAudit.kt` (`payments.request.send`);
- `payments/application/PaymentProviderStatusService.kt`, `payments/web/PaymentProviderStatusController.kt` (DTO com `requests`), `payments/infrastructure/PaymentsMetrics.kt`;
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` (a aresta exata);
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~55 min; 7 arquivos de produção, mais o contrato.

**Depende de:** Task 1.

**Interfaces:**
- Consome: as da Task 1; `NotificationsApi.notify`, `NotificationsTypes.INTEGRATION_FAILURE`, `NotificationRecipients.withPermission`.
- Produz: `PaymentRequestRecorder.sent(id: UUID, token: UUID, result: ProviderWriteResult): Boolean`, `failed(id, token, code: String, temporary: Boolean, keepMark: Boolean): Boolean`, `failedLocally(id, token, code: String): Boolean`, `released(id, token, clearMark: Boolean): Boolean` (verdadeiro se aplicou); `data class ProviderWriteResult(val remoteRef: String)`.

**Critérios de aceite:**
- `sent` → `SENT` com o id remoto e sem marca; `failed` temporária até a 8ª → `FAILED`; `failed` permanente → `FAILED`; `keepMark` respeitado; `released` não gasta tentativa; cada aplicação com uma entrada `payments.request.send` (ator nulo, retrato sem dado pessoal). Com `claim_token` antigo ou pedido já `SENT`, nada muda e nada vai à trilha. Teste: `PaymentRequestRecorderTest` (`@IntegrationTest`).
- `FAILED` gera uma notificação `notifications.integration-failure` a quem tem `payments.integration.manage` (e a ninguém sem ela), depois do commit; com o `NotificationsApi` lançando, o `FAILED` fica gravado e o log traz só a classe da exceção. Teste: `PaymentRequestAlertsTest`.
- `GET /api/v1/payment-providers/{code}/status` traz `requests` com as contagens (zeros sem pedidos); `zeny_payments_provider_requests{provider,status}` em `/actuator/prometheus` com `0` sem linhas e sem `WARN` com banco vazio. Teste: `PaymentProviderStatusApiTest` e `PaymentsMetricsTest`, com `ActuatorExposureTest` verde.
- `ApplicationModules.verify()` com `payments` dependendo de `shared` e `notifications`, e o `ModularityTest` conferindo a aresta exata.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.notifications.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Envio, conciliação, handlers, job e documentação

**Objetivo:** implementar D4 e D5, o job, `PaymentProviders.pixCharges(code)`, a correção do Menor M1 da Task 3 da E01 e a documentação (§12 e §13).

**Áreas tocadas:**
- novos `payments/application/PaymentRequestSender.kt` e `payments/application/ProviderRequestHandlers.kt` (interface, `Reconciliation` e os handlers de `CREATE_PIX_CHARGE` e `REFUND`);
- novo `payments/infrastructure/PaymentRequestJob.kt`;
- `payments/application/PaymentProviders.kt` (`pixCharges(code)`);
- `payments/infrastructure/fake/FakePspPaymentProvider.kt`: uma exceção de `connections.current(code)` vira `PaymentProviderException(INTERNAL_ERROR)` sem causa (D5 da E01);
- `docs/ARCHITECTURE.md` §12 (tomada com prazo, conciliação, `retry` que preserva a marca, `dismiss` só de `FAILED` com o custo aceito, resíduo da pausa além do prazo) e §13 (linha do job);
- testes.

**Tamanho:** ~60 min; 5 arquivos de produção, mais o documento.

**Depende de:** Task 2.

**Interfaces:**
- Consome: as das Tasks 1 e 2; `PaymentProviders.refunds(code)`; `PaymentProviderConnectionSource.current(code)`.
- Produz:
  - `PaymentRequestSender.send(id: UUID): RequestSendOutcome` e `sendDue(): RequestSendRun`;
  - `interface ProviderRequestHandler { val operation: ProviderRequestOperation; fun send(request: PaymentProviderRequest): ProviderWriteResult; fun reconcile(request: PaymentProviderRequest): Reconciliation }` e `sealed interface Reconciliation { Found(result: ProviderWriteResult); NotFound; Ambiguous }`;
  - `PaymentProviders.pixCharges(code: PaymentProviderCode): PixChargeProvider?`;
  - `PaymentRequestJob.send()` com `LOCK_NAME = "payments-requests-send"`.

**Critérios de aceite:**
- Pelo WireMock (`FAKE_PSP`): sucesso → `SENT` com o id remoto; `503` → `PENDING` com `attempts = 1` e `next_attempt_at = now + 1 min`, depois `+2 min`, …, `FAILED` na 8ª, com a marca; `400` → `FAILED` na 1ª com a marca, e a notificação; conexão recusada → tentativa gasta e marca limpa. Teste: `PaymentRequestSenderTest` (`@IntegrationTest`, relógio controlado).
- **Escrita no ar:** `PUT` com `fixedDelay` menor que o `read-timeout` e `sendDue()` rodando durante o atraso → nenhum `GET` do job e exatamente um `PUT`. Teste: `PaymentRequestConcurrencyTest`.
- Envio direto (`send(id)`) e `sendDue()` ao mesmo tempo no mesmo pedido, com barreira → exatamente um `PUT /cob/{txid}`. Teste: `PaymentRequestConcurrencyTest`.
- Conciliação: `fixedDelay` acima do `read-timeout` num `PUT` → marca mantida; com o prazo vencido, a consulta que acha a cobrança grava `SENT` sem segunda criação; `404` na consulta → reenvio com o mesmo `txid`; `503` ou resposta que não casa → nenhuma criação e marca mantida (`UNKNOWN_OUTCOME`); `NOT_CONFIGURED` na consulta → nenhuma tentativa gasta; ambiente trocado entre a escrita e a consulta → `Ambiguous` sem consultar; depois da 8ª, `retry` concilia antes de criar. Teste: `PaymentRequestReconciliationTest`.
- Provedor desligado ou sem credencial → nenhuma requisição no WireMock e `attempts` inalterado; depois de ligar, a próxima execução envia. Chamado dentro de transação → `IllegalStateException`. Falha local (sem `expiresAt`, sem `endToEndId`) → `FAILED` com `REQUEST_INVALID` e sem chamada. Teste no `PaymentRequestSenderTest`.
- Log e trilha sem credencial, corpo ou texto do provedor. Teste no `PaymentRequestSenderTest`.
- `connections.current(code)` lançando dentro do `FAKE_PSP` → `PaymentProviderException(INTERNAL_ERROR)` sem causa. Teste no `FakePspGatewayEdgeTest`.
- O job roda `sendDue()` sob o ShedLock `payments-requests-send`, com `fixedDelayString`/`initialDelayString` de `zeny.payments.requests.*`; nos testes, o agendamento fica desligado como no `FnrhSubmissionJob`. Teste: `PaymentRequestJobTest`.
- ARCHITECTURE §12 e §13 escritas.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

## Notas para as próximas etapas

- **E02:** chama `enqueueCharge` na transação que cria a intenção e `send(id)` depois que o método transacional retorna (nunca de um `afterCommit`); estende `ProviderWriteResult` com o QR e o copia-e-cola e os grava no `PaymentRequestRecorder.sent`, na mesma transação do `SENT`; endpoints de `retry`/`dismiss`.
- **E03:** handler de `START_TERMINAL_OPERATION`; o id `ORD…` do Mercado Pago exige alargar o `CHECK` de `remote_ref` de `integration_call` e de `provider_request`.
- **E09:** `NotFound` só com prova do provedor de que o recurso não existe; confirmar se um segundo `PUT /cob/{txid}` com o mesmo `txid` é idempotente.
