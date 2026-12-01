# M7 E23 — Pré-autorização no Smart POS — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical com TDD; os passos de código ficam com o desenvolvedor.

**Goal:** pré-autorizar no terminal Smart POS pela porta `TerminalProvider` e pelo `FAKE_PSP`, com a pré-autorização da E19 no modo `SMART_POS`, enviada pelos pedidos da E14, confirmada ou recusada só pela consulta (polling e webhook) e, pendente e vencida, com a order cancelada no terminal pela operação da E24.

**Architecture:** a pré-autorização continua um agregado próprio (`payments.card_authorization`, E19), nunca intenção de pagamento e nunca `PaymentSucceeded`. A order de pré-autorização é a order da E18 com captura manual (`capture: MANUAL` na porta); o estado novo da porta `AUTHORIZED` é a order com o pagamento autorizado à espera da captura. O pedido ao provedor (E14) ganha um segundo dono possível, a pré-autorização (`provider_request.card_authorization_id`), com duas operações novas: `START_TERMINAL_AUTHORIZATION` e `CANCEL_TERMINAL_AUTHORIZATION`. A verificação pela consulta da pré-autorização é um serviço próprio, no molde do `TerminalOperationChecks` (E18), sobre uma tabela própria `payments.terminal_authorization`, chamada pelo mesmo job e pelo mesmo webhook do terminal (E22).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Flyway 12, PostgreSQL 18 (Testcontainers 2), WireMock (`FakePspTestServer`), Kotest/JUnit como os testes de `payments`.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`, seção "E23 — Pré-autorização no Smart POS" (cópia em `etapa.md` do workspace), H18 e H20; ARCHITECTURE §12 (padrão de integração, resultado incerto), §12.2 ("Pré-autorização TEF (M7 E19)", "Cartão Smart POS (M7 E18)", "Webhook do terminal e terminais Smart POS (M7 E22)", "Estorno Smart POS (M7 E24)"), §13 (jobs); `docs/payments/provider-port-matrix.md`.

## Global Constraints

- **PCI-DSS (RNF-10):** o servidor nunca recebe nem grava número de cartão ou CVV. Só token, bandeira, 4 últimos dígitos, NSU e autorização. DTOs e logs rejeitam/mascaram qualquer campo parecido com PAN. O `card.first_digits` da resposta do adquirente nunca é lido.
- **Imutabilidade (RN-03):** pagamentos, estornos e documentos fiscais não são editados nem excluídos; correções são novas linhas. Reportes e divergências são *append-only*.
- **Grafo de módulos (ARCHITECTURE §3.1):** `payments` não chama `billing`, `frontdesk` nem `pos`; nenhuma aresta nova nesta etapa (`ModularityTest` sem mudança).
- **Idempotência:** confirmações recebidas por webhook ou polling são idempotentes pelo identificador do provedor (id da order).
- **Webhook e polling:** toda confirmação funciona nos dois modos, selecionados por configuração (RNF-02, Q-06). Nenhum fluxo depende só de webhook.
- **Resultado incerto (ARCHITECTURE §12):** um timeout de leitura numa escrita não diz se o provedor gravou. Dinheiro nunca é reenviado às cegas: reenvio só com a mesma referência idempotente do provedor ou depois de conciliar pela consulta.
- **Registro de integração:** log com payload redigido; tabela *append-only* sem texto livre do provedor; a mensagem saneada vai só para o log e para a exceção.
- **Saúde:** a readiness não depende de provedor externo, sem `HealthIndicator` novo (ARCHITECTURE §16).
- **Contrato:** enum de resposta que cresce sai como `x-extensible-enum`; sem `DELETE`; `api/openapi.yaml` regenerado por `./gradlew updateOpenApi` e sem *breaking change* (`.github/scripts/check-api-breaking.sh main` sem `ERR`). Nenhuma biblioteca nova.
- **Arredondamento:** só a função única de `Money`; esta etapa não arredonda nada.
- **Migrações:** só aditivas ou em duas fases (a versão anterior da `api` continua subindo com elas aplicadas), na pasta `payments`, com versão acima de `V2026_12_01_1100` (a maior da `main` hoje); se a `main` ganhar migração mais nova antes do merge, o fechamento renumera (cabeçalho do roadmap).
- **Comandos:** `./gradlew build` (gate), `./gradlew test --tests '<classe>'` (verificação da tarefa), `./gradlew ktlintFormat`/`./gradlew lint`. Todo comando de Gradle com `timeout` (verificação da tarefa até 20 min; gate 60 min), `--no-daemon`, `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"` no processo, um Gradle por vez, sem laço de espera.

