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
- **Migrações:** só aditivas ou em duas fases (a versão anterior da `api` continua subindo com elas aplicadas), na pasta `payments`, com versão acima de `V2026_12_01_1100`; o cabeçalho de cada uma registra o custo do rollback (a maior da `main` hoje); se a `main` ganhar migração mais nova antes do merge, o fechamento renumera (cabeçalho do roadmap).
- **Comandos:** `./gradlew build` (gate), `./gradlew test --tests '<classe>'` (verificação da tarefa), `./gradlew ktlintFormat`/`./gradlew lint`. Todo comando de Gradle com `timeout` (verificação da tarefa até 20 min; gate 60 min), `--no-daemon`, `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"` no processo, um Gradle por vez, sem laço de espera.

**Riscos:** dado pessoal ou segredo (dados de cartão vindos da resposta do adquirente: bandeira, 4 últimos, autorização, id do pagamento; RNF-10); migração ou escrita destrutiva de dados (`provider_request`, `card_authorization` e `card_authorization_report` têm linhas em produção: `NOT NULL` retirado, `CHECK`s e gatilho trocados); concorrência (webhook × polling × job de vencimento sobre a mesma pré-autorização; o pedido de início × a conciliação); parsing de entrada externa não confiável (resposta do adquirente no `FAKE_PSP` e corpo do webhook do terminal).

## Decisões do plano

