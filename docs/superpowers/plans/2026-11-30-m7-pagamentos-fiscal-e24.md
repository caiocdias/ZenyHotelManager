# E24 do M7 — Cancelamento e estorno de cartão Smart POS com aprovação — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical: o desenvolvedor decide os passos de TDD dentro dela.

**Goal:** cancelar no terminal a order Smart POS da intenção vencida e estornar a venda Smart POS pela operação do adquirente, pedido pela conta como ação sensível com aprovação, com o contrato dos clientes atualizado (H18, H19).

**Architecture:** o cancelamento da order é uma escrita nova ao provedor, pedida pelo `payments` na mesma transação em que a intenção Smart POS vence com a order enviada, e enviada pelos pedidos da E14 (job, retry com a mesma chave idempotente, alerta); um aprovado que ainda chegue na order continua virando a divergência da E18. O estorno Smart POS reaproveita a devolução da E16 (`PaymentRefund`, cadência `refund_check`, pedido `REFUND`, `PaymentRefunded`/`PaymentRefundFailed`): só muda o caminho até o provedor, pela porta do terminal (reembolso total da order) em vez do `endToEndId` do Pix, e a verificação lê o reembolso na consulta da order. No `billing`, o pedido de reembolso integrado da E17 passa a aceitar o recebimento por cartão Smart POS (o `refundSupport` vira `SUPPORTED`), e a regra H14 c passa a mandar o Smart POS para `/refund-requests` sem código novo. O TEF fica como está até a E25.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Flyway 12, PostgreSQL 18, WireMock, Testcontainers 2, Gradle 9.8 (`./gradlew`).

**Spec:** a seção "E24 — Cancelamento e estorno de cartão Smart POS com aprovação" de `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md` (no workspace, `etapa.md`), com a H14, a H18 e a H19 do mesmo roadmap; os handoffs da E16, E17, E18 e E22 no mesmo arquivo; `docs/payments/provider-port-matrix.md` (cancelar e reembolsar a order); SPEC §5.10 (RF-CTA-15), §5.11 (RF-PAG-02, RF-PAG-06), §8.2.8; ARCHITECTURE §3.1, §7, §8.3, §12 (inclusive §12.2 "Cartão Smart POS (M7 E18)" e "(M7 E22)") e §13.