**Riscos:** dado pessoal ou segredo (dados de cartão vindos da resposta do adquirente: bandeira, 4 últimos, autorização, id do pagamento; RNF-10); concorrência (webhook × polling × job de vencimento sobre a mesma pré-autorização; o pedido de início × a conciliação); parsing de entrada externa não confiável (resposta do adquirente no `FAKE_PSP` e corpo do webhook do terminal).

## Decisões do plano

- **D1 — A order de pré-autorização na porta.** `NewTerminalOperation` ganha `capture: TerminalCaptureMode` (`AUTOMATIC`, padrão, ou `MANUAL`); `TerminalOperationStatus` ganha `capture: TerminalCaptureMode`, lido da resposta, e `TerminalOperationState` ganha `AUTHORIZED` (só com `MANUAL`, sempre com o `TerminalPayment`). A venda da E18 continua `AUTOMATIC`, e o fio dela não muda. Alternativas descartadas: um método novo `startAuthorization` (duplicaria o parse e a busca por referência, que servem às duas); um `TerminalProvider` separado para pré-autorização (o adquirente é o mesmo e a order é a mesma).
- **D2 — O fio do `FAKE_PSP` (a API Orders do Point não documenta pré-autorização, conferido em 2026-12-01).** Segue o padrão de captura manual das Orders online do adquirente de referência: no pedido, `capture_mode: "manual"` só quando `MANUAL` (o `AUTOMATIC` não manda o campo); na resposta, `capture_mode` ecoado (ausente = `automatic`). A order `action_required` com `status_detail: waiting_capture` e exatamente um pagamento `action_required`/`waiting_capture` é `AUTHORIZED` **só** com `capture_mode: manual`; qualquer outro `action_required` segue `UNKNOWN_OUTCOME`. As demais situações (`created`/`at_terminal` = `PENDING`, `failed` = `DECLINED`, `canceled`/`expired` = `CANCELED`) valem igual. A order de outro `capture_mode` que o pedido não é `UNKNOWN_OUTCOME` na escrita (como outra referência, outro terminal ou outro valor). A E10 confere no adquirente real.
- **D3 — A verificação da venda não aceita order de pré-autorização.** No `TerminalOperationChecks` (E18), a order com `capture: MANUAL` ou `AUTHORIZED` não casa com a intenção (segura como `MISMATCH`, sem pagamento).
- **D4 — O dono do pedido.** `payments.provider_request` ganha `card_authorization_id` (FK para `payments.card_authorization`, anulável, fixo); `payment_intent_id` passa a anulável, com `CHECK (num_nonnulls(payment_intent_id, card_authorization_id) = 1)`; as operações `START_TERMINAL_AUTHORIZATION` e `CANCEL_TERMINAL_AUTHORIZATION` exigem o dono pré-autorização e as quatro antigas exigem a intenção (`CHECK`); um pedido de cada operação nova por pré-autorização (índices únicos parciais). A referência idempotente do início é a referência gerada pelo servidor (`[a-z]{32}`), como na E18. Na entidade, `paymentIntentId: PaymentIntentId?` e `cardAuthorizationId: CardAuthorizationId?`; os usos atuais (cerca de 12) passam a exigir a intenção. Alternativas descartadas: uma tabela de pedidos só para a pré-autorização (duplicaria o envio, o retry, a conciliação e o alerta da E14); dar à pré-autorização uma intenção (contra a E19: só a captura vira pagamento).
- **D5 — A listagem dos pedidos não muda de contrato.** `GET /api/v1/payment-provider-requests` só lista pedidos com intenção (`intentId` segue `required`), e `POST …/{id}/retry`/`dismiss` de um pedido de pré-autorização respondem como pedido inexistente (`404`), sem revelar que existe. O alerta de falha da E14 (`notifications.integration-failure`) vale para eles. Quem expõe os pedidos da pré-autorização é a E04 (caução na conta). Custo aceito (§12.2): até a E04, um cancelamento da order vencida que falha de vez fica só com o alerta (a pré-autorização já está `EXPIRED`; o adquirente desfaz a autorização no prazo dele). Alternativa descartada: `intentId` anulável e `cardAuthorizationId` na resposta (quebra o contrato publicado).
- **D6 — O estado da verificação.** Tabela nova `payments.terminal_authorization` (PK e FK `authorization_id`; `terminal_alias`, `terminal_ref`, `next_check_at`, `checks`, `requested_at`, `last_state`, `last_final`, `held_reason`, `created_at`; colunas fixas por gatilho e sem `DELETE`), no molde de `payments.terminal_operation`. Na `payments.card_authorization`: `mode` aceita `SMART_POS`; coluna nova `provider_payment_id` (`^[A-Z0-9]{1,40}$`, anulável, só no Smart POS); o `terminal_id` do Smart POS é o apelido; o NSU deixa de ser exigido na `AUTHORIZED` do Smart POS (o `CHECK` de aprovação passa a exigir NSU só no TEF e o id do pagamento só no Smart POS).
- **D7 — Validade.** A janela do pedido (o `reportExpiresAt` da E19) é `zeny.payments.smart-pos.intent-validity` (1 a 60 min) ou o `expiresIn` do pedido; a validade da pré-autorização aprovada é a chave nova `zeny.payments.smart-pos.pre-authorization-validity` (`P1D` a `P30D`, padrão `P7D`, como a do TEF), contada da observação da aprovação.
- **D8 — Vencimento com prova e cancelamento.** Como na E18 e na E24: a pré-autorização pendente com a janela (mais o `zeny.payments.smart-pos.expiry-grace`) passada só vence depois de a consulta mostrar a order não aprovada (ou de o pedido de início não ter saído); ao vencer, grava `EXPIRED` e o pedido `CANCEL_TERMINAL_AUTHORIZATION` na mesma transação, enviado depois do commit e pelo job. A order `AUTHORIZED` achada na janela confirma a pré-autorização, mesmo depois da janela e antes do vencimento gravado.
- **D9 — Aprovação depois do vencimento.** A order `AUTHORIZED` achada com a pré-autorização já `EXPIRED` (ou `DECLINED`) grava, uma vez por pré-autorização, uma linha em `payments.card_authorization_report` com `kind = PRE_AUTHORIZATION`, `outcome = DISCREPANCY` e `source = PROVIDER` (coluna nova, `CLIENT_REPORT` nas linhas existentes; `reported_by` nulo e NSU anulável só no `PROVIDER`; índice único parcial por pré-autorização e tipo no `PROVIDER`); a pré-autorização não muda, e o pedido de cancelamento do vencimento continua o caminho de desfazer no terminal. A E05 lê essas linhas.
- **D10 — Webhook.** O `TerminalWebhooks` (E22) marca, além das intenções, as pré-autorizações do provedor cujo pedido de início gravou a order do aviso, e as despacha ao mesmo executor; o aviso de order desconhecida continua ignorado sem revelar nada.
- **D11 — `PaymentsApi`.** `startCardAuthorization` aceita `SMART_POS` com `CardAuthorizationRequest.terminal` (o apelido; obrigatório no Smart POS e proibido no TEF, `400 PAYMENT_INTENT_INVALID`); sem provedor de cartão escolhido ou sem conexão, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido fora da configuração, `400 CARD_TERMINAL_UNKNOWN`. `reportCardAuthorizationResult`, `reportCardAuthorizationRelease` e `startCardCapture` numa pré-autorização Smart POS: `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` (a captura e a liberação do Smart POS são da E26). Nenhum endpoint HTTP novo nesta etapa.

