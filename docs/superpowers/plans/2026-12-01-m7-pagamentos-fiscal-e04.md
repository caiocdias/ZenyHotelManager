# M7 E04 — Caução por cartão integrada na conta — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical; o passo a passo fica com o implementador (TDD).

**Goal:** a conta pede a caução por cartão integrada (TEF ou Smart POS) como pré-autorização do `payments` (E19, E23), recebe o reporte TEF, captura total ou parcialmente com o capturado registrado como recebimento no turno da H4 (ou "a alocar") e libera sem captura, com o reembolso do capturado sob aprovação.

**Architecture:** um recurso novo do `billing`, o **pedido de caução integrada** (`billing.card_authorization_request`, imutável), liga a conta à pré-autorização do `payments` pelo id; a situação, os valores e os dados do cartão são sempre lidos do `payments`, nunca espelhados. A captura reaproveita o **pedido de recebimento** da E15/E03/E22: a intenção de captura (`PaymentsApi.startCardCapture`) vira um `ReceiptRequest` de cartão, confirmado pelo `PaymentSucceededListener` que já existe (regra H4, "a alocar"), e o reporte TEF da captura é o `card-result` do pedido de recebimento. A caução manual do M3 (`billing.card_pre_authorization`) não muda.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1 (`Scenario`), Flyway 12, PostgreSQL 18 (Testcontainers 2), WireMock (`FakePspTestServer`) para o Smart POS, os testes de `billing` e `payments` como estão.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`, seção "E04 — Caução por cartão integrada na conta" (cópia em `etapa.md` do workspace), H4, H14, H21, e os handoffs da E15, E17, E19, E22, E23, E25 e E26 no mesmo arquivo; SPEC RF-CTA-08 e RF-CTA-15; ARCHITECTURE §3.1, §7 (convenções de API, idempotência), §12.2 ("Recebimento Pix na conta (M7 E15)", "Reembolso integrado (M7 E17)", "Cartão TEF (M7 E03)", "Smart POS na conta (M7 E22)", "Pré-autorização TEF (M7 E19)", "Pré-autorização Smart POS (M7 E23)", "Captura e liberação Smart POS (M7 E26)", "Estorno TEF (M7 E25)").

## Global Constraints

- **PCI-DSS (RNF-10):** o servidor nunca recebe nem grava número de cartão ou CVV. Só token, bandeira, 4 últimos dígitos, NSU e autorização. DTOs e logs rejeitam/mascaram qualquer campo parecido com PAN (todo texto dos reportes com `@NoCardNumber`, E21).
- **Imutabilidade (RN-03):** pagamentos e estornos não são editados nem excluídos; correções são novas linhas. O pedido de caução integrada é imutável (sem `UPDATE` nem `DELETE`).
- **Grafo de módulos (ARCHITECTURE §3.1):** `payments` não chama `billing`; o `billing` reage ao pagamento escutando `PaymentSucceeded`. A aresta `billing → payments` já existe; nenhuma aresta nova (`ModularityTest` sem mudança).
- **Idempotência:** todo POST com efeito financeiro ou externo exige `Idempotency-Key` (`@Idempotent`); os reportes TEF são idempotentes por terminal + NSU no `payments`.
- **Resultado incerto (ARCHITECTURE §12):** nada sai para o provedor dentro da transação: o envio Smart POS (`sendCardAuthorization`, `sendCardCapture`, `sendCardAuthorizationRelease`) só depois que a transação do serviço retorna, nunca num `afterCommit`, e nunca vira `500` nem solta a `Idempotency-Key` (como `ReceiptRequestCharges.send`).
- **Trava da data operacional (RF-FEC-05):** o pagamento confirmado passa pela trava do `billing` (`BillingOperations.stamp`), como todo recebimento.
- **Contrato:** enum de resposta que cresce sai como `x-extensible-enum`; `required` em todo campo exigido; entrada estrita (M6 E20/E21); sem `DELETE`; `api/openapi.yaml` regenerado por `./gradlew updateOpenApi` e sem *breaking change* (`.github/scripts/check-api-breaking.sh main` sem `ERR`). Nenhuma biblioteca nova.
- **Arredondamento:** só a função única de `Money`; o `billing` não calcula sobra nem limite (são do `payments`).
- **Migrações:** só aditivas, na pasta `billing`, com versão acima de `V2026_12_01_1500` (a maior da `main` e da branch hoje); o cabeçalho registra o custo do rollback.
- **Comandos:** `./gradlew build` (gate), `./gradlew test --tests '<classe>'` (verificação da tarefa), `./gradlew ktlintFormat`/`./gradlew lint`. Todo comando de Gradle com `timeout` (verificação da tarefa até 20 min: `timeout 1200`), `--no-daemon`, `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"` no processo, um Gradle por vez, sem laço de espera. A verificação da tarefa substitui a suíte inteira.
- **Brain:** antes de mexer, leia a nota `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` e as capturas pendentes da E15, E17, E19, E22, E23, E25 e E26 que o hook lista.