**Riscos:** autenticação ou autorização (o estorno pela conta exige `billing.payments.refund` e aprovação de superior, RN-12); cálculo de valor monetário (estorno só total: valor pedido = valor confirmado, sem devolução anterior; o valor estornado lido do adquirente); concorrência (vencimento × aprovado × cancelamento; estorno × verificação pós-confirmação; dois pedidos de estorno da mesma venda); parsing de entrada externa não confiável (respostas do cancelamento e do reembolso da order, `refunds[]` na consulta); migração (os `CHECK` de `payments.provider_request` e `billing.refund_request`, com linhas, alargados).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; ids do adquirente com cara de PAN são recusados (`CardNumbers.looksLikeCardNumber`), como na E18; `first_digits` nunca é lido.
- Imutabilidade (RN-03): o estorno é linha nova (`payments.refund`, `billing.payment` com `refund_of_id`); a intenção confirmada continua `SUCCEEDED`; nada é editado nem excluído.
- Grafo de módulos (ARCHITECTURE §3.1): nenhuma aresta nova (`ModularityTest` igual); `payments` não chama `billing`; o `billing` reage a `PaymentRefunded`/`PaymentRefundFailed` como na E17.
- Idempotência: toda escrita ao adquirente leva `X-Idempotency-Key` igual à referência do servidor (`[a-z]{32}`) do pedido, repetida em toda tentativa; resultado incerto nunca é reenviado com chave nova (ARCHITECTURE §12); `POST /refund-requests` segue com `Idempotency-Key` (E17).
- Ação sensível (RN-12): o estorno pela conta passa pela aprovação da E17 (`403 APPROVAL_REQUIRED` sem ela), auditado com solicitante e aprovador.
- Estorno de cartão só total até a E10 (a matriz: `POST /v1/orders/{order_id}/refund` com corpo vazio).
- Arredondamento: só a função única de `Money`; nenhuma conta nova de valor além de comparação.
- Migrações só aditivas (produção desde 2026-12-03), com versão acima de `V2026_11_29_1300` (a maior da branch e da `main` hoje): `payments/V2026_11_30_1000__add_terminal_cancel_requests.sql` (Task 1), `payments/V2026_11_30_1100__allow_terminal_refund_requests.sql` (Task 2), `billing/V2026_11_30_1200__allow_card_refund_requests.sql` (Task 3). A versão anterior da `api` continua subindo com elas aplicadas (`CHECK` só alargado).
- Contrato: enum de resposta que cresce sai como `x-extensible-enum`; `api/openapi.yaml` regenerado com `./gradlew updateOpenApi` e versionado; `.github/scripts/check-api-breaking.sh main` sem `ERR`.
- Comandos com limite de tempo e sem laço de espera: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon …`, um Gradle por vez.
- Commits em pt-BR, com o trailer `Soul: desenvolvedor` (ou `Soul: testador`).

## Review Focus

1. Intenção Smart POS confirmada e depois estornada: a consulta pós-confirmação da E18 (a cada 30 min por 1 dia) passa a ver a order `refunded`; ela não pode segurar a intenção (`UNKNOWN_STATE`) nem registrar divergência. Teste `TerminalRefundStateTest` (Task 2).
2. Cancelamento recusado pelo adquirente porque a order já foi processada (o hóspede pagou no último segundo, `409`): o pedido de cancelamento termina sem alerta de falha, e a aprovação achada pela verificação vira a divergência da E18, uma vez. Teste `TerminalCancelTest` (Task 1).
3. Cancelamento com resultado incerto (timeout de leitura): repetido com a mesma `X-Idempotency-Key`, nunca com chave nova; nenhum segundo cancelamento no WireMock com outra chave. Teste `TerminalCancelTest` (Task 1).
4. Estorno parcial, segundo estorno da mesma venda e estorno de intenção segura (`held`) ou não confirmada: recusados sem gravar nada, no `payments` e na conta. Testes `TerminalRefundOrdersTest` (Task 2) e `CardRefundRequestTest` (Task 3).
5. Estorno recusado pelo adquirente (`409` no reembolso, order fora da janela de 90 dias): a devolução fica `FAILED` com um `PaymentRefundFailed`, o pedido de reembolso da conta fica `FAILED` e o valor volta ao reembolsável, sem linha de reembolso. Testes `TerminalRefundOrdersTest` (Task 2) e `CardRefundRequestTest` (Task 3).

## Revisão de arquitetura

(preenchida pelo orquestrador depois da revisão do `revisor-arquitetura`)

## Interfaces

Nomes e tipos fixados por este plano (pacote base `com.zeny.hotel.payments`, salvo indicação):

- `application/PaymentProviders.kt`, porta `TerminalProvider`, duas operações novas:
  - `fun cancelOperation(cancel: TerminalOperationCancel): TerminalCancelResult` — `POST /v1/orders/{orderId}/cancel` com `X-Idempotency-Key = cancel.cancelId` e `x-allow-cancelable-status: at_terminal`; segue o contrato das escritas de `ProviderCapability` (falha incerta lança como hoje).
  - `fun refundOperation(refund: NewTerminalRefund): TerminalRefund` — `POST /v1/orders/{orderId}/refund` com `X-Idempotency-Key = refund.refundId` e corpo vazio (total); `409` do adquirente → `TerminalRefund` com `state = ProviderRefundState.NOT_DONE`.
  - `data class TerminalOperationCancel(val orderId: String, val cancelId: String, val correlationRef: String)` (`cancelId` com `ProviderIds.isServerReference`).
  - `sealed interface TerminalCancelResult { data class Canceled(val status: TerminalOperationStatus); data class Accepted(val status: TerminalOperationStatus); data object NotCancelable }` — `200` → `Canceled`; `202` (`at_terminal`) → `Accepted`; `409` → `NotCancelable`.
  - `data class NewTerminalRefund(val orderId: String, val refundId: String, val amount: Money, val correlationRef: String)` (`refundId` servidor, `amount` positivo).
  - `data class TerminalRefund(val providerRefundId: String?, val amount: Money, val state: ProviderRefundState)` — o id do reembolso no adquirente (nulo no `NOT_DONE` sem id; recusado com cara de PAN).
  - `TerminalOperationState.REFUNDED` (order `refunded` com o pagamento `processed` reembolsado por inteiro): final, com `payment` presente; `TerminalOperationStatus` ganha `val refund: TerminalRefund?` (o reembolso de `transactions.refunds[]`, só um; mais de um → `UNKNOWN_OUTCOME`). A regra do `init` passa a `payment != null` ⇔ `state in {APPROVED, REFUNDED}`.
- `domain/PaymentProviderRequest.kt`: `ProviderRequestOperation.CANCEL_TERMINAL_OPERATION` (um por intenção; referência idempotente nova do servidor).
- `application/PaymentRequests.kt`: `fun enqueueTerminalCancel(intentId: PaymentIntentId)` — grava o pedido na transação de quem chama; repetido é no-op.
- `PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` (`422`): valor da devolução de cartão ≠ valor confirmado da intenção, ou já existe devolução não recusada nela.
- `PaymentsApi.refundSupport` devolve `SUPPORTED` também para a intenção Smart POS `SUCCEEDED` com order gravada e provedor com `TerminalProvider` conectado (`PROVIDER_NOT_CONFIGURED` sem conexão); o TEF segue `NOT_SUPPORTED`.
- `billing`: `RefundRequestService.request` aceita recebimento com `method in Payment.CARD_METHODS` quando o `refundSupport` da intenção é `SUPPORTED`; `BillingErrorCodes.REFUND_PARTIAL_NOT_SUPPORTED` (`422`) quando o valor pedido de cartão ≠ o valor do recebimento ou já há reembolso dele (registrado ou em andamento).

### Task 1: Cancelar no terminal a order da intenção Smart POS vencida, e o contrato do `chargeStatus`/`held`

**Objetivo:** a porta do terminal e o `FAKE_PSP` ganham o cancelamento da order; a intenção Smart POS que vence com a order enviada pede o cancelamento pelos pedidos da E14; o contrato dos clientes diz o que `EXPIRED` significa agora no Smart POS.

**Critérios de aceite:**

- A intenção Smart POS que vence pela verificação (`ExpiryProof.NotPaid`, order enviada e não final) grava, na mesma transação, um pedido `CANCEL_TERMINAL_OPERATION`; o job da E14 o envia e o WireMock recebe exatamente um `POST /v1/orders/{id}/cancel` com a chave do pedido. Vencida sem order (`NeverSent`, `NotFound`), nenhum pedido. → `TerminalCancelTest`.
- `200`/`202` → pedido `SENT`; `409` (order já final) → pedido `SENT` sem alerta, e a aprovação achada depois pela verificação vira a divergência da E18 uma vez (Review Focus 2). → `TerminalCancelTest`.
- Timeout de leitura no cancelamento → o pedido é repetido com a mesma `X-Idempotency-Key` (Review Focus 3); falha definitiva → `FAILED` com o alerta da E14. → `TerminalCancelTest`.
- `FakePspTerminalWire` mapeia `200`, `202` e `409` do cancelamento; id da order com cara de PAN é recusado antes de chamar. → `FakePspTerminalWireTest`.
- Migração sobre linhas existentes de `provider_request` (o `CHECK` de `operation` alargado e o índice único de um cancelamento por intenção) sem reescrever linhas. → `TerminalCancelMigrationTest`.
- A descrição de `chargeStatus`/`held` (`ReceiptRequestDtos.kt` e `ReceiptRequestsController.kt`) diz: no Smart POS, `EXPIRED` sem `held` = o servidor pediu o cancelamento da order no terminal; uma aprovação que ainda aconteça vira divergência e vai à conciliação (E05), então cobrar de novo é seguro depois de o terminal mostrar a order cancelada; `chargeStatus` do pagamento registrado é a situação da cobrança e fica `SUCCEEDED` mesmo depois de um estorno (o estorno é o pedido de reembolso e a linha de reembolso). `api/openapi.yaml` regenerado. → `./gradlew checkOpenApi`.
- ARCHITECTURE §12.2 ("Cartão Smart POS (M7 E18)") troca o custo aceito "a order pendente de uma intenção vencida segue viva no terminal até a E19 cancelá-la" pelo cancelamento da E24; a matriz troca a linha "(cancelar, sem operação na porta ainda)" por `TerminalProvider.cancelOperation`. → conferência no diff pela revisão final.

**Áreas tocadas:** `payments` (`application/PaymentProviders.kt`, `infrastructure/fake/FakePspTerminalWire.kt`, `infrastructure/fake/FakePspPaymentProvider.kt` se for ele que implementa a porta, `domain/PaymentProviderRequest.kt`, `application/PaymentRequests.kt`, `application/ProviderRequestHandlers.kt` (handler novo `TerminalCancelRequestHandler`), `application/TerminalOperationChecks.kt` ou a classe de vencimento que ela chama), `billing/web/ReceiptRequestDtos.kt`, `billing/web/ReceiptRequestsController.kt`, `payments/V2026_11_30_1000__add_terminal_cancel_requests.sql`, `api/openapi.yaml`, `docs/ARCHITECTURE.md`, `docs/payments/provider-port-matrix.md`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~55 min; 10 arquivos de produção (8 Kotlin + 1 migração + `openapi.yaml`).

**Depende de:** nenhuma.

**Interfaces:** produz `cancelOperation`, `TerminalOperationCancel`, `TerminalCancelResult`, `CANCEL_TERMINAL_OPERATION`, `enqueueTerminalCancel`, consumidos pela E23 (liberação da pré-autorização Smart POS).

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*Terminal*' --tests 'com.zeny.hotel.payments.*FakePsp*' --tests 'com.zeny.hotel.payments.*ProviderRequest*' --tests 'com.zeny.hotel.billing.*SmartPos*' --tests 'com.zeny.hotel.ModularityTest' checkOpenApi lint` → BUILD SUCCESSFUL.