## Interfaces

Tipos públicos novos ou alterados (raiz de `payments`, `PaymentsApi.kt`):

```kotlin
data class CardAuthorizationRequest(/* E19 */ ..., val terminal: String? = null)
fun sendCardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView   // fora de transação
fun cardAuthorizationTerminal(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView? // null no TEF
data class CardAuthorizationTerminalView(
    val authorizationId: CardAuthorizationId,
    val terminal: String,                              // apelido, nunca o id remoto
    val requestStatus: TerminalOperationRequestStatus, // o do START_TERMINAL_AUTHORIZATION
    val held: Boolean,
)
```

Porta (`application/PaymentProviders.kt`):

```kotlin
enum class TerminalCaptureMode { AUTOMATIC, MANUAL }
data class NewTerminalOperation(..., val capture: TerminalCaptureMode = TerminalCaptureMode.AUTOMATIC)
data class TerminalOperationStatus(..., val capture: TerminalCaptureMode = TerminalCaptureMode.AUTOMATIC)
enum class TerminalOperationState { PENDING, APPROVED, AUTHORIZED, DECLINED, CANCELED, REFUNDED }
```

Domínio de pedidos: `ProviderRequestOperation.START_TERMINAL_AUTHORIZATION`, `ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION`; `PaymentProviderRequest.paymentIntentId: PaymentIntentId?`, `PaymentProviderRequest.cardAuthorizationId: CardAuthorizationId?`.