**Riscos:** autenticação ou autorização (sete endpoints novos sob `billing.payments.receive` e `billing.folios.read`); cálculo de valor monetário (a captura parcial e o recebimento do capturado, uma vez só); concorrência (captura × liberação × reporte × confirmação pelo `PaymentSucceeded` sobre a mesma caução e a mesma conta); parsing de entrada externa não confiável (os reportes TEF do cliente, com a guarda de PAN).

## Decisões do plano

- **D1 — O pedido de caução integrada.** Tabela nova `billing.card_authorization_request` (migração `billing/V2026_12_01_1600__create_card_authorization_requests.sql`): `id` (PK, UUIDv7), `folio_id` (FK `billing.folio`), `card_authorization_id` (UUID único, opaco, do `payments`), `amount` (`NUMERIC(14,2)`, `CHECK` de 0,01 a 1.000.000,00), `requested_by`, `requested_at`; gatilhos que recusam `UPDATE` e `DELETE` (como as tabelas *append-only* do `billing`); índice `(folio_id, id)`. Situação, validade, valores capturado e liberado, dados do cartão e envio Smart POS vêm do `payments` na leitura (`cardAuthorization`, `cardAuthorizationTerminal`). Finalidade nova `BillingPreAuthorizationIntents.FOLIO_PRE_AUTHORIZATION = PaymentPurpose("billing.folio-pre-authorization")`, destino `FOLIO_TARGET` + id da conta. **Descartadas:** colunas anuláveis e `card_authorization_id` na `billing.card_pre_authorization` (troca `CHECK`s e gatilho de uma tabela com linhas em produção e duplica a situação do `payments`); ler só do `payments` sem linha no `billing` (o `payments` não lista por destino nem confere a conta).
- **D2 — Pedir e ler.** `POST /api/v1/folios/{folioId}/card-authorization-requests` (`requestCardAuthorization`, `@Idempotent`, `billing.payments.receive`): corpo `amount` (obrigatório), `card: {mode: TEF|SMART_POS, terminal?}` (obrigatório; `terminal` obrigatório no Smart POS e proibido no TEF, `400 VALIDATION_FAILED` em `card.terminal`, como no pedido de recebimento) e `expiresInMinutes?` (janela do reporte, 1 a 60). Trava a conta (inexistente `404 FOLIO_NOT_FOUND`, encerrada `409 FOLIO_CLOSED`); **não exige turno** (como a caução manual); chama `startCardAuthorization` e grava o pedido; as recusas do `payments` passam como estão (`422 PAYMENT_TEF_NOT_ENABLED`, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`, `400 CARD_TERMINAL_UNKNOWN`, `400 PAYMENT_INTENT_INVALID`). No Smart POS, `sendCardAuthorization` depois da transação. `201` com `Location`. `GET …/card-authorization-requests` (lista da conta, por id) e `GET …/card-authorization-requests/{id}` com `billing.folios.read`; de outra conta ou inexistente, `404 CARD_AUTHORIZATION_REQUEST_NOT_FOUND`. Resposta `CardAuthorizationRequestResponse`: `id`, `folioId`, `amount`, `status` (`x-extensible-enum`: `PENDING`, `AUTHORIZED`, `DECLINED`, `EXPIRED`, `CAPTURED`, `RELEASED`), `mode`, `terminal` (o `terminalId` do TEF ou o apelido do Smart POS; nulo no TEF antes do reporte), `reportExpiresAt`, `validUntil?`, `capturedAmount`, `releasedAmount`, `captureReceiptRequestId?` (o pedido de recebimento da captura mais recente, D4), `acquirer?`, `nsu?`, `authorizationCode?`, `brand?`, `last4?`, só no Smart POS `requestStatus`, `held` e `releaseStatus?`, e `requestedBy`, `requestedAt`. Nunca o id da pré-autorização do `payments`, a referência idempotente nem o id da order.
- **D3 — Reportes TEF pela conta.** `POST …/{id}/card-result` (a pré-autorização) e `POST …/{id}/release-result` (a liberação), `@Idempotent`, `billing.payments.receive`, corpo igual ao `card-result` do pedido de recebimento (o mesmo DTO, com `@NoCardNumber`), resposta `{outcome}` (`RECORDED`, `DISCREPANCY`, `DECLINED`, `x-extensible-enum`); chamam `reportCardAuthorizationResult` e `reportCardAuthorizationRelease`. Não conferem a conta aberta nem o turno (o terminal já agiu). Pedido Smart POS: `409 CARD_AUTHORIZATION_REQUEST_NOT_TEF`, sem chamar o `payments` (como o `RECEIPT_REQUEST_NOT_TEF` da E22). O OpenAPI de cada um traz o contrato de duas fases por `code`, exaustivo, copiado da §12.2 "Pré-autorização TEF (M7 E19)" (o `409 CARD_REPORT_CONFLICT`: **não desfazer**; na liberação, `DISCREPANCY` = nada a desfazer) mais o `409 CARD_AUTHORIZATION_REQUEST_NOT_TEF` (não confirmar, escalar) e o `404` (desfazer).
- **D4 — Captura pela conta.** `POST …/{id}/capture` (`captureCardAuthorization`, `@Idempotent`, `billing.payments.receive`), corpo `amount` (obrigatório). Na ordem das travas dos pagamentos: o turno aberto de quem captura (`422 CASHIER_SHIFT_REQUIRED`), a conta aberta (`409 FOLIO_CLOSED`), o pedido de caução da conta; então `startCardCapture(cardAuthorizationId, amount, BillingPreAuthorizationIntents.FOLIO_CAPTURE)` e um `ReceiptRequest` de `CREDIT_CARD` com a intenção de captura (`deposit = false`, o turno e o usuário). As recusas do `payments` passam como estão (`422 CARD_AUTHORIZATION_EXPIRED`, `409 CARD_AUTHORIZATION_NOT_ACTIVE`, `409 CARD_CAPTURE_IN_PROGRESS`, `409 CARD_RELEASE_IN_PROGRESS`, `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED`, `400 PAYMENT_INTENT_INVALID`, `422 PAYMENT_TEF_NOT_ENABLED`, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`), sem gravar nada. No Smart POS, `sendCardCapture` depois da transação. `201` com o `ReceiptRequestResponse` e `Location` do pedido de recebimento. A confirmação é a que já existe (`PaymentSucceededListener` → `ReceiptRequestService.confirm`, H4 ou "a alocar"); o TEF reporta a captura em `POST /folios/{folioId}/receipt-requests/{rid}/card-result`. O pedido de recebimento passa a tirar o **modo do cartão da intenção** (o provedor `TEF` ou não), e não da existência de uma operação de terminal: a captura Smart POS (que não tem `terminalOperation`) mostra `card.mode = SMART_POS` e o `card-result` dela é `409 RECEIPT_REQUEST_NOT_TEF`; `card.requestStatus` e `held` ficam nulos nesse pedido (o envio e a retenção aparecem no pedido de caução). O `Payment` do capturado não leva `preAuthorizationId` (que aponta para a caução manual); o vínculo é pedido de caução → `captureIntentId` → pedido de recebimento → pagamento. Os testes de `billing.report_*` que contam captura de caução pelo `pre_authorization_id` são conferidos e o resultado vai ao relatório.
- **D5 — Liberação sem captura.** `POST …/{id}/release` (`releaseCardAuthorization`, `@Idempotent`, `billing.payments.receive`): sem turno, vale com a conta encerrada (como a caução manual); chama `releaseCardAuthorization` e, depois da transação, `sendCardAuthorizationRelease`; devolve o pedido de caução relido. No TEF, o `payments` responde `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` (o TEF usa `release-result`); as demais recusas passam como estão (`409 CARD_AUTHORIZATION_NOT_ACTIVE`, `409 CARD_CAPTURE_IN_PROGRESS`, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`).
- **D6 — Trilha.** `BillingAudit`: `billing.card-authorization-request.create` (retrato sem dados de cartão), `…report`, `…capture`, `…release` e `…release-report` como ações `@Audited`; nada de NSU, autorização, bandeira ou 4 últimos na trilha (só se existem), como `Payment.auditState`.
- **D7 — Reembolso do capturado (RF-CTA-15).** Sem código novo esperado: o recebimento da captura segue o caminho que o `refundSupport` da intenção de captura der (pedido de reembolso integrado da E17/E24/E25 ou o `/refund` manual pela H14 c), ambos com aprovação. Um teste prova, para o recebimento de uma caução TEF capturada: sem aprovação `403 APPROVAL_REQUIRED`; com aprovação, uma linha nova de reembolso, auditada, e o pagamento original intacto. Se o caminho não existir, é achado, não remendo.
- **D8 — `BillingApi` sem mudança.** O check-in e o check-out (E27) e a renovação (E28) acrescentam o que precisarem.
- **D9 — Documentação.** ARCHITECTURE §12.2 ganha "Caução integrada na conta (M7 E04)" com D1 a D7, as alternativas descartadas e os custos aceitos: (a) duas cauções na conta (a manual e a integrada) em recursos separados até a E27; (b) o pagamento capturado sem `preAuthorizationId`; (c) no Smart POS, o pedido de recebimento da captura sem `requestStatus`/`held`; (d) o rollback da `api` para a versão anterior deixa a tabela nova sem leitor (só aditiva).

## Interfaces

`billing` (novos, `application/CardAuthorizationRequestService.kt` e `domain/CardAuthorizationRequest.kt`):

```kotlin
@JvmInline value class CardAuthorizationRequestId(override val value: UUID) : TypedId
fun request(folioId: FolioId, amount: Money, card: CardMode, terminal: String?, expiresInMinutes: Int?): CardAuthorizationRequestView
fun get(folioId: FolioId, id: CardAuthorizationRequestId): CardAuthorizationRequestView
fun list(folioId: FolioId): List<CardAuthorizationRequestView>
fun reportAuthorization(folioId: FolioId, id: CardAuthorizationRequestId, report: CardReport): CardReportOutcome      // Task 1
fun capture(folioId: FolioId, id: CardAuthorizationRequestId, amount: Money): ReceiptRequestView                      // Task 2
fun release(folioId: FolioId, id: CardAuthorizationRequestId): CardAuthorizationRequestView                           // Task 3
fun reportRelease(folioId: FolioId, id: CardAuthorizationRequestId, report: CardReport): CardReportOutcome            // Task 3
// BillingErrorCodes: CARD_AUTHORIZATION_REQUEST_NOT_FOUND (404), CARD_AUTHORIZATION_REQUEST_NOT_TEF (409)
// BillingPreAuthorizationIntents.FOLIO_PRE_AUTHORIZATION
```

Envio depois da transação: um componente `CardAuthorizationRequestSending` (no molde de `ReceiptRequestCharges`) com `sendAuthorization(view)`, `sendCapture(receipt)` e `sendRelease(view)`, chamados pelo controller.

`ReceiptRequestService` (Task 2): uma criação a partir de uma intenção de captura já iniciada, `fun requestCapture(folio, shift, userId, intentId: PaymentIntentId, amount: Money): ReceiptRequest` (interna, na transação de quem chama), e o modo do cartão lido da intenção.

## Review Focus

1. **Captura confirmada duas vezes** (webhook e polling no Smart POS, ou reporte TEF repetido): um só `Payment` na conta, com o valor capturado (Task 2, `CardAuthorizationCaptureFlowTest`).
2. **Captura parcial:** 300,00 de 500,00 → recebimento de 300,00 no turno de quem pediu, `capturedAmount` 300,00 e `releasedAmount` 200,00 na leitura do pedido de caução; acima do pré-autorizado `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED` sem pedido de recebimento gravado (Task 2).
3. **Pedido de caução de outra conta:** todo endpoint `…/{id}` com o `folioId` errado responde `404 CARD_AUTHORIZATION_REQUEST_NOT_FOUND`, sem chamar o `payments` (Tasks 1 a 3).
4. **Captura e liberação ao mesmo tempo:** termina `CAPTURED` ou `RELEASED`, nunca as duas, e a segunda recebe o `409` do `payments`; nenhum pedido de recebimento órfão fica gravado da captura recusada (Task 3, `CardAuthorizationReleaseTest`).
5. **Número de cartão no reporte TEF:** `nsu`, `authorizationCode`, `terminalId` ou `acquirer` com cara de PAN → `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, sem nada gravado (Task 1).

---

### Task 1: Pedido de caução integrada na conta, leitura e reporte TEF da pré-autorização

**Objetivo:** a conta pede a caução por cartão integrada (TEF ou Smart POS) e a lê com a situação do `payments`; o TEF reporta a pré-autorização pela conta no contrato de duas fases (D1, D2, D3, D6).

**Critérios de aceite:**

- `CardAuthorizationRequestMigrationTest`: a tabela recusa `UPDATE` e `DELETE`, valor fora de 0,01 a 1.000.000,00 e `card_authorization_id` repetido.
- `CardAuthorizationRequestsApiTest` (`@IntegrationTest`, `Scenario` onde houver evento): TEF → `201`, `status = PENDING`, `mode = TEF`, `Location`; `card-result` aprovado → `200 RECORDED` e a leitura `AUTHORIZED` com `validUntil`, `brand`, `last4`; repetido → o mesmo `outcome`; recusado → `DECLINED`; PAN em `nsu` → `400 CARD_NUMBER_NOT_ACCEPTED` sem eco; conta encerrada no pedido → `409 FOLIO_CLOSED`; sem `billing.payments.receive` → `403`; leitura sem `billing.folios.read` → `403`; `{id}` de outra conta → `404 CARD_AUTHORIZATION_REQUEST_NOT_FOUND`; `terminal` no TEF ou ausente no Smart POS → `400 VALIDATION_FAILED` em `card.terminal`; a resposta nunca traz o id da pré-autorização do `payments`.
- `CardAuthorizationRequestSmartPosTest` (`FakePspTestServer`): Smart POS → `201` com `requestStatus` enviado, a order sai só depois da transação (com o provedor fora do ar: `201` e `requestStatus = PENDING`, sem `500`); a verificação aprova e a leitura fica `AUTHORIZED`; `card-result` no pedido Smart POS → `409 CARD_AUTHORIZATION_REQUEST_NOT_TEF` sem chamar o `payments`.
- `timeout 1200 ./gradlew test --tests '*CardAuthorizationRequest*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon` passa; `./gradlew updateOpenApi` regrava o contrato só com acréscimos.

**Áreas tocadas:** migração `billing/V2026_12_01_1600__create_card_authorization_requests.sql`; `billing/domain/CardAuthorizationRequest.kt` (novo); `billing/infrastructure/JdbcCardAuthorizationRequests.kt` (novo); `billing/application/CardAuthorizationRequestService.kt` (novo, com o envio depois da transação); `billing/application/CardPreAuthorizationService.kt` (a finalidade nova em `BillingPreAuthorizationIntents`); `billing/web/CardAuthorizationRequestsController.kt` e `billing/web/CardAuthorizationRequestDtos.kt` (novos); `billing/BillingErrorCodes.kt`; `billing/application/BillingAudit.kt` (ou onde as ações vivem); `api/openapi.yaml`.

**Tamanho:** ~60 min; ~9 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces produzidas:** `CardAuthorizationRequestId`, `CardAuthorizationRequest`, o store JDBC, `CardAuthorizationRequestService.request/get/list/reportAuthorization`, `CardAuthorizationRequestView`, `CardAuthorizationRequestResponse`, o componente de envio, `CARD_AUTHORIZATION_REQUEST_NOT_FOUND`, `CARD_AUTHORIZATION_REQUEST_NOT_TEF`.

### Task 2: Captura pela conta com o recebimento no turno

**Objetivo:** a captura total ou parcial da caução integrada vira um pedido de recebimento de cartão confirmado pelo `PaymentSucceeded`, uma vez só, no turno da H4 ou "a alocar" (D4).

**Critérios de aceite:**

- `CardAuthorizationCaptureFlowTest` (`@IntegrationTest`, `Scenario`): TEF 500,00 autorizada; `capture` 300,00 → `201` com o pedido de recebimento `AWAITING_PAYMENT`, `card.mode = TEF`; `card-result` da captura no pedido de recebimento aprovado → `RECORDED`, um `Payment` `CREDIT_CARD` de 300,00 no turno de quem pediu, com NSU e autorização da captura; o pedido de caução lê `CAPTURED`, `capturedAmount` 300,00, `releasedAmount` 200,00 e `captureReceiptRequestId`; reporte repetido → um só pagamento; captura total → `releasedAmount` 0,00; 500,01 → `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED` sem pedido de recebimento; sem turno aberto → `422 CASHIER_SHIFT_REQUIRED` sem chamar o `payments`; turno de quem pediu fechado antes da confirmação → "a alocar" (H4); segunda captura com a primeira pendente → `409 CARD_CAPTURE_IN_PROGRESS`.
- `CardAuthorizationCaptureSmartPosTest` (`FakePspTestServer`): captura parcial Smart POS → o pedido de recebimento com `card.mode = SMART_POS`; a captura sai só depois da transação; a verificação (polling) e o webhook do terminal confirmam → um só `Payment` de 300,00; `card-result` nesse pedido → `409 RECEIPT_REQUEST_NOT_TEF`.
- Os testes existentes de pedido de recebimento TEF e Smart POS (E03, E22) continuam passando com o modo tirado da intenção.
- `timeout 1200 ./gradlew test --tests '*CardAuthorizationCapture*' --tests '*ReceiptRequest*' --tests '*CardAuthorizationRequest*' --no-daemon` passa; `./gradlew updateOpenApi` só com acréscimos.

**Áreas tocadas:** `billing/application/CardAuthorizationRequestService.kt` (`capture`); `billing/application/ReceiptRequestService.kt` (`requestCapture` e o modo da intenção); `billing/domain/ReceiptRequest.kt` (se a fábrica precisar); o componente de envio (`sendCapture`); `billing/web/CardAuthorizationRequestsController.kt` e `CardAuthorizationRequestDtos.kt` (`capture`); `api/openapi.yaml`.

**Tamanho:** ~50 min; ~6 arquivos de produção.

**Depende de:** Task 1.

**Interfaces produzidas:** `CardAuthorizationRequestService.capture`, `ReceiptRequestService.requestCapture`, o `captureReceiptRequestId` da leitura.

### Task 3: Liberação sem captura, reembolso do capturado e documentação

**Objetivo:** a liberação sem captura pela conta nos dois modos (D5), a prova do reembolso do capturado com aprovação (D7) e a seção da ARCHITECTURE (D9).

**Critérios de aceite:**

- `CardAuthorizationReleaseTest` (`@IntegrationTest`): TEF `release-result` aprovado → `RECORDED` e a leitura `RELEASED` com `releasedAmount` = o pré-autorizado; com a conta encerrada também; `release` no TEF → `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`; Smart POS `release` → o pedido sai depois da transação e a verificação passa a `RELEASED`, sem `PaymentSucceeded`; `release-result` no Smart POS → `409 CARD_AUTHORIZATION_REQUEST_NOT_TEF`; captura e liberação concorrentes sobre a mesma caução → uma vence, a outra recebe o `409` do `payments` e nenhum pedido de recebimento órfão fica gravado; `{id}` de outra conta → `404`.
- `CardAuthorizationCaptureRefundTest` (`@IntegrationTest`): para o recebimento de uma caução TEF capturada, o reembolso pelo caminho do `refundSupport` da intenção sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação → linha nova de reembolso, auditada, pagamento original intacto e saldo da conta refletindo a devolução.
- ARCHITECTURE §12.2 com "Caução integrada na conta (M7 E04)" (D1 a D7, alternativas e custos da D9).
- `timeout 1200 ./gradlew test --tests '*CardAuthorizationRelease*' --tests '*CardAuthorizationCaptureRefund*' --tests '*CardAuthorizationRequest*' --no-daemon` passa; `./gradlew updateOpenApi` só com acréscimos.

**Áreas tocadas:** `billing/application/CardAuthorizationRequestService.kt` (`release`, `reportRelease`); o componente de envio (`sendRelease`); `billing/web/CardAuthorizationRequestsController.kt`; `docs/ARCHITECTURE.md`; `api/openapi.yaml`.

**Tamanho:** ~45 min; ~3 arquivos de produção.

**Depende de:** Task 2.

**Interfaces produzidas:** `CardAuthorizationRequestService.release/reportRelease`; os endpoints `release` e `release-result`.