- **D1 — A order de pré-autorização na porta.** `NewTerminalOperation` ganha `capture: TerminalCaptureMode` (`AUTOMATIC`, padrão, ou `MANUAL`); `TerminalOperationStatus` ganha `capture: TerminalCaptureMode`, lido da resposta, e `TerminalOperationState` ganha `AUTHORIZED` (só com `MANUAL`, sempre com o `TerminalPayment`, e **não final**: o invariante passa a `final == (state !in {PENDING, AUTHORIZED})`, porque a order autorizada ainda espera captura ou cancelamento). A venda da E18 continua `AUTOMATIC`, e o fio dela não muda. O KDoc de `startOperation` e a matriz dizem que o adaptador sem captura manual recusa `MANUAL` antes do HTTP (`CAPABILITY_MISSING`), nunca a envia como venda. Alternativas descartadas: um método novo `startAuthorization` (duplicaria o parse e a busca por referência, que servem às duas); um `TerminalProvider` separado para pré-autorização (o adquirente é o mesmo e a order é a mesma).
- **D2 — O fio do `FAKE_PSP` (a API Orders do Point não documenta pré-autorização, conferido em 2026-12-01).** Segue o padrão de captura manual das Orders online do adquirente de referência: no pedido, `capture_mode: "manual"` só quando `MANUAL` (o `AUTOMATIC` não manda o campo); na resposta, `capture_mode` ecoado (ausente = `automatic`). A order `action_required` com `status_detail: waiting_capture` e exatamente um pagamento `action_required`/`waiting_capture` é `AUTHORIZED` **só** com `capture_mode: manual`; qualquer outro `action_required` segue `UNKNOWN_OUTCOME`. As demais situações (`created`/`at_terminal` = `PENDING`, `failed` = `DECLINED`, `canceled`/`expired` = `CANCELED`) valem igual. A order de outro `capture_mode` que o pedido é `UNKNOWN_OUTCOME` na escrita, como outra referência, outro terminal ou outro valor. A E10 confere no adquirente real.
- **D3 — A verificação da venda não aceita order de pré-autorização.** No `TerminalOperationChecks` (E18), a order com `capture: MANUAL` ou `AUTHORIZED` não casa com a intenção (segura como `MISMATCH`, sem pagamento).
- **D4 — O dono do pedido.** `payments.provider_request` ganha `card_authorization_id` (FK para `payments.card_authorization`, anulável, fixo); `payment_intent_id` passa a anulável, com `CHECK (num_nonnulls(payment_intent_id, card_authorization_id) = 1)`; as operações `START_TERMINAL_AUTHORIZATION` e `CANCEL_TERMINAL_AUTHORIZATION` exigem o dono pré-autorização e as quatro antigas exigem a intenção (`CHECK`); um pedido de cada operação nova por pré-autorização (índices únicos parciais). A referência idempotente do início é a referência gerada pelo servidor (`[a-z]{32}`), como na E18. Na entidade, `paymentIntentId: PaymentIntentId?` e `cardAuthorizationId: CardAuthorizationId?`; os usos atuais (cerca de 12) passam a exigir a intenção. Alternativas descartadas: uma tabela de pedidos só para a pré-autorização (duplicaria o envio, o retry, a conciliação e o alerta da E14); dar à pré-autorização uma intenção (contra a E19: só a captura vira pagamento).
- **D5 — A listagem dos pedidos não muda de contrato.** `GET /api/v1/payment-provider-requests` só lista pedidos com intenção (`intentId` segue `required`), e `POST …/{id}/retry`/`dismiss` de um pedido de pré-autorização respondem como pedido inexistente (`404`), sem revelar que existe. O alerta de falha da E14 (`notifications.integration-failure`) vale para eles. É uma **exceção temporária** à regra da §12 ("falha que o retry não resolve fica parada e visível, com reenvio e encerramento manual"), encerrada na E26, que expõe os pedidos com dono pré-autorização por endpoint aditivo próprio, com reenvio e encerramento (item de escopo e critério acrescentados à E26 no roadmap). Custo aceito até lá (§12.2): um pedido da pré-autorização `FAILED` fica só com o alerta; nenhum caminho HTTP chega hoje a `startCardAuthorization` (o chamador é a E04), então não há pedido desses em produção antes dela. Alternativa descartada: `intentId` anulável e `cardAuthorizationId` na resposta atual (quebra o contrato publicado).
- **D6 — O estado da verificação.** Tabela nova `payments.terminal_authorization` (PK e FK `authorization_id`; `terminal_alias`, `terminal_ref`, `next_check_at`, `checks`, `requested_at`, `last_state`, `last_final`, `held_reason`, `created_at`; colunas fixas por gatilho e sem `DELETE`), no molde de `payments.terminal_operation`, com `held_reason` em `MISMATCH`, `UNKNOWN_STATE` e `ORDER_NOT_RECORDED` (o pedido de início `FAILED`/`DISMISSED` com a marca e a order achada, como a E18). Alternativa descartada: generalizar `terminal_operation` (a PK `intent_id` seria trocada numa tabela com linhas em produção). Na `payments.card_authorization`: `mode` aceita `SMART_POS`; coluna nova `provider_payment_id` (`^[A-Z0-9]{1,40}$`, anulável, só no Smart POS); o `terminal_id` do Smart POS é o apelido; o NSU deixa de ser exigido na `AUTHORIZED` do Smart POS (o `CHECK` de aprovação passa a exigir NSU só no TEF e o id do pagamento só no Smart POS).
- **D7 — Validade.** A janela do pedido (o `reportExpiresAt` da E19) é `zeny.payments.smart-pos.intent-validity` (1 a 60 min) ou o `expiresIn` do pedido; a validade da pré-autorização aprovada é a chave nova `zeny.payments.smart-pos.pre-authorization-validity` (`P1D` a `P30D`, padrão `P7D`, como a do TEF), contada do instante da aprovação informado pelo adquirente limitado a `[criação da pré-autorização, agora]` (como a E18 faz com o `approvedAt`); a chave entra em `src/main/resources/application.yaml`, no bloco `smart-pos`.
- **D8 — Vencimento com prova e cancelamento.** Como na E18 e na E24: a pré-autorização pendente com a janela (mais o `zeny.payments.smart-pos.expiry-grace`) passada só vence depois de a consulta mostrar a order não aprovada (ou de o pedido de início não ter saído); ao vencer, grava `EXPIRED` e o pedido `CANCEL_TERMINAL_AUTHORIZATION` na mesma transação, enviado depois do commit e pelo job. A order `AUTHORIZED` achada na janela confirma a pré-autorização, mesmo depois da janela e antes do vencimento gravado. O job `payments-tef-expiry` (E19) passa a vencer só o TEF (`mode = 'TEF'` na busca e recusa do Smart POS em `CardAuthorizations.expire`). Conciliação do `CANCEL_TERMINAL_AUTHORIZATION`: order `CANCELED` = `Found`; `PENDING` ou `AUTHORIZED` = `NotFound` (reenvio com a mesma chave); qualquer outra situação ou falha da consulta = `Ambiguous`. A verificação para na `AUTHORIZED` e na `DECLINED` (a E26 retoma para captura e liberação); depois do `EXPIRED`, segue consultando pela `zeny.payments.smart-pos.late-notice-window`, para achar a aprovação tardia (D9).
- **D9 — Aprovação depois do vencimento.** A order `AUTHORIZED` achada com a pré-autorização já `EXPIRED` (ou `DECLINED`) grava, uma vez por pré-autorização, uma linha em `payments.card_authorization_report` com `kind = PRE_AUTHORIZATION`, `outcome = DISCREPANCY` e `source = PROVIDER` (coluna nova, `CLIENT_REPORT` nas linhas existentes; `reported_by` nulo e NSU anulável só no `PROVIDER`; índice único parcial por pré-autorização e tipo no `PROVIDER`); a pré-autorização não muda, e o pedido de cancelamento do vencimento continua o caminho de desfazer no terminal. A E05 lê essas linhas.
- **D10 — Webhook.** O `TerminalWebhooks` (E22) marca, além das intenções, as pré-autorizações do provedor cujo pedido de início gravou a order do aviso, e as despacha ao mesmo executor; o aviso de order desconhecida continua ignorado sem revelar nada.
- **D11 — `PaymentsApi`.** `startCardAuthorization` aceita `SMART_POS` com `CardAuthorizationRequest.terminal` (o apelido; obrigatório no Smart POS e proibido no TEF, `400 PAYMENT_INTENT_INVALID`); sem provedor de cartão escolhido ou sem conexão, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido fora da configuração, `400 CARD_TERMINAL_UNKNOWN`. `reportCardAuthorizationResult`, `reportCardAuthorizationRelease` e `startCardCapture` numa pré-autorização Smart POS: `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`, antes do `PAYMENT_TEF_NOT_ENABLED` (a captura e a liberação do Smart POS são da E26). `cardAuthorizationTerminal`/`CardAuthorizationTerminalView` (`requestStatus`, `held`, no molde da `TerminalOperationView` da E22) são consumidos pela E26 e pela E04. Nenhum endpoint HTTP novo nesta etapa.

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
5. **Os pedidos da pré-autorização fora da API de pedidos:** a listagem não os mostra e `retry`/`dismiss` pelo id deles dá `404`, sem quebrar a serialização da página (Task 1, `PaymentProviderRequestsApiTest.authorizationRequestsHidden`).
6. **Webhook de outro provedor:** a credencial do realm `payments-webhook` continua conferida antes de marcar qualquer pré-autorização (Task 3, `TerminalAuthorizationWebhookTest`).