Verificação (`application/TerminalAuthorizationChecks.kt`): `fun checkDue(): TerminalCheckRun` e `fun check(authorizationId: CardAuthorizationId): TerminalCheckOutcome`, sem transação, como o `TerminalOperationChecks`.

## Review Focus

1. **Order de venda e de pré-autorização trocadas:** a resposta de pré-autorização (`MANUAL`/`AUTHORIZED`) achada pela verificação de uma venda, ou uma venda `APPROVED` achada pela verificação de uma pré-autorização, nunca confirma nada: segura como divergência (Task 1 e Task 3, testes `TerminalOperationCaptureModeMismatchTest` e `TerminalAuthorizationChecksTest.saleOrderHolds`).
2. **Resposta do adquirente com dado de cartão:** `first_digits`, um id de pagamento com cara de PAN ou uma autorização fora do formato numa order `AUTHORIZED` não entram no banco nem no log (Task 1, `FakePspTerminalAuthorizationWireTest`; Task 3, `TerminalAuthorizationChecksTest.cardDataNeverStored`).
3. **Webhook, polling e vencimento ao mesmo tempo:** a mesma order `AUTHORIZED` vista pelo webhook e pelo job dá uma só transição e nenhuma divergência; o vencimento concorrente com a aprovação deixa ou `AUTHORIZED` ou `EXPIRED` + divergência, nunca as duas transições (Task 3, `TerminalAuthorizationConcurrencyTest`).
4. **Pedido de início com resultado incerto:** o timeout na criação da order concilia pela busca por referência e nunca cria uma segunda order; a busca que acha uma order de outro terminal, valor ou `capture_mode` segura a pré-autorização (Task 2, `TerminalAuthorizationRequestTest`).
5. **Os pedidos da pré-autorização fora da API de pedidos:** a listagem não os mostra e `retry`/`dismiss` pelo id deles dá `404`, sem quebrar a serialização da página (Task 2, `PaymentProviderRequestsApiTest.authorizationRequestsHidden`).

---

### Task 1: Pré-autorização na porta do terminal e no `FAKE_PSP`

**Objetivo:** a porta `TerminalProvider` passa a criar, ler e buscar a order de pré-autorização (D1, D2), o `FAKE_PSP` fala o fio dela e a verificação da venda recusa a order de pré-autorização (D3); a matriz registra o que o adquirente de referência documenta.

**Critérios de aceite:**
- `startOperation` com `capture = MANUAL` manda `capture_mode: "manual"` e lê a order `AUTHORIZED` com o `TerminalPayment`; com `AUTOMATIC`, o corpo enviado é byte a byte o da E18 → `./gradlew test --tests '*FakePspTerminalAuthorizationWireTest' --tests '*FakePspTerminalWireTest'`.
- `action_required`/`waiting_capture` sem `capture_mode: manual`, `action_required` com outro `status_detail`, dois pagamentos, ou o `capture_mode` diferente do pedido na escrita → `UNKNOWN_OUTCOME`; `first_digits` nunca lido → mesmo teste.
- `cancelOperation` numa order `AUTHORIZED` do falso devolve a order `CANCELED` → `FakePspTerminalAuthorizationWireTest`.
- A verificação da venda que acha order `MANUAL` ou `AUTHORIZED` segura a intenção como `MISMATCH`, sem pagamento nem `PaymentSucceeded` → `./gradlew test --tests '*TerminalOperationCaptureModeMismatchTest'`.
- Invariantes de `TerminalOperationStatus` (`AUTHORIZED` só com `MANUAL` e com pagamento) → `./gradlew test --tests '*TerminalOperationStatusTest'`.
- `docs/payments/provider-port-matrix.md`: linha da pré-autorização (D2), a nota de que a API Orders do Point não documenta pré-autorização nem captura manual (conferido em 2026-12-01) e que a E10 confere.

