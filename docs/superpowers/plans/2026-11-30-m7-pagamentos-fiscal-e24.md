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
- Migrações só aditivas (produção desde 2026-12-03), com versão acima de `V2026_11_29_1300` (a maior da branch e da `main` hoje): `payments/V2026_11_30_1000__add_terminal_cancel_requests.sql` (Task 1), `payments/V2026_11_30_1100__allow_terminal_refund_requests.sql` (Task 2), `billing/V2026_11_30_1200__allow_card_refund_requests.sql` (Task 3). A versão anterior da `api` continua subindo com elas aplicadas (`CHECK` só alargado), mas não lê as linhas novas (`CANCEL_TERMINAL_OPERATION` em `provider_request.operation`, `REFUNDED` em `terminal_operation.last_state`, método de cartão em `refund_request`): o job de pedidos e as listas da versão anterior falham nelas; custo aceito na §12.2 da E24, no molde do custo (e) da E19 (I2).
- Contrato: enum de resposta que cresce sai como `x-extensible-enum`; `api/openapi.yaml` regenerado com `./gradlew updateOpenApi` e versionado; `.github/scripts/check-api-breaking.sh main` sem `ERR`.
- Comandos com limite de tempo e sem laço de espera: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon …`, um Gradle por vez.
- Commits em pt-BR, com o trailer `Soul: desenvolvedor` (ou `Soul: testador`).

## Review Focus

1. Intenção Smart POS confirmada e depois estornada pelo servidor: a consulta pós-confirmação da E18 (a cada 30 min por 1 dia) passa a ver a order `refunded`; com uma devolução nossa (pedida ou confirmada) do mesmo valor, ela não segura a intenção nem registra divergência; sem ela (estorno feito fora do servidor), mantém a regra da E18 (segura `UNKNOWN_STATE`, vai à E05); intenção `PENDING`/`EXPIRED`/`FAILED` com a order `REFUNDED` nunca confirma (como o `UNKNOWN_OUTCOME` de hoje). Teste `TerminalRefundStateTest` (Task 2).
2. Cancelamento recusado pelo adquirente porque a order já foi processada (o hóspede pagou no último segundo, `409`): o pedido de cancelamento termina sem alerta de falha, e a aprovação achada pela verificação vira a divergência da E18, uma vez. Teste `TerminalCancelTest` (Task 1).
3. Cancelamento com resultado incerto (timeout de leitura): repetido com a mesma `X-Idempotency-Key`, nunca com chave nova; nenhum segundo cancelamento no WireMock com outra chave. Teste `TerminalCancelTest` (Task 1).
4. Estorno parcial, segundo estorno da mesma venda (na corrida, o segundo pode receber `PAYMENT_REFUND_EXCEEDS_CONFIRMED` da trava, também aceito) e estorno de intenção segura (`held`, `PENDING` ou `SUCCEEDED`) ou não confirmada: recusados sem gravar nada, no `payments` e na conta. Testes `TerminalRefundOrdersTest` (Task 2) e `CardRefundRequestTest` (Task 3).
5. Estorno recusado pelo adquirente (`409` no reembolso, order fora da janela de 90 dias): a devolução fica `FAILED` com um `PaymentRefundFailed`, o pedido de reembolso da conta fica `FAILED` e o valor volta ao reembolsável, sem linha de reembolso. Testes `TerminalRefundOrdersTest` (Task 2) e `CardRefundRequestTest` (Task 3).

## Revisão de arquitetura

- **Veredito:** aprovado com notas (rodada 0, sem Crítico; 10 Importantes e 9 Menores, aplicados no plano sem re-revisão). Modelo: `revisor-arquitetura` em `opus` (agente `a3a2d053730fdc410`), 2026-11-30.
- **Julgamento dos pontos pedidos:** a divisão H19 é sólida (TEF e Smart POS não compartilham mecanismo); o cancelamento como pedido da E14 segue a §12.2; reaproveitar a devolução da E16 é coerente; o estorno só total e a H14 c no `/refund` manual funcionam sem código novo (`PaymentService.kt`); as migrações são aditivas.
- **Correções feitas:** I1 (`terminal_operation_state_ck` alargado com `REFUNDED` na migração da Task 2); I2 (rollback da `api` com linhas novas como custo aceito na §12.2); I3 (conciliação das duas escritas novas fixada nas Interfaces e nos critérios); I4 (`409` do reembolso: `SENT` com `remote_ref` = a referência da devolução, lido como `NotDone` sem consulta; id do reembolso do adquirente com regex fixa); I5 (`REFUNDED` só é coerente com uma devolução nossa do mesmo valor; sem ela, a regra da E18); I6 (áreas tocadas completas: `PaymentRequestAlerts.kt`, `PaymentIntentService.kt`, `FakePspPaymentProvider.kt`, o enum `operation` do contrato; a virada do `refundSupport` passou à Task 3); I7 (descrição do `/refund` manual com `422 REFUND_REQUIRES_PROVIDER`); I8 (alternativas descartadas, custo sobre a D8 e textos da ARCHITECTURE e da matriz desatualizados pela H19); I9 (`Depende de:` da Task 2); I10 (`REFUND_PARTIAL_NOT_SUPPORTED` só com `refundSupport = SUPPORTED`); M1, M2, M4, M5, M7, M8 nos critérios; M3 e M6 como custos aceitos na §12.2.
- **Notas que ficam para o handoff:** a semântica real da API Orders (cancelar, reembolsar, `refunds[]`, pagamento estornado) não foi conferida na fonte; fica com a E10.

## Interfaces

Nomes e tipos fixados por este plano (pacote base `com.zeny.hotel.payments`, salvo indicação):

- `application/PaymentProviders.kt`, porta `TerminalProvider`, duas operações novas:
  - `fun cancelOperation(cancel: TerminalOperationCancel): TerminalCancelResult` — `POST /v1/orders/{orderId}/cancel` com `X-Idempotency-Key = cancel.cancelId` e `x-allow-cancelable-status: at_terminal`; segue o contrato das escritas de `ProviderCapability` (falha incerta lança como hoje). Conciliação do pedido (`reconcile`, I3): `operation(orderId)` com a order final → `Found`; `PENDING` → `NotFound` (cancelar é idempotente: reenvia com a mesma chave); falha → `Ambiguous`. `remote_ref` do pedido `SENT` = o id da order.
  - `fun refundOperation(refund: NewTerminalRefund): TerminalRefund` — `POST /v1/orders/{orderId}/refund` com `X-Idempotency-Key = refund.refundId` e corpo vazio (total); `409` do adquirente → `TerminalRefund` com `state = ProviderRefundState.NOT_DONE` e `providerRefundId = null`. O pedido `REFUND` fica `SENT` com `remote_ref` = o id do reembolso do adquirente ou, no `NOT_DONE` sem id, a referência da devolução (`[a-z]{32}`, precedente da falha do Pix na matriz); a verificação lê esse marcador como `NotDone` sem consultar (I4). Conciliação (`reconcile` e a prova do `DISMISSED` com marca / `failUnsent` em `RefundChecks`, no lugar do `404` do Pix): um único `refunds[]` com o valor da devolução → `Found`; order `processed` sem reembolso → `NotFound`; o resto → `Ambiguous`. Custo aceito: um reembolso feito fora do servidor seria tomado como o nosso.
  - `data class TerminalOperationCancel(val orderId: String, val cancelId: String, val correlationRef: String)` (`cancelId` com `ProviderIds.isServerReference`).
  - `sealed interface TerminalCancelResult { data class Canceled(val status: TerminalOperationStatus); data class Accepted(val status: TerminalOperationStatus); data object NotCancelable }` — `200` → `Canceled`; `202` (`at_terminal`) → `Accepted`; `409` → `NotCancelable`.
  - `data class NewTerminalRefund(val orderId: String, val refundId: String, val amount: Money, val correlationRef: String)` (`refundId` servidor, `amount` positivo).
  - `data class TerminalRefund(val providerRefundId: String?, val amount: Money, val state: ProviderRefundState)` — o id do reembolso no adquirente, `^[A-Za-z0-9_-]{1,35}$` (cabe no `VARCHAR(35)` de `provider_request.remote_ref` e de `integration_call`), recusado com cara de PAN; nulo só no `NOT_DONE` sem id.
  - `TerminalOperationState.REFUNDED` (order `refunded` com o pagamento `processed` reembolsado por inteiro): final, com `payment` presente; `TerminalOperationStatus` ganha `val refund: TerminalRefund?` (o reembolso de `transactions.refunds[]`, só um; mais de um → `UNKNOWN_OUTCOME`). A regra do `init` passa a `payment != null` ⇔ `state in {APPROVED, REFUNDED}`.
- `domain/PaymentProviderRequest.kt`: `ProviderRequestOperation.CANCEL_TERMINAL_OPERATION` (um por intenção; referência idempotente nova do servidor).
- `application/PaymentRequests.kt`: `fun enqueueTerminalCancel(intentId: PaymentIntentId): UUID?` — grava o pedido na transação de quem chama (dentro do `expire` de `PaymentIntentService`); repetido é no-op; devolve o id do pedido para quem chama mandar `sender.send` logo depois do commit, fora da transação (M2, convenção da §12.2).
- `PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` (`422`): valor da devolução de cartão ≠ valor confirmado da intenção, ou já existe devolução não recusada nela.
- `PaymentsApi.refundSupport` (Task 3) devolve `SUPPORTED` também para a intenção Smart POS `SUCCEEDED`, não segura, com order gravada e provedor com `TerminalProvider` conectado (`PROVIDER_NOT_CONFIGURED` sem conexão; `NOT_SUPPORTED` se segura, M5); o TEF segue `NOT_SUPPORTED` (até a E25).
- `billing`: `RefundRequestService.request` aceita recebimento com `method in Payment.CARD_METHODS` quando o `refundSupport` da intenção é `SUPPORTED`; `BillingErrorCodes.REFUND_PARTIAL_NOT_SUPPORTED` (`422`) quando, com `refundSupport = SUPPORTED` num recebimento de cartão, o valor pedido ≠ o valor do recebimento ou já há reembolso dele (registrado ou em andamento); o recebimento TEF continua com a resposta de hoje (`PAYMENT_REFUND_NOT_SUPPORTED` no pedido integrado; `/refund` manual aceito) até a E25 (I10).

### Task 1: Cancelar no terminal a order da intenção Smart POS vencida, e o contrato do `chargeStatus`/`held`

**Objetivo:** a porta do terminal e o `FAKE_PSP` ganham o cancelamento da order; a intenção Smart POS que vence com a order enviada pede o cancelamento pelos pedidos da E14; o contrato dos clientes diz o que `EXPIRED` significa agora no Smart POS.

**Critérios de aceite:**

- A intenção Smart POS que vence pela verificação (`ExpiryProof.NotPaid`, order enviada e não final) grava, na mesma transação (no `expire` de `PaymentIntentService`), um pedido `CANCEL_TERMINAL_OPERATION`, enviado logo depois do commit, fora da transação, e pelo job da E14 nas repetições; o WireMock recebe exatamente um `POST /v1/orders/{id}/cancel` com a chave do pedido. Vencida sem order (`NeverSent`, `NotFound`), nenhum pedido (custo aceito na §12.2: a order gravada pela conciliação depois de um `NotFound`, ou ainda pendente no passo tardio, não é cancelada, M3). → `TerminalCancelTest`.
- `200`/`202` → pedido `SENT`; `409` (order já final) → pedido `SENT` sem alerta, e a aprovação achada depois pela verificação vira a divergência da E18 uma vez (Review Focus 2). → `TerminalCancelTest`.
- Timeout de leitura no cancelamento → a conciliação consulta a order (final → `SENT`; `PENDING` → reenvio com a mesma `X-Idempotency-Key`), nunca chave nova (Review Focus 3); falha definitiva → `FAILED` com o alerta da E14 (`PaymentRequestAlerts` cobre a operação nova). → `TerminalCancelTest`.
- `FakePspTerminalWire` mapeia `200`, `202` e `409` do cancelamento; id da order com cara de PAN é recusado antes de chamar. → `FakePspTerminalWireTest`.
- Migração sobre linhas existentes de `provider_request` (o `CHECK` de `operation` alargado e o índice único de um cancelamento por intenção) sem reescrever linhas. → `TerminalCancelMigrationTest`.
- A descrição de `chargeStatus`/`held` (`ReceiptRequestDtos.kt` e `ReceiptRequestsController.kt`) diz: no Smart POS, com `EXPIRED` sem `held`, se a order chegou ao terminal o servidor pediu o cancelamento dela; uma aprovação que ainda aconteça vira divergência e vai à conciliação (E05); confira no terminal antes de cobrar de novo (M1); `chargeStatus` do pagamento registrado é a situação da cobrança e fica `SUCCEEDED` mesmo depois de um estorno (o estorno é o pedido de reembolso e a linha de reembolso). O enum `operation` de `GET /payment-provider-requests` (`x-extensible-enum`) ganha `CANCEL_TERMINAL_OPERATION`. `api/openapi.yaml` regenerado. → `./gradlew checkOpenApi`.
- ARCHITECTURE §12.2 ("Cartão Smart POS (M7 E18)") troca o custo aceito "a order pendente de uma intenção vencida segue viva no terminal até a E19 cancelá-la" pelo cancelamento da E24; a matriz troca a linha "(cancelar, sem operação na porta ainda)" por `TerminalProvider.cancelOperation`; a §12.2 registra o custo do rollback (I2) e o M3. → conferência no diff pela revisão final.

**Áreas tocadas:** `payments` (`application/PaymentProviders.kt`, `infrastructure/fake/FakePspTerminalWire.kt`, `infrastructure/fake/FakePspPaymentProvider.kt` se for ele que implementa a porta, `domain/PaymentProviderRequest.kt`, `application/PaymentRequests.kt`, `application/ProviderRequestHandlers.kt` (handler novo `TerminalCancelRequestHandler`), `application/PaymentRequestAlerts.kt` (o `when` exaustivo), `application/PaymentIntentService.kt` (o `expire`)), `billing/web/ReceiptRequestDtos.kt`, `billing/web/ReceiptRequestsController.kt`, `payments/V2026_11_30_1000__add_terminal_cancel_requests.sql`, `api/openapi.yaml`, `docs/ARCHITECTURE.md`, `docs/payments/provider-port-matrix.md`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 12 arquivos de produção (10 Kotlin + 1 migração + `openapi.yaml`), no teto.

**Depende de:** nenhuma.

**Interfaces:** produz `cancelOperation`, `TerminalOperationCancel`, `TerminalCancelResult`, `CANCEL_TERMINAL_OPERATION`, `enqueueTerminalCancel`; a E23 consome só a porta `cancelOperation(orderId)` (a pré-autorização não é intenção e `provider_request.payment_intent_id` é `NOT NULL`, M4).

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*Terminal*' --tests 'com.zeny.hotel.payments.*FakePsp*' --tests 'com.zeny.hotel.payments.*ProviderRequest*' --tests 'com.zeny.hotel.billing.*SmartPos*' --tests 'com.zeny.hotel.ModularityTest' checkOpenApi lint` → BUILD SUCCESSFUL.