---


## Revisão de arquitetura

- **Veredito:** aprovado com notas, rodada 0 (`revisor-arquitetura`, opus, `aa0318f42ebcca1d1`), 0 Crítico, 10 Importantes e 8 Menores, todos aplicados no plano sem re-revisão.
- Importantes aplicados: I1 (D5 é exceção temporária à §12, encerrada na E26, que ganhou o item de escopo e o critério dos pedidos com dono pré-autorização expostos com reenvio e encerramento); I2 (o `payments-tef-expiry` vence só o TEF: critério na Task 2); I3 (`AUTHORIZED` não final; conciliação do cancelamento fixada na D8; a verificação para na `AUTHORIZED`/`DECLINED` e segue pela `late-notice-window` depois do `EXPIRED`); I4 (reenvio do início só com a pré-autorização `PENDING` na janela; `ORDER_NOT_RECORDED`); I5 (texto da D2); I6 (adaptador sem captura manual recusa `MANUAL` antes do HTTP); I7 (o dono do pedido foi para a Task 1: Task 1 ~11 arquivos, Task 2 ~9); I8 (`Riscos:` com migração); I9 (comandos dos critérios de documentação); I10 (consumidor e critério de `cardAuthorizationTerminal`).
- Menores aplicados: alternativa descartada da tabela nova (D6); validade pelo `approvedAt` limitado (D7); chave no `application.yaml`; custo do rollback no cabeçalho das migrações e na §12.2; ordem do `422` na D11; enfileiramento do cancelamento nas áreas da Task 3; a conferência da credencial do webhook como item 6 do Review Focus (sem levar autenticação a `Riscos:`: a etapa não muda a autenticação, só o que se marca depois dela).
- Nota: a maior migração da `main` é `V2026_12_01_1100` (conferido pelo orquestrador com `git ls-tree main`).

---

### Task 1: Pré-autorização na porta do terminal, no `FAKE_PSP` e o dono do pedido

