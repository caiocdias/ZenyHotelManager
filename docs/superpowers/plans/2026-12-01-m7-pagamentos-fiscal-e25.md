# E25 do M7 — Estorno de cartão TEF com aprovação — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical; os passos usam checkbox (`- [ ]`).

**Goal:** estornar a venda TEF (e a captura TEF da E19) pela conta, como ação sensível com aprovação, pelo pedido de reembolso integrado da E17/E24, com o estorno feito no terminal e reportado pelo cliente no contrato de duas fases (H14 a, H19).

**Architecture:** o TEF não tem provedor a chamar: o estorno TEF é uma devolução da E16 (`payments.refund`, `PaymentRefunded`/`PaymentRefundFailed`) **sem** pedido ao provedor nem cadência de consulta. O `payments` grava a devolução `REQUESTED` com um prazo de reporte (`payments.tef_refund`, o mesmo `zeny.payments.tef.intent-validity` da venda), o cliente passa o estorno no terminal e reporta o resultado por terminal e NSU (`payments.tef_refund_report`, *append-only*, no molde de `card_authorization_report` da E19). O aprovado confirma a devolução pela `PaymentRefunds.apply` (o `billing` registra a linha de reembolso pelo `PaymentRefunded`, como na E17); a recusa a falha; o job `payments-tef-expiry` falha a devolução vencida, e um aprovado depois disso vira a divergência `REFUNDED_AFTER_FAILURE` que já existe, sem linha na conta. No `billing`, o `refundSupport` do TEF vira `SUPPORTED`, o pedido de reembolso integrado passa a aceitá-lo (com a aprovação da E17 e o "só total" da E24) e ganha o `card-result` do estorno; a regra H14 c manda o TEF para `/refund-requests` sem código novo.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Flyway 12, PostgreSQL 18, Testcontainers 2, Gradle 9.8 (`./gradlew`).

**Spec:** a seção "E25 — Estorno de cartão TEF com aprovação" de `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md` (no workspace, `etapa.md`), com a H14, a H18 e a H19 do mesmo roadmap e os handoffs da E03 (contrato TEF de duas fases por `code`), E17 (pedido de reembolso integrado), E19 (terminal+NSU como operação só) e E24 (método de cartão no pedido, "só total"); `docs/payments/provider-port-matrix.md` (linha da devolução de cartão); SPEC §5.10 (RF-CTA-15), §5.11 (RF-PAG-02, RF-PAG-06), §8.2.8; ARCHITECTURE §3.1, §7, §8.3, §12.2 ("Cartão TEF (M7 E03)", "Pré-autorização TEF (M7 E19)", "Reembolso integrado na conta (M7 E17)", "Estorno Smart POS (M7 E24)") e §13.