**Fatia crítica:** não.

### Task 2: Estorno da venda Smart POS no `payments`

**Objetivo:** a devolução da `PaymentsApi` (E16) passa a estornar a venda Smart POS confirmada pelo reembolso total da order, com envio pelos pedidos da E14 e verificação pela consulta da order, publicando os mesmos `PaymentRefunded`/`PaymentRefundFailed`.

**Critérios de aceite:**

- `requestRefund` numa intenção Smart POS `SUCCEEDED` com o valor confirmado grava a devolução, a cadência e o pedido `REFUND`; o envio chama `refundOperation` com a order da intenção e a referência da devolução; o WireMock recebe exatamente um `POST /v1/orders/{id}/refund`. → `TerminalRefundOrdersTest`.
- Valor ≠ confirmado, ou segunda devolução não recusada → `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` sem gravar; intenção não confirmada (inclusive a segura, `PENDING`) → `PAYMENT_REFUND_INTENT_NOT_CONFIRMED` (Review Focus 4). → `TerminalRefundOrdersTest`.
- A verificação (`RefundChecks`) consulta a order: `refund.state = REFUNDED` com o valor da devolução → `PaymentRefunded` uma vez; `NOT_DONE` (inclusive o `409` do reembolso) → `PaymentRefundFailed` uma vez e o valor de volta ao disponível (Review Focus 5); `PROCESSING` → segue a cadência; observação contrária a estado final → a divergência de devolução da E16. → `TerminalRefundOrdersTest`, `TerminalRefundChecksTest`.
- A consulta pós-confirmação da E18 numa intenção com a order `REFUNDED` não segura a intenção nem registra divergência (Review Focus 1). → `TerminalRefundStateTest`.
- `refundSupport`: Smart POS `SUCCEEDED` com order → `SUPPORTED`; sem conexão do provedor → `PROVIDER_NOT_CONFIGURED`; TEF, captura TEF e `MANUAL` → `NOT_SUPPORTED`; Pix sem mudança. → `RefundSupportTest`.
- `FakePspTerminalWire` mapeia `refunds[]` (um só; mais de um ou valor fora do formato → `UNKNOWN_OUTCOME`), a order `refunded` e o `409` do reembolso; id do reembolso com cara de PAN recusado. → `FakePspTerminalWireTest`.
- Migração: o `CHECK` de `remote_ref` de `provider_request` (e de `integration_call`, se restringir) aceita o id do reembolso da order no pedido `REFUND`, sem reescrever linhas. → `TerminalRefundMigrationTest`.
- ARCHITECTURE §12.2 ganha "Estorno Smart POS (M7 E24)" (só total; uma devolução por venda; a order `refunded` na consulta pós-confirmação; custos aceitos) e a matriz decide a linha "devolução de cartão": variante pela porta do terminal. → conferência no diff pela revisão final.