**Fatia crítica:** não.

### Task 2: Estorno da venda Smart POS no `payments`

**Objetivo:** a devolução da `PaymentsApi` (E16) passa a estornar a venda Smart POS confirmada pelo reembolso total da order, com envio pelos pedidos da E14 e verificação pela consulta da order, publicando os mesmos `PaymentRefunded`/`PaymentRefundFailed`.

**Critérios de aceite:**

- `requestRefund` numa intenção Smart POS `SUCCEEDED` com o valor confirmado grava a devolução, a cadência e o pedido `REFUND`; o envio chama `refundOperation` com a order da intenção e a referência da devolução; o WireMock recebe exatamente um `POST /v1/orders/{id}/refund`. → `TerminalRefundOrdersTest`.
- Valor ≠ confirmado, ou segunda devolução não recusada → `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` sem gravar (na corrida de duas, a segunda pode cair em `PAYMENT_REFUND_EXCEEDS_CONFIRMED` dentro da trava, M8); intenção não confirmada (inclusive a segura `PENDING`) → `PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; intenção `SUCCEEDED` segura (`held`) → `PAYMENT_REFUND_NOT_SUPPORTED` (M5) (Review Focus 4). → `TerminalRefundOrdersTest`.
- A verificação (`RefundChecks`) consulta a order: `refund.state = REFUNDED` com o valor da devolução → `PaymentRefunded` uma vez; `NOT_DONE` (inclusive o `409` do reembolso, pelo marcador do `remote_ref` sem consultar) → `PaymentRefundFailed` uma vez e o valor de volta ao disponível (Review Focus 5); timeout no reembolso → conciliação pelo `refunds[]` da order (I3), nunca chave nova; `PROCESSING` → segue a cadência; observação contrária a estado final → a divergência de devolução da E16. → `TerminalRefundOrdersTest`, `TerminalRefundChecksTest`.
- A consulta pós-confirmação da E18 numa intenção com a order `REFUNDED`: com devolução nossa do mesmo valor, não segura nem registra divergência; sem ela, segura `UNKNOWN_STATE` (regra da E18); intenção não confirmada com `REFUNDED` nunca confirma (Review Focus 1, I5). → `TerminalRefundStateTest`.
- `FakePspTerminalWire` mapeia `refunds[]` (um só; mais de um ou valor fora do formato → `UNKNOWN_OUTCOME`), a order `refunded` e o `409` do reembolso; id do reembolso com cara de PAN recusado. → `FakePspTerminalWireTest`.
- Migração: o `CHECK` de `remote_ref` de `provider_request` (e de `integration_call`, se restringir) aceita o id do reembolso da order no pedido `REFUND`, e `terminal_operation_state_ck` aceita `REFUNDED` (I1), sem reescrever linhas. → `TerminalRefundMigrationTest`.
- ARCHITECTURE §12.2 ganha "Estorno Smart POS (M7 E24)" (só total; uma devolução por venda; a order `refunded` na consulta pós-confirmação; a conciliação das escritas novas; custos aceitos, inclusive o reembolso feito fora do servidor e o recebimento Smart POS já reembolsado à mão antes da E24, M6) com as alternativas descartadas (capacidade própria `CardRefundProvider`; estender `RefundProvider` pelo id da order) e o custo sobre a D8 (um adquirente sem API de reembolso implementaria `TerminalProvider` pela metade); os textos desatualizados pela H19 são corrigidos (ARCHITECTURE: "o estorno de cartão é outro contrato", "a E24 muda" o TEF → E25, "até a E19" → E24; matriz: "até a E24" → E25, a linha "devolução de cartão" decidida pela porta do terminal e o pagamento `refunded` da order como situação conhecida, conferida na E10, M7). → conferência no diff pela revisão final (I8).

**Áreas tocadas:** `payments` (`PaymentsApi.kt` (KDoc de `requestRefund`), `PaymentsErrorCodes.kt`, `application/PaymentProviders.kt`, `infrastructure/fake/FakePspTerminalWire.kt`, `infrastructure/fake/FakePspPaymentProvider.kt`, `application/ProviderRequestHandlers.kt` (`RefundRequestHandler`), `application/RefundChecks.kt`, `application/PaymentRefundOrders.kt` (`requireRefundable`), `application/TerminalOperationChecks.kt`), `payments/V2026_11_30_1100__allow_terminal_refund_requests.sql`, `docs/ARCHITECTURE.md`, `docs/payments/provider-port-matrix.md`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 11 arquivos de produção (10 Kotlin + 1 migração).

**Depende de:** nenhuma (executa depois da Task 1 por tocar `PaymentProviders.kt` e `FakePspTerminalWire.kt`).

**Interfaces:** consome a porta da Task 1; produz `refundOperation`, `NewTerminalRefund`, `TerminalRefund`, `TerminalOperationState.REFUNDED`, `PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` e o `requestRefund` aceito para o Smart POS, consumidos pela Task 3, pela E25 e pela E04. O `refundSupport` ainda devolve `NOT_SUPPORTED` para o Smart POS ao fim desta task (vira na Task 3, I6).

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*Refund*' --tests 'com.zeny.hotel.payments.*Terminal*' --tests 'com.zeny.hotel.payments.*FakePsp*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' lint` → BUILD SUCCESSFUL.