**Objetivo:** a porta `TerminalProvider` passa a criar, ler e buscar a order de pré-autorização (D1, D2), o `FAKE_PSP` fala o fio dela e a verificação da venda recusa a order de pré-autorização (D3); o pedido ao provedor ganha o dono pré-autorização e as duas operações novas (D4), fora da API de pedidos (D5); a matriz registra o que o adquirente de referência documenta.

**Critérios de aceite:**
- `startOperation` com `capture = MANUAL` manda `capture_mode: "manual"` e lê a order `AUTHORIZED` (não final) com o `TerminalPayment`; com `AUTOMATIC`, o corpo enviado é o da E18 → `./gradlew test --tests '*FakePspTerminalAuthorizationWireTest' --tests '*FakePspTerminalWireTest'`.
- `action_required`/`waiting_capture` sem `capture_mode: manual`, `action_required` com outro `status_detail`, dois pagamentos, ou o `capture_mode` diferente do pedido na escrita → `UNKNOWN_OUTCOME`; `first_digits` nunca lido → mesmo teste.
- `cancelOperation` numa order `AUTHORIZED` do falso devolve a order `CANCELED` → `FakePspTerminalAuthorizationWireTest`.
- A verificação da venda que acha order `MANUAL` ou `AUTHORIZED` segura a intenção como `MISMATCH`, sem pagamento nem `PaymentSucceeded` → `./gradlew test --tests '*TerminalOperationCaptureModeMismatchTest'`.
- Invariantes de `TerminalOperationStatus` (`AUTHORIZED` só com `MANUAL`, com pagamento e não final) → `./gradlew test --tests '*TerminalOperationStatusTest'`.
- Migração `V2026_12_01_1200__allow_card_authorization_provider_requests.sql` sobre linhas existentes: os pedidos antigos continuam válidos; o `CHECK` de dono recusa nenhum e os dois donos; operação nova com intenção, e operação antiga com pré-autorização, recusadas; um pedido de cada operação nova por pré-autorização → `./gradlew test --tests '*ProviderRequestAuthorizationOwnerMigrationTest'`.
- Os usos atuais do pedido (handlers da E14, E18, E24, alertas) seguem verdes com `paymentIntentId` anulável → `./gradlew test --tests '*PaymentRequest*' --tests '*TerminalCancel*' --tests '*TerminalOperation*'`.
- Listagem sem os pedidos com dono pré-autorização e `retry`/`dismiss` deles → `404` → `./gradlew test --tests '*PaymentProviderRequestsApiTest'`.
- `grep -n 'capture_mode' docs/payments/provider-port-matrix.md` mostra a linha da pré-autorização (D2), a nota de que a API Orders do Point não documenta pré-autorização nem captura manual (conferido em 2026-12-01), a recusa do `MANUAL` pelo adaptador sem captura manual (D1) e que a E10 confere.

**Áreas tocadas:** `payments/application/PaymentProviders.kt`, `payments/infrastructure/fake/FakePspTerminalWire.kt`, `payments/infrastructure/fake/FakePspPaymentProvider.kt`, `payments/application/TerminalOperationChecks.kt`, migração `V2026_12_01_1200__allow_card_authorization_provider_requests.sql`, `payments/domain/PaymentProviderRequest.kt`, `payments/infrastructure/PaymentProviderRequestPersistence.kt`, `payments/application/PaymentRequests.kt` (filtro e `404`), `payments/application/ProviderRequestHandlers.kt`, `payments/application/TerminalOperationRequestHandler.kt`, `payments/application/TerminalCancelRequestHandler.kt`, `payments/application/PaymentRequestAlerts.kt`; testes em `src/test/kotlin/com/zeny/hotel/payments/`; `docs/payments/provider-port-matrix.md`.

**Tamanho:** ~60 min; ~11 arquivos de produção (a migração e mudanças de uma linha nos handlers contam).

**Depende de:** nenhuma.

**Interfaces produzidas:** `TerminalCaptureMode`, `NewTerminalOperation.capture`, `TerminalOperationStatus.capture`, `TerminalOperationState.AUTHORIZED`; `ProviderRequestOperation.START_TERMINAL_AUTHORIZATION` e `CANCEL_TERMINAL_AUTHORIZATION`; `PaymentProviderRequest.paymentIntentId: PaymentIntentId?` e `cardAuthorizationId: CardAuthorizationId?`; no store dos pedidos, a busca por pré-autorização e operação (`findByAuthorization(id, operation)`), no molde de `findByIntent`.

### Task 2: Pré-autorização Smart POS iniciada e enviada pelos pedidos