**Áreas tocadas:** `payments/application/PaymentProviders.kt`, `payments/infrastructure/fake/FakePspTerminalWire.kt`, `payments/infrastructure/fake/FakePspPaymentProvider.kt` (se o fio exigir), `payments/application/TerminalOperationChecks.kt`; testes em `src/test/kotlin/com/zeny/hotel/payments/`; `docs/payments/provider-port-matrix.md`.

**Tamanho:** ~40 min; 4 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces produzidas:** `TerminalCaptureMode`, `NewTerminalOperation.capture`, `TerminalOperationStatus.capture`, `TerminalOperationState.AUTHORIZED` (bloco Interfaces).

### Task 2: Pré-autorização Smart POS iniciada e enviada pelos pedidos

**Objetivo:** `startCardAuthorization` no modo `SMART_POS` grava a pré-autorização `PENDING`, a `payments.terminal_authorization` e o pedido `START_TERMINAL_AUTHORIZATION` (D4, D6, D7, D11); `sendCardAuthorization` envia pelo `PaymentRequestSender` da E14, com o resultado incerto conciliado pela busca por referência; os pedidos da pré-autorização ficam fora da API de pedidos (D5).

**Critérios de aceite:**
- Início Smart POS grava `PENDING` com o apelido e a janela; recusas da D11 (terminal ausente ou no TEF, provedor sem conexão, apelido desconhecido) sem gravar nada; o TEF da E19 segue igual → `./gradlew test --tests '*CardAuthorizationSmartPosStartTest' --tests '*CardAuthorizationStartTest'`.
- Envio cria uma order `MANUAL` no falso com a referência do pedido como `external_reference` e chave idempotente; repetir o envio não cria segunda order; timeout na criação concilia pela busca (achou a order que casa = `SENT`; nenhuma = reenvio com a mesma chave; order que não casa em terminal, valor ou `capture_mode` = segura) → `./gradlew test --tests '*TerminalAuthorizationRequestTest'`.
- `reportCardAuthorizationResult`, `reportCardAuthorizationRelease` e `startCardCapture` numa pré-autorização Smart POS → `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` → mesmo teste.
- Listagem sem os pedidos da pré-autorização e `retry`/`dismiss` deles → `404` → `./gradlew test --tests '*PaymentProviderRequestsApiTest'`.
- Migração sobre linhas existentes (pedidos, pré-autorizações TEF e reportes antigos continuam válidos; o `CHECK` de dono recusa nenhum e os dois donos; operação nova com intenção recusada; colunas fixas e sem `DELETE` na tabela nova) → `./gradlew test --tests '*TerminalAuthorizationMigrationTest'`.
- `./gradlew test --tests 'com.zeny.hotel.ModularityTest'` verde, sem aresta nova; `api/openapi.yaml` sem diff ou só o `x-extensible-enum` que crescer (`./gradlew checkOpenApi`).

**Áreas tocadas:** migração `src/main/resources/db/migration/payments/V2026_12_01_1200__create_terminal_authorizations.sql`; `payments/PaymentsApi.kt`; `payments/domain/CardAuthorization.kt`; `payments/domain/PaymentProviderRequest.kt`; `payments/application/CardAuthorizations.kt`; `payments/application/PaymentRequestRecorder.kt`; `payments/application/TerminalAuthorizationRequestHandler.kt` (novo, `START_TERMINAL_AUTHORIZATION`); `payments/infrastructure/CardAuthorizationPersistence.kt`; `payments/infrastructure/TerminalAuthorizationPersistence.kt` (novo); `payments/infrastructure/PaymentProviderRequestPersistence.kt`; `payments/application/PaymentRequests.kt` (filtro da listagem e `404`); `payments/infrastructure/PaymentsProperties.kt` (D7).

**Tamanho:** ~60 min; 12 arquivos de produção.

**Depende de:** Task 1 (`NewTerminalOperation.capture`).