**Fatia crítica:** sim (cálculo de valor monetário).

### Task 3: Estorno Smart POS pela conta, com aprovação

**Objetivo:** o `refundSupport` do Smart POS vira `SUPPORTED` e, no mesmo commit, o pedido de reembolso integrado da E17 aceita o recebimento por cartão Smart POS, com a aprovação de superior, e o estorno confirmado vira a linha de reembolso da conta no turno da H4; o `/refund` manual desse recebimento passa a `422 REFUND_REQUIRES_PROVIDER` pela H14 c.

**Critérios de aceite:**

- `POST /api/v1/folios/{folioId}/refund-requests` de um recebimento Smart POS sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação → pedido `AWAITING_REFUND`, devolução pedida ao `payments`, trilha `billing.refund-request.request` com solicitante e aprovador. → `CardRefundRequestTest`.
- Valor ≠ o do recebimento, ou recebimento já com reembolso registrado ou em andamento → `422 REFUND_PARTIAL_NOT_SUPPORTED` sem gravar, antes da aprovação (Review Focus 4). → `CardRefundRequestTest`.
- `PaymentRefunded` do estorno → exatamente uma linha de reembolso de cartão (`refund_of_id` do recebimento, método do original) no turno da H4 ou "a alocar"; `PaymentRefundFailed` → pedido `FAILED`, sem linha, valor de volta ao reembolsável (Review Focus 5). → `CardRefundRequestTest` (ponta a ponta com o WireMock e o job do `payments`).
- `refundSupport`: Smart POS `SUCCEEDED` com order → `SUPPORTED`; segura → `NOT_SUPPORTED`; sem conexão do provedor → `PROVIDER_NOT_CONFIGURED`; TEF, captura TEF e `MANUAL` → `NOT_SUPPORTED`; Pix sem mudança (KDoc em `PaymentsApi`). → `RefundSupportTest`.
- `POST …/payments/{id}/refund` manual de um recebimento Smart POS → `422 REFUND_REQUIRES_PROVIDER`; o de um recebimento TEF segue aceito (H14 c, até a E25); um pedido integrado de recebimento TEF segue com a resposta de hoje (I10). → `IntegratedManualRefundTest` (ampliado), `CardRefundRequestTest`.
- Migração: `refund_request_method_ck` passa a `('PIX', 'CREDIT_CARD', 'DEBIT_CARD')` sem reescrever linhas. → `CardRefundRequestMigrationTest`.
- Contrato: a descrição de `/refund-requests` cita o estorno de cartão Smart POS só total e o `422 REFUND_PARTIAL_NOT_SUPPORTED`; a do `/refund` manual diz que um recebimento com devolução integrada (Pix; Smart POS desde a E24; o TEF segue manual até a E25) recebe `422 REFUND_REQUIRES_PROVIDER` e deve usar `/refund-requests` (I7); `api/openapi.yaml` regenerado; `check-api-breaking.sh main` sem `ERR`. → `./gradlew checkOpenApi`.