**Objetivo:** `startCardAuthorization` no modo `SMART_POS` grava a pré-autorização `PENDING`, a `payments.terminal_authorization` e o pedido `START_TERMINAL_AUTHORIZATION` (D6, D7, D11); `sendCardAuthorization` envia pelo `PaymentRequestSender` da E14, com o resultado incerto conciliado pela busca por referência; o job do TEF deixa de vencer o Smart POS (D8).

**Critérios de aceite:**
- Início Smart POS grava `PENDING` com o apelido e a janela; recusas da D11 (terminal ausente ou no TEF, provedor sem conexão, apelido desconhecido) sem gravar nada; o TEF da E19 segue igual → `./gradlew test --tests '*CardAuthorizationSmartPosStartTest' --tests '*CardAuthorizationStartTest'`.
- O `payments-tef-expiry` não vence a pré-autorização Smart POS pendente de janela passada, e `CardAuthorizations.expire` a recusa → `./gradlew test --tests '*CardAuthorizationSmartPosStartTest' --tests '*CardAuthorizationExpiryTest'`.
- Envio cria uma order `MANUAL` no falso com a referência do pedido como `external_reference` e chave idempotente; repetir o envio não cria segunda order; timeout na criação concilia pela busca: achou a order que casa = `SENT`; nenhuma e a pré-autorização `PENDING` na janela = reenvio com a mesma chave; nenhuma fora disso = `UNKNOWN_OUTCOME` com a marca; order que não casa em terminal, valor ou `capture_mode` = segura → `./gradlew test --tests '*TerminalAuthorizationRequestTest'`.
- `cardAuthorizationTerminal` devolve o apelido, o `requestStatus` do pedido de início e `held`; no TEF, `null` → mesmo teste.
- `reportCardAuthorizationResult`, `reportCardAuthorizationRelease` e `startCardCapture` numa pré-autorização Smart POS → `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`, antes do `PAYMENT_TEF_NOT_ENABLED` → mesmo teste.
- Migração `V2026_12_01_1300__create_terminal_authorizations.sql` sobre linhas existentes (pré-autorizações TEF continuam válidas; `SMART_POS` aceito; NSU exigido só no TEF e id do pagamento só no Smart POS; colunas fixas e sem `DELETE` na tabela nova) → `./gradlew test --tests '*TerminalAuthorizationMigrationTest'`.
- `./gradlew test --tests 'com.zeny.hotel.ModularityTest'` verde, sem aresta nova; `./gradlew checkOpenApi` verde (sem diff, ou só o `x-extensible-enum` que crescer, regenerado por `updateOpenApi`).

**Áreas tocadas:** migração `V2026_12_01_1300__create_terminal_authorizations.sql`; `payments/PaymentsApi.kt`; `payments/domain/CardAuthorization.kt`; `payments/application/CardAuthorizations.kt`; `payments/application/PaymentRequestRecorder.kt`; `payments/application/TerminalAuthorizationRequestHandler.kt` (novo, `START_TERMINAL_AUTHORIZATION`); `payments/infrastructure/CardAuthorizationPersistence.kt` (inclui o filtro `mode = 'TEF'` do vencimento); `payments/infrastructure/TerminalAuthorizationPersistence.kt` (novo); `payments/infrastructure/PaymentsProperties.kt` e `src/main/resources/application.yaml` (D7).

**Tamanho:** ~55 min; ~9 arquivos de produção.

**Depende de:** Task 1.

**Interfaces produzidas:** `CardAuthorizationRequest.terminal`, `sendCardAuthorization`, `cardAuthorizationTerminal`, `CardAuthorizationTerminalView`; `TerminalAuthorizationStore` (persistência da `terminal_authorization`, com `markRequested(code, orderId, now): List<CardAuthorizationId>` e a lista das devidas, usada pela Task 3).

### Task 3: Verificação pela consulta, webhook e vencimento com a order cancelada

**Objetivo:** a pré-autorização Smart POS fica `AUTHORIZED` (com validade, bandeira, 4 últimos, autorização e id do pagamento) ou `DECLINED` só pela consulta, por polling e por webhook (D10); a pendente vencida tem a order cancelada no terminal pelo pedido `CANCEL_TERMINAL_AUTHORIZATION` (D8), com o resultado incerto conciliado pela consulta; a aprovação achada depois vira divergência (D9).