**Áreas tocadas:** `payments` (`PaymentsApi.kt` (KDoc de `refundSupport`/`requestRefund`), `PaymentsErrorCodes.kt`, `application/PaymentProviders.kt`, `infrastructure/fake/FakePspTerminalWire.kt`, `application/ProviderRequestHandlers.kt` (`RefundRequestHandler`), `application/RefundChecks.kt`, `application/PaymentRefundOrders.kt`, `application/TerminalOperationChecks.kt`), `payments/V2026_11_30_1100__allow_terminal_refund_requests.sql`, `docs/ARCHITECTURE.md`, `docs/payments/provider-port-matrix.md`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 10 arquivos de produção (9 Kotlin + 1 migração).

**Depende de:** Task 1 (o `FakePspTerminalWire` e a porta com `cancelOperation`, para não conflitar na mesma área).

**Interfaces:** consome a porta da Task 1; produz `refundOperation`, `NewTerminalRefund`, `TerminalRefund`, `TerminalOperationState.REFUNDED`, `PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` e o `refundSupport = SUPPORTED` do Smart POS, consumidos pela Task 3, pela E25 e pela E04.

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*Refund*' --tests 'com.zeny.hotel.payments.*Terminal*' --tests 'com.zeny.hotel.payments.*FakePsp*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' lint` → BUILD SUCCESSFUL.