**Áreas tocadas:** `payments` (`application/PaymentRefundOrders.kt` (`support`), `PaymentsApi.kt` (KDoc de `refundSupport`)), `billing` (`application/RefundRequestService.kt`, `BillingErrorCodes.kt`, `web/RefundRequestsController.kt` e os DTOs dele (descrição), o controller do `/refund` manual (descrição)), `billing/V2026_11_30_1200__allow_card_refund_requests.sql`, `api/openapi.yaml`, `docs/ARCHITECTURE.md` (§12.2, uma linha), testes em `src/test/kotlin/com/zeny/hotel/billing/`.

**Tamanho:** ~50 min; 9 arquivos de produção (7 Kotlin + 1 migração + `openapi.yaml`).

**Depende de:** Task 2 (`refundSupport = SUPPORTED` do Smart POS, `PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED`, o estorno pela `PaymentsApi`).

**Interfaces:** consome as da Task 2; produz `REFUND_PARTIAL_NOT_SUPPORTED` e o método de cartão no pedido de reembolso, consumidos pela E25 e pela E04.

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.billing.*Refund*' --tests 'com.zeny.hotel.payments.*RefundSupport*' --tests 'com.zeny.hotel.billing.*SmartPos*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' checkOpenApi lint` → BUILD SUCCESSFUL.

**Fatia crítica:** não.