**Critérios de aceite:**
- Polling: order `AUTHORIZED` no falso → `AUTHORIZED` com `validUntil` = aprovação limitada + `pre-authorization-validity`; `failed` → `DECLINED`; nos dois, a verificação para; `PENDING` reagenda pela cadência de 30 s a 30 min; order que não casa (referência, terminal, valor, `capture_mode`, ou venda `APPROVED`) segura como `MISMATCH`; situação desconhecida segura como `UNKNOWN_STATE` só no fim da janela; pedido de início `FAILED` com a marca e order achada segura como `ORDER_NOT_RECORDED` → `./gradlew test --tests '*TerminalAuthorizationChecksTest'`.
- Webhook: aviso autenticado da order → a pré-autorização é verificada e fica `AUTHORIZED`; aviso de order desconhecida ou de outro provedor sem efeito, com a credencial conferida antes de marcar, como na E22 → `./gradlew test --tests '*TerminalAuthorizationWebhookTest'`.
- Vencimento: pendente com a janela e a graça passadas e a consulta sem aprovação → `EXPIRED` e um pedido `CANCEL_TERMINAL_AUTHORIZATION` enviado ao falso (`POST …/cancel`, a mesma chave nas repetições; `409` termina `SENT` sem alerta; falha definitiva com alerta); pedido de início nunca enviado → vence sem cancelar; conciliação do cancelamento: `CANCELED` = `Found`, `PENDING` ou `AUTHORIZED` = reenvio com a mesma chave, falha da consulta = `Ambiguous` → `./gradlew test --tests '*TerminalAuthorizationExpiryTest'`.
- Aprovação depois do vencimento (consultas pela `late-notice-window`) → uma linha `DISCREPANCY`/`PROVIDER` em `card_authorization_report`, uma só em consultas repetidas, e a pré-autorização segue `EXPIRED` → mesmo teste.
- Webhook × polling × vencimento concorrentes → uma transição, nenhuma divergência falsa → `./gradlew test --tests '*TerminalAuthorizationConcurrencyTest'`.
- Dado de cartão da resposta: nada além de bandeira, 4 últimos, autorização e id do pagamento no banco; nenhum deles no log nem na trilha (retrato sem NSU, autorização, bandeira nem 4 últimos, como a E19) → `TerminalAuthorizationChecksTest.cardDataNeverStored`.
- Migração `V2026_12_01_1400__add_provider_card_authorization_reports.sql` sobre reportes existentes (`source = CLIENT_REPORT`; `reported_by` nulo e NSU anulável só no `PROVIDER`; uma divergência `PROVIDER` por pré-autorização e tipo) → `./gradlew test --tests '*ProviderCardAuthorizationReportMigrationTest'`.
- `grep -n 'Pré-autorização Smart POS (M7 E23)' docs/ARCHITECTURE.md` acha a seção da §12.2 com D1–D11, as alternativas descartadas e os custos aceitos (D5 temporária até a E26; o rollback da `api` não lê os pedidos com dono pré-autorização nem a `terminal_authorization`, e o `payments-tef-expiry` dela venceria Smart POS sem cancelar a order); a §13 diz que o job do terminal atende também as pré-autorizações.

**Áreas tocadas:** `payments/application/TerminalAuthorizationChecks.kt` (novo); `payments/application/TerminalAuthorizationCancelHandler.kt` (novo, `CANCEL_TERMINAL_AUTHORIZATION`); `payments/application/TerminalWebhooks.kt`; `payments/infrastructure/TerminalChecksJob.kt`; `payments/infrastructure/TerminalAuthorizationPersistence.kt`; `payments/domain/CardAuthorization.kt` (aprovação pela consulta); `payments/infrastructure/CardAuthorizationPersistence.kt` (divergência `PROVIDER`); `payments/application/PaymentRequests.kt` ou o store (enfileirar o cancelamento); migração `V2026_12_01_1400__add_provider_card_authorization_reports.sql`; `payments/application/PaymentsAudit.kt` (se a trilha pedir entrada nova); `docs/ARCHITECTURE.md`.

**Tamanho:** ~60 min; ~10 arquivos de produção.

**Depende de:** Task 1, Task 2.

**Interfaces consumidas:** `TerminalAuthorizationStore`, o dono `cardAuthorizationId` e `findByAuthorization` do pedido, `TerminalOperationState.AUTHORIZED`, `TerminalProvider.cancelOperation` (E24).