**Riscos:** autenticação ou autorização (o estorno pela conta exige `billing.payments.refund` e a aprovação de superior da E17, RN-12; o `card-result` do estorno é endpoint novo com permissão); cálculo de valor monetário (só total: valor pedido = valor confirmado da intenção, sem devolução anterior; o valor reportado pelo terminal conferido contra o da devolução antes de confirmar dinheiro saindo); concorrência (reporte × vencimento do job; dois reportes do mesmo par; dois pedidos de estorno da mesma venda; o par terminal+NSU entre três tabelas sem índice comum); parsing de entrada externa não confiável (o `CardReport` do cliente, corpo estrito).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; o reporte do estorno usa o `CardReport` existente (recusa de PAN, `400 CARD_NUMBER_NOT_ACCEPTED`, formatos do M3) e o corpo estrito `CardResultRequest`; as colunas novas repetem os `CHECK` de `payments.card_authorization_report` (terminal e adquirente com no máximo 12 dígitos; sem coluna `pan`, `card_number` nem `cvv`).
- Imutabilidade (RN-03): o estorno é linha nova (`payments.refund`, `payments.tef_refund_report`, `billing.payment` com `refund_of_id`); a intenção confirmada continua `SUCCEEDED`; `payments.tef_refund` e `payments.tef_refund_report` nunca são apagados nem editados (gatilhos `refuse_delete` e de recusa de `UPDATE`, como `card_authorization_report`).
- Grafo de módulos (ARCHITECTURE §3.1): nenhuma aresta nova (`ModularityTest` igual); `payments` não chama `billing`; o `billing` reage a `PaymentRefunded`/`PaymentRefundFailed` como na E17, sem mudança no ouvinte.
- Idempotência: `POST …/refund-requests` e o `card-result` novo exigem `Idempotency-Key` (`@Idempotent`); o reporte é idempotente por terminal e NSU normalizados (o mesmo reporte devolve o mesmo `outcome`, sem segundo evento).
- Um terminal e um NSU são uma operação só (E19): o par do estorno já gravado como venda/captura (`card_transaction`) ou como reporte de pré-autorização/liberação (`card_authorization_report`) é `409 CARD_REPORT_CONFLICT`, e vice-versa; a corrida entre tabelas sem índice comum fica para a E05 (custo da §12.2 da E19, estendido).
- Ação sensível (RN-12): o pedido do estorno passa pela aprovação da E17 (`403 APPROVAL_REQUIRED` sem ela), auditado com solicitante e aprovador; o reporte do resultado exige `billing.payments.refund` **ou** ser quem pediu aquele estorno (a aprovação do pedido já cobriu a ação; o terminal está com o estorno passado e o `403` mandaria desfazê-lo), sem nova aprovação; a trilha registra quem reportou (I1 da revisão de arquitetura).
- Estorno de cartão só total, uma devolução por venda (decisão da E24): `PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` no `payments`, `REFUND_PARTIAL_NOT_SUPPORTED` na conta, antes da aprovação.
- Arredondamento: só a função única de `Money`; nenhuma conta de valor além de comparação.
- Migrações só aditivas (produção desde 2026-12-03), com versão acima de `V2026_11_30_1200` (a maior da branch; a da `main` é `V2026_11_29_1300`): `payments/V2026_12_01_1000__create_tef_refunds.sql` (Task 1) e `payments/V2026_12_01_1100__create_tef_refund_reports.sql` (Task 2); nenhum `CHECK` existente muda. A versão anterior da `api` sobe com elas aplicadas; ela não vence nem lê o estorno TEF (custo aceito na §12.2, Task 3).
- Contrato: enum de resposta que cresce sai como `x-extensible-enum` (`RefundSending.CLIENT_REPORT`); campo novo de resposta é opcional e anulável; `api/openapi.yaml` regenerado com `./gradlew updateOpenApi` e versionado; `.github/scripts/check-api-breaking.sh main` sem `ERR`.
- Log: nenhum `WARN` novo no caminho feliz (o `RefundRequestSending` loga `WARN` em qualquer exceção do `sendRefund`: o estorno TEF não pode lançar ali).
- Comandos com limite de tempo e sem laço de espera: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon …`, um Gradle por vez.
- Commits em pt-BR, com o trailer `Soul: desenvolvedor` (ou `Soul: testador`) no bloco final de trailers (sem linha em branco antes do `Co-Authored-By`).

## Review Focus

1. Reporte aprovado na corrida com o vencimento do job (os dois travam a intenção e depois a devolução): exatamente um desfecho — `RECORDED` com um `PaymentRefunded`, ou a devolução `FAILED` pelo vencimento e o reporte `DISCREPANCY` com a divergência `REFUNDED_AFTER_FAILURE`, sem `PaymentRefunded`. Teste `TefRefundReportConcurrencyTest` (Task 2).
2. O mesmo terminal+NSU reportado como estorno e antes (ou depois) como venda, captura, pré-autorização ou liberação: `409 CARD_REPORT_CONFLICT` sem gravar nada, nos dois sentidos. Teste `TefRefundPairAcrossKindsTest` (Task 2).
3. O reporte aprovado repetido depois de a conta registrar o reembolso (o cliente não recebeu a primeira resposta): o mesmo `RECORDED`, sem segundo `PaymentRefunded` nem segunda linha de reembolso. Testes `TefRefundReportTest` (Task 2) e `TefRefundRequestTest` (Task 3).
4. Dois pedidos de estorno simultâneos da mesma venda TEF: um passa; o outro recebe `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` ou `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`, sem gravar nada. Teste `TefRefundOrdersTest` (Task 1).
5. `card-result` de estorno num pedido de reembolso Pix ou Smart POS (confirmados pelo provedor): `409 REFUND_REQUEST_NOT_TEF` sem reportar nada ao `payments`; pedido de outra conta: `404 REFUND_REQUEST_NOT_FOUND`; operador sem `billing.payments.refund`: `403`. Teste `TefRefundRequestTest` (Task 3).

## Interfaces

Nomes e tipos fixados por este plano (pacote base `com.zeny.hotel.payments`, salvo indicação):

- `PaymentsApi.requestRefund(intentId, amount)` (assinatura igual) aceita a intenção do provedor `TEF` `SUCCEEDED` (venda ou captura da E19). Recusas do TEF, nesta ordem, sem gravar nada: intenção não confirmada, `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; TEF desligado (`zeny.payments.tef.enabled = false`), `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; valor ≠ valor confirmado ou já com devolução não recusada, `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` (na corrida, `PAYMENT_REFUND_EXCEEDS_CONFIRMED` da trava). Grava a devolução (`PaymentRefunds.request`) e a linha `payments.tef_refund(refund_id, expires_at, created_at)` com `expires_at = requested_at + zeny.payments.tef.intent-validity`; **sem** `refund_check` e sem pedido ao provedor.
- `RefundRequestStatus.CLIENT_REPORT` (novo valor): o estorno TEF, que nada envia; é o `requestStatus` de toda devolução TEF.
- `RefundView.expiresAt: Instant? = null` (novo, último parâmetro): o prazo do reporte do estorno TEF; nulo nas outras devoluções.
- `PaymentsApi.sendRefund(refundId)` na devolução TEF: não envia nada e devolve a devolução relida (fora de transação, como hoje); nunca lança por ser TEF. `PaymentsApi.refund(refundId)` lê a devolução TEF (com `CLIENT_REPORT` e `expiresAt`).
- `application/TefRefunds.kt`: `interface TefRefundStore { fun add(refundId: UUID, expiresAt: Instant, now: Instant); fun expiresAt(refundId: UUID): Instant?; fun overdue(now: Instant, limit: Int): List<UUID> }` (as `REQUESTED` com `expires_at <= now`, as mais vencidas primeiro) e o serviço `TefRefunds` com `fun expire(refundId: UUID): Boolean` (sob a trava intenção → devolução, só se `REQUESTED` e vencida: `PaymentRefunds.fail(refundId, TefRefunds.EXPIRED_CODE, now)`; devolve se venceu agora).
- Códigos de falha estáveis (formato de `PaymentIdentifiers.isFailureCode`): `TEF_REFUND_EXPIRED` (vencida pelo job) e `TEF_REFUND_DECLINED` (recusada no terminal).
- `TefExpiryJob.run()` ganha uma terceira passagem, na mesma rodada e com o mesmo lote: as devoluções TEF vencidas (`TefRefunds.expire`), cada uma isolada, log só com as classes.
- `PaymentsApi.reportCardRefundResult(refundId: UUID, report: CardReport): CardReportOutcome` (Task 2), no contrato de duas fases, idempotente por terminal e NSU normalizados:
  - devolução inexistente ou que não é TEF: `IllegalArgumentException` (erro de programação; o `billing` confere antes);
  - trava a intenção e depois a devolução (a ordem da `PaymentRefunds` e do job);
  - par já gravado em `tef_refund_report`: mesma devolução e mesmos dados → repete o `outcome` gravado, sem efeito; outra devolução ou outros dados → `409 CARD_REPORT_CONFLICT`;
  - par já gravado em `card_transaction` (qualquer `kind`) ou `card_authorization_report` (qualquer `kind`) → `409 CARD_REPORT_CONFLICT`;
  - valor ≠ valor da devolução (sem o par gravado) → `422 CARD_AMOUNT_MISMATCH`, sem gravar;
  - aprovado com a devolução `REQUESTED` (também com o prazo passado e o job ainda não rodado: custo aceito, como a venda TEF) → grava o reporte `RECORDED` e `PaymentRefunds.apply(refundId, RefundObservation.Refunded, now)` (`PaymentRefunded`) → `RECORDED`;
  - aprovado com a devolução `FAILED` (vencida ou recusada) → grava o reporte `DISCREPANCY` e `apply(Refunded)` (divergência `REFUNDED_AFTER_FAILURE`, sem evento) → `DISCREPANCY`;
  - aprovado com a devolução `SUCCEEDED` por outro NSU → grava o reporte `DISCREPANCY`, sem outro efeito (a E05 concilia) → `DISCREPANCY`;
  - recusado com a devolução `REQUESTED` → grava o reporte `DECLINED` e `apply(NotDone("TEF_REFUND_DECLINED"))` (`PaymentRefundFailed`) → `DECLINED`; recusado com ela final → nada gravado → `DECLINED`;
  - o `23505` do índice único do par (corrida de dois reportes) → `409 CARD_REPORT_CONFLICT`, nunca `500`.
- `CardPayments.inAnotherKind` e `CardAuthorizations.requireNotInAnotherKind` passam a conferir também `tef_refund_report` (Task 2).
- `PaymentsApi.refundSupport` (Task 3): intenção `TEF` `SUCCEEDED` (venda ou captura) → `SUPPORTED` com o TEF ligado, `PROVIDER_NOT_CONFIGURED` com ele desligado; `TEF` não confirmada → `NOT_SUPPORTED`.
- `billing` (Task 3): `RefundSending.CLIENT_REPORT`; `RefundRequestProvider.expiresAt: Instant?` e `RefundRequestProviderResponse.expiresAt` (anulável, opcional); `BillingErrorCodes.REFUND_REQUEST_NOT_TEF` (`409`); `RefundRequestService.reportCardResult(folioId: FolioId, id: RefundRequestId, report: CardReport): CardReportOutcome` (o `CardReportOutcome` do `billing`; permissão: `billing.payments.refund` ou o ator corrente é o `requestedBy` do pedido), auditado `billing.refund-request.card-result`; `POST /api/v1/folios/{folioId}/refund-requests/{refundRequestId}/card-result`, `operationId = reportRefundCardResult`, `@Idempotent`, corpo `CardResultRequest` e resposta `CardResultResponse` (os da E03, reaproveitados).

## Revisão de arquitetura

- **Veredito:** aprovado com notas (rodada 0, `revisor-arquitetura`, opus), 0 Crítico, 4 Importantes, 5 Menores; todos aplicados neste plano, sem re-revisão.
- **Correções feitas:** I1 — o `card-result` do estorno aceita `billing.payments.refund` ou quem pediu aquele estorno (senão o `403` desfaria no terminal o estorno de quem pediu com aprovação de superior); I2 — descrições do contrato que ficariam erradas (`PaymentsController.refundPayment`, `requestRefund` e KDocs) entram na Task 3; I3 — `CardCaptureTest` e `CardResultAttackTest` mudam de propósito pela H14 c e entram no comando da Task 3; I4 — alternativas descartadas (tabelas próprias, prazo, recusa final, permissão) na §12.2 e no handoff; m1 — §13; m2 — dois custos aceitos novos; m3 — reporte com o TEF desligado depois do pedido; m4 — seleção do job pela devolução `REQUESTED`; m5 — o cliente lê o terminal e o NSU da venda no `card` do recebimento original (o `PaymentResponse` já os expõe).
- **Notas não verificadas pelo revisor:** a semântica real do estorno no TEF escolhido (NSU novo ou o da venda) fica para a E10.

---

### Task 1: Estorno TEF pedido no `payments`, lido e vencido

**Objetivo:** a `PaymentsApi` pede, lê e "envia" (sem envio) o estorno da venda ou da captura TEF, só total, com prazo de reporte; o job do TEF falha a devolução vencida com `PaymentRefundFailed`.

**Critérios de aceite:**
- `requestRefund` numa intenção TEF `SUCCEEDED` (venda e captura) grava a devolução `REQUESTED`, a linha `tef_refund` com o prazo e nenhum `refund_check` nem `provider_request`; devolve `requestStatus = CLIENT_REPORT` e `expiresAt` — `TefRefundOrdersTest`.
- Recusas na ordem das Interfaces (não confirmada; TEF desligado; parcial; segunda devolução; corrida de dois pedidos com duas transações reais → um passa, o outro `PARTIAL_NOT_SUPPORTED` ou `EXCEEDS_CONFIRMED`), sem gravar nada — `TefRefundOrdersTest`.
- `sendRefund` da devolução TEF devolve a devolução relida sem lançar e sem chamar provedor; `refund(id)` a lê — `TefRefundOrdersTest`.
- O job vence a devolução `REQUESTED` de prazo passado: `FAILED` com `TEF_REFUND_EXPIRED` e um `PaymentRefundFailed`; a de prazo futuro e a já final não mudam; rodar de novo não publica outro evento — `TefRefundExpiryTest`.
- O `refundSupport` do TEF segue `NOT_SUPPORTED` nesta fatia (a virada é da Task 3): `RefundSupportTest` sem edição.
- Migração sobre banco com linhas existentes, sem `UPDATE`/`DELETE` possível em `tef_refund` — `TefRefundMigrationTest`.

**Áreas tocadas:** `payments/application` (`PaymentRefundOrders.kt`, `TefRefunds.kt` novo), `payments/infrastructure` (`TefRefundPersistence.kt` novo, `TefExpiryJob.kt`), `payments/PaymentsApi.kt` (`RefundView`, `RefundRequestStatus`, KDoc de `requestRefund`/`sendRefund`), `db/migration/payments/V2026_12_01_1000__create_tef_refunds.sql`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~50 min; 6 arquivos de produção.

**Depende de:** nenhuma.

**Fatia crítica:** não.

- [ ] Escrever `TefRefundOrdersTest`, `TefRefundExpiryTest` e `TefRefundMigrationTest` (`@IntegrationTest`; intenção TEF confirmada pelo `reportCardResult`; captura pela pré-autorização da E19) com os critérios acima; rodar e ver falhar.
- [ ] Migração `V2026_12_01_1000__create_tef_refunds.sql`: `payments.tef_refund` (`refund_id` PK e FK para `payments.refund`, `expires_at`, `created_at`), gatilhos de recusa de `DELETE` e `UPDATE`, índice para a seleção do job (a seleção filtra `payments.refund.status = 'REQUESTED'`; um comentário na migração registra que, na escala de 30 UHs, o histórico vencido varrido é irrelevante), privilégios do papel da aplicação no molde de `V2026_11_29_1200`.
- [ ] `TefRefundStore`/`TefRefunds` e a persistência; o ramo TEF em `PaymentRefundOrders.request` (recusas e gravação), `send` (sem envio) e `refund` (leitura); `RefundRequestStatus.CLIENT_REPORT` e `RefundView.expiresAt`; a terceira passagem do `TefExpiryJob`.
- [ ] Rodar `timeout 1800 ./gradlew --no-daemon test --tests '*TefRefund*' --tests '*RefundSupport*' --tests '*PaymentRefund*' --tests '*TefExpiry*' --tests '*RefundCheck*'` e `./gradlew lint`: verde.
- [ ] Commit `Pede e vence o estorno TEF no payments (E25 do M7)` com `Soul: desenvolvedor`.

### Task 2: Reporte do estorno TEF em duas fases

**Objetivo:** o terminal reporta o resultado do estorno pela `PaymentsApi`, idempotente por terminal e NSU, com o aprovado tardio como divergência e o par terminal+NSU único entre as três tabelas de reporte.

**Critérios de aceite:**
- Cada linha de `reportCardRefundResult` nas Interfaces (aprovado/recusado × `REQUESTED`/`FAILED`/`SUCCEEDED`; replay com o mesmo `outcome` e sem segundo evento; outros dados → `409`; valor diferente → `422` sem gravar; devolução de Pix ou inexistente → `IllegalArgumentException`) — `TefRefundReportTest`.
- O aprovado depois do vencimento: reporte `DISCREPANCY`, divergência `REFUNDED_AFTER_FAILURE` uma vez (o replay não grava outra), nenhum `PaymentRefunded` — `TefRefundReportTest`.
- Estorno pedido com o TEF ligado, TEF desligado depois, reporte aprovado: continua `RECORDED` (como a intenção já criada, `PaymentsProperties.Tef`) — `TefRefundReportTest`.
- Par cruzado nos dois sentidos (estorno depois de venda, captura, pré-autorização e liberação com o mesmo par; e venda/pré-autorização depois de um estorno com o par) → `409 CARD_REPORT_CONFLICT` sem gravar — `TefRefundPairAcrossKindsTest`.
- Corridas com duas transações reais: reporte aprovado × job de vencimento (Review Focus 1); dois reportes do mesmo par para duas devoluções (um grava, o outro `409`) — `TefRefundReportConcurrencyTest`.
- Migração: tabela *append-only* (sem `UPDATE`/`DELETE`), `CHECK` de formato que recusam PAN no banco, índice único do par — `TefRefundReportMigrationTest`.

**Áreas tocadas:** `payments/application` (`TefRefundReports.kt` novo, `CardPayments.kt`, `CardAuthorizations.kt`, `PaymentIntentService.kt` delegando, `PaymentsAudit.kt`), `payments/infrastructure` (`TefRefundReportPersistence.kt` novo), `payments/PaymentsApi.kt` (`reportCardRefundResult` e KDoc), `db/migration/payments/V2026_12_01_1100__create_tef_refund_reports.sql`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~55 min; 8 arquivos de produção.

**Depende de:** Task 1 (`TefRefundStore`, o ramo TEF da devolução).

**Fatia crítica:** sim (cálculo de valor monetário: confere o valor reportado e confirma a devolução que tira dinheiro do hotel).

- [ ] Escrever `TefRefundReportTest`, `TefRefundPairAcrossKindsTest`, `TefRefundReportConcurrencyTest` e `TefRefundReportMigrationTest` com os critérios acima; rodar e ver falhar.
- [ ] Migração `V2026_12_01_1100__create_tef_refund_reports.sql`: `payments.tef_refund_report` com as colunas e os `CHECK` de `card_authorization_report` (sem `kind`; `refund_id` FK para `payments.tef_refund`; `result`, `outcome` em `RECORDED`/`DISCREPANCY`/`DECLINED`, `reported_by`, `reported_at`), índice único `(terminal_id, nsu) WHERE nsu IS NOT NULL`, gatilhos *append-only* e privilégios.
- [ ] `TefRefundReports` (o reporte pelas regras das Interfaces, `@Audited`, trilha da linha gravada) e a persistência; `PaymentsApi.reportCardRefundResult` delegando; a conferência do par em `CardPayments.inAnotherKind` e `CardAuthorizations.requireNotInAnotherKind`.
- [ ] Rodar `timeout 1800 ./gradlew --no-daemon test --tests '*TefRefund*' --tests '*Card*' --tests '*PaymentRefund*'` e `./gradlew lint`: verde.
- [ ] Commit `Reporta o estorno TEF em duas fases (E25 do M7)` com `Soul: desenvolvedor`.

### Task 3: Estorno TEF pela conta, com aprovação, e contrato

**Objetivo:** o `refundSupport` do TEF vira `SUPPORTED`; a conta pede o estorno TEF pelo pedido de reembolso integrado (aprovação, só total) e recebe o resultado do terminal pelo `card-result` do pedido; a H14 c manda o TEF para `/refund-requests`; contrato e ARCHITECTURE em dia.

**Critérios de aceite:**
- Estorno TEF sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, `201` com `provider.sending = CLIENT_REPORT` e `provider.expiresAt`, trilha `billing.refund-request.request` com solicitante e aprovador; parcial → `422 REFUND_PARTIAL_NOT_SUPPORTED` antes da aprovação — `TefRefundRequestTest`.
- `card-result` aprovado → `200 RECORDED`, e a conta registra exatamente uma linha de reembolso (turno da H4 ou "a alocar"); replay → mesmo `RECORDED`, nenhuma segunda linha; recusado → `200 DECLINED`, pedido `FAILED` e valor de volta ao reembolsável; aprovado depois do vencimento pelo job → `200 DISCREPANCY`, pedido `FAILED`, nenhuma linha — `TefRefundRequestTest`.
- `card-result` em pedido Pix ou Smart POS → `409 REFUND_REQUEST_NOT_TEF`; de outra conta → `404`; quem pediu com aprovação de superior, sem `billing.payments.refund`, reporta (`200`); outro operador sem `billing.payments.refund` → `403`; corpo com campo desconhecido ou PAN → `400` — `TefRefundRequestTest`.
- `/refund` manual de recebimento TEF → `422 REFUND_REQUIRES_PROVIDER`; com o TEF desligado, aceito (H14 c) — `IntegratedManualRefundTest` (casos TEF atualizados: a mudança de comportamento é a decisão H14 c do usuário). Mudança deliberada pela H14 c também em `CardResultAttackTest` (`the manual refund of a TEF payment still respects the refundable limit`, linhas ~281-305: o caso passa a rodar com o TEF desligado, mantendo o limite cumulativo testado) e em `CardCaptureTest` (`a capture intent is not refundable by the provider`, linhas ~211-218: a captura passa a `SUPPORTED` com o TEF ligado).
- `refundSupport`: TEF confirmado (venda e captura) `SUPPORTED`, TEF desligado `PROVIDER_NOT_CONFIGURED`, TEF não confirmado `NOT_SUPPORTED` — `RefundSupportTest` (casos TEF atualizados).
- `./gradlew checkOpenApi` verde com `api/openapi.yaml` regenerado; `.github/scripts/check-api-breaking.sh main` sem `ERR`.

**Áreas tocadas:** `payments/application/PaymentRefundOrders.kt` (`support`), `payments/PaymentsApi.kt` (KDoc de `refundSupport`), `billing/Payments.kt` (`RefundSending`), `billing/web/PaymentsController.kt` (descrição do `refundPayment`: "o cartão TEF segue manual até a E25" deixa de valer), `billing/BillingErrorCodes.kt`, `billing/application/BillingSupport.kt` (código de trilha), `billing/application/RefundRequestService.kt` (`reportCardResult`, `expiresAt` na view, KDoc de `requireWholeCardRefund`), `billing/web/RefundRequestsController.kt` (descrição do `requestRefund`: fluxo TEF com `201`, `provider.sending = CLIENT_REPORT` e `provider.expiresAt`, o estorno no terminal e o `card-result` antes do prazo; "só total" para todo cartão; o terminal e o NSU da venda original lidos no `card` do recebimento original; KDoc da classe), `billing/web/RefundRequestDtos.kt`, `api/openapi.yaml`, `docs/ARCHITECTURE.md` §12.2 (seção nova "Estorno TEF (M7 E25)"; **custos aceitos:** rollback da `api` não vence nem lê o estorno TEF; aprovado na janela até a rodada do job fica `RECORDED`; segundo aprovado por outro NSU só como reporte `DISCREPANCY`; corrida do par entre três tabelas para a E05; estorno recusado sem caminho manual, como Pix e Smart POS; o recebimento TEF reembolsado à mão antes da E25 não tem devolução no `payments` e só o "só total" e o reembolsável do `billing` seguram um estorno integrado dele (como o custo (b) da E24); o aprovado depois do vencimento tirou dinheiro sem linha na conta nem caminho manual até a E05. **Alternativas descartadas:** (a) coluna `expires_at` anulável em `payments.refund` em vez da tabela `payments.tef_refund` (mexe na tabela da devolução de todos os provedores); (b) `card_transaction` com `kind = REFUND` e `refund_id`, ou `card_authorization_report`, em vez de `tef_refund_report` (a lista de transações por intenção e o cartão mostrado no recebimento passariam a ver o estorno; a pré-autorização não é a mesma entidade); (c) chave própria do prazo do estorno em vez de `zeny.payments.tef.intent-validity` (mais uma configuração sem caso de uso distinto até a E10); (d) manter a devolução `REQUESTED` depois da recusa no terminal até o job vencê-la, em vez de encerrá-la (a recusa é definitiva no contrato TEF; tentar de novo é pedido novo com nova aprovação, como a recusa da venda); (e) só `billing.payments.refund`, ou `billing.payments.receive` como na E03, para o reporte (o primeiro desfaria o estorno de quem pediu com aprovação; o segundo deixaria reportar estorno quem só recebe); §13, linha do `payments-tef-expiry` com a terceira passagem), `docs/payments/provider-port-matrix.md` (linha da devolução de cartão TEF), testes em `src/test/kotlin/com/zeny/hotel/billing/` e `…/payments/`.

**Tamanho:** ~55 min; 9 arquivos de produção (mais contrato e docs).

**Depende de:** Task 1, Task 2.

**Fatia crítica:** não (a aprovação e o limite são os da E17, reaproveitados).

- [ ] Escrever `TefRefundRequestTest` e atualizar os casos TEF de `IntegratedManualRefundTest` e `RefundSupportTest`; rodar e ver falhar.
- [ ] A virada do `refundSupport` do TEF; `RefundSending.CLIENT_REPORT` e o `expiresAt` na view e no DTO; `REFUND_REQUEST_NOT_TEF`; `RefundRequestService.reportCardResult` (`billing.payments.refund`, pedido desta conta, cartão e sem operação de terminal, delega ao `payments`; nada gravado no `billing`); o endpoint com a descrição do contrato de duas fases do estorno (o `card-result` da E03 como modelo: `RECORDED` confirme o estorno no terminal; `DISCREPANCY` desfaça se puder; `DECLINED` nada a confirmar; `4xx` de validação desfaça; `409 CARD_REPORT_CONFLICT` não desfaça; `5xx` repita) e a descrição de `RequestRefundRequest` (Pix ou cartão).
- [ ] `./gradlew updateOpenApi`; ARCHITECTURE §12.2 e matriz.
- [ ] Rodar `timeout 1800 ./gradlew --no-daemon test --tests '*Refund*' --tests '*ReceiptRequest*' --tests '*CardCapture*' --tests '*CardResultAttack*' --tests '*ExtensibleEnum*' checkOpenApi`, `./gradlew lint` e `.github/scripts/check-api-breaking.sh main`: verde, sem `ERR`.
- [ ] Commit `Estorna o cartão TEF pela conta com aprovação (E25 do M7)` com `Soul: desenvolvedor`.