**Interfaces produzidas:** `CardAuthorizationRequest.terminal`, `sendCardAuthorization`, `cardAuthorizationTerminal`, `CardAuthorizationTerminalView`, as operações novas do pedido e o dono `cardAuthorizationId`; `TerminalAuthorizationStore` (persistência da `terminal_authorization`, com `markRequested(code, orderId, now): List<CardAuthorizationId>` e a lista das devidas, usada pela Task 3).

### Task 3: Verificação pela consulta, webhook e vencimento com a order cancelada

**Objetivo:** a pré-autorização Smart POS fica `AUTHORIZED` (com validade, bandeira, 4 últimos, autorização e id do pagamento) ou `DECLINED` só pela consulta, por polling e por webhook (D10); a pendente vencida tem a order cancelada no terminal pelo pedido `CANCEL_TERMINAL_AUTHORIZATION` (D8), com o resultado incerto conciliado pela consulta; a aprovação achada depois vira divergência (D9).

**Critérios de aceite:**
- Polling: order `AUTHORIZED` no falso → `AUTHORIZED` com `validUntil` = observação + `pre-authorization-validity`; `failed` → `DECLINED`; `PENDING` reagenda pela cadência de 30 s a 30 min; order que não casa (referência, terminal, valor, `capture_mode`, ou venda `APPROVED`) segura como `MISMATCH`; situação desconhecida segura como `UNKNOWN_STATE` só no fim da janela → `./gradlew test --tests '*TerminalAuthorizationChecksTest'`.
- Webhook: aviso autenticado da order → a pré-autorização é verificada e fica `AUTHORIZED`; aviso de order desconhecida ou de outro provedor sem efeito, como na E22 → `./gradlew test --tests '*TerminalAuthorizationWebhookTest'`.
- Vencimento: pendente com a janela e a graça passadas e a consulta sem aprovação → `EXPIRED` e um pedido `CANCEL_TERMINAL_AUTHORIZATION` enviado ao falso (`POST …/cancel`, a mesma chave nas repetições; `409` termina `SENT` sem alerta; falha definitiva com alerta); pedido de início nunca enviado → vence sem cancelar; timeout no cancelamento concilia pela consulta da order → `./gradlew test --tests '*TerminalAuthorizationExpiryTest'`.
- Aprovação depois do vencimento → uma linha `DISCREPANCY`/`PROVIDER` em `card_authorization_report`, uma só em consultas repetidas, e a pré-autorização segue `EXPIRED` → mesmo teste.
- Webhook × polling × vencimento concorrentes → uma transição, nenhuma divergência falsa → `./gradlew test --tests '*TerminalAuthorizationConcurrencyTest'`.
- Dado de cartão da resposta: nada além de bandeira, 4 últimos, autorização e id do pagamento no banco; nenhum deles no log nem na trilha (retrato sem NSU, autorização, bandeira nem 4 últimos, como a E19) → `TerminalAuthorizationChecksTest.cardDataNeverStored`.
- ARCHITECTURE §12.2: seção "Pré-autorização Smart POS (M7 E23)" com D1–D11, as alternativas descartadas e os custos aceitos (D5; o rollback da `api` não lê os pedidos com dono pré-autorização nem a `terminal_authorization`); §13: o job do terminal atende também as pré-autorizações.

**Áreas tocadas:** `payments/application/TerminalAuthorizationChecks.kt` (novo); `payments/application/TerminalAuthorizationCancelHandler.kt` (novo, `CANCEL_TERMINAL_AUTHORIZATION`, no molde do `TerminalCancelRequestHandler`); `payments/application/TerminalWebhooks.kt`; `payments/infrastructure/TerminalChecksJob.kt`; `payments/infrastructure/TerminalAuthorizationPersistence.kt`; `payments/domain/CardAuthorization.kt` (aprovação pela consulta); `payments/infrastructure/CardAuthorizationPersistence.kt` (divergência `PROVIDER`); migração `V2026_12_01_1300__add_provider_card_authorization_reports.sql`; `payments/application/PaymentsAudit.kt` (se a trilha pedir entrada nova); `docs/ARCHITECTURE.md`.

**Tamanho:** ~60 min; 9 arquivos de produção.

**Depende de:** Task 1, Task 2.

**Interfaces consumidas:** `TerminalAuthorizationStore`, o dono `cardAuthorizationId` do pedido, `TerminalOperationState.AUTHORIZED`, `TerminalProvider.cancelOperation` (E24).