**Fatia crítica:** sim (cálculo de valor monetário).

### Task 3: Estorno Smart POS pela conta, com aprovação

**Objetivo:** o pedido de reembolso integrado da E17 aceita o recebimento por cartão Smart POS, com a aprovação de superior, e o estorno confirmado vira a linha de reembolso da conta no turno da H4; o `/refund` manual desse recebimento passa a `422 REFUND_REQUIRES_PROVIDER` pela H14 c.

**Critérios de aceite:**

- `POST /api/v1/folios/{folioId}/refund-requests` de um recebimento Smart POS sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação → pedido `AWAITING_REFUND`, devolução pedida ao `payments`, trilha `billing.refund-request.request` com solicitante e aprovador. → `CardRefundRequestTest`.
- Valor ≠ o do recebimento, ou recebimento já com reembolso registrado ou em andamento → `422 REFUND_PARTIAL_NOT_SUPPORTED` sem gravar, antes da aprovação (Review Focus 4). → `CardRefundRequestTest`.
- `PaymentRefunded` do estorno → exatamente uma linha de reembolso de cartão (`refund_of_id` do recebimento, método do original) no turno da H4 ou "a alocar"; `PaymentRefundFailed` → pedido `FAILED`, sem linha, valor de volta ao reembolsável (Review Focus 5). → `CardRefundRequestTest` (ponta a ponta com o WireMock e o job do `payments`).
- `POST …/payments/{id}/refund` manual de um recebimento Smart POS → `422 REFUND_REQUIRES_PROVIDER`; o de um recebimento TEF segue aceito (H14 c, até a E25). → `IntegratedManualRefundTest` (ampliado).
- Migração: `refund_request_method_ck` passa a `('PIX', 'CREDIT_CARD', 'DEBIT_CARD')` sem reescrever linhas. → `CardRefundRequestMigrationTest`.
- Contrato: a descrição de `/refund-requests` cita o estorno de cartão Smart POS só total e o `422 REFUND_PARTIAL_NOT_SUPPORTED`; `api/openapi.yaml` regenerado; `check-api-breaking.sh main` sem `ERR`. → `./gradlew checkOpenApi`.

**Áreas tocadas:** `billing` (`application/RefundRequestService.kt`, `BillingErrorCodes.kt`, `web/RefundRequestsController.kt` e os DTOs dele (descrição), `application/PaymentService.kt` só se a H14 c precisar), `billing/V2026_11_30_1200__allow_card_refund_requests.sql`, `api/openapi.yaml`, `docs/ARCHITECTURE.md` (§12.2, uma linha), testes em `src/test/kotlin/com/zeny/hotel/billing/`.

**Tamanho:** ~45 min; 6 arquivos de produção (4 Kotlin + 1 migração + `openapi.yaml`).

**Depende de:** Task 2 (`refundSupport = SUPPORTED` do Smart POS, `PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED`, o estorno pela `PaymentsApi`).

**Interfaces:** consome as da Task 2; produz `REFUND_PARTIAL_NOT_SUPPORTED` e o método de cartão no pedido de reembolso, consumidos pela E25 e pela E04.

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.billing.*Refund*' --tests 'com.zeny.hotel.billing.*SmartPos*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' checkOpenApi lint` → BUILD SUCCESSFUL.

**Fatia crítica:** não.
