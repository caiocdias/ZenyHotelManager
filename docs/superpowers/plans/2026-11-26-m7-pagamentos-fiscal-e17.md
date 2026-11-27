# E17 do M7 — Reembolso integrado na conta: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** reembolsar pelo provedor da intenção, com aprovação, um recebimento integrado da conta (Pix do `FAKE_PSP`), guardando o pedido de reembolso até o resultado da devolução; a linha de reembolso em `billing.payment` só nasce com a devolução confirmada, no turno da H4 ou "a alocar", e a recusada encerra o pedido e devolve o valor ao reembolsável.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E17", H4, H12, "Restrições e invariantes" e os handoffs da E15 (pedido de recebimento, regra do turno, "a alocar", ordem das travas, view e pendência) e da E16 (API de devolução, eventos, códigos de erro, "Notas para as próximas etapas" do plano da E16). SPEC §5.10 (RF-CTA-10, RF-CTA-15), §5.13 RF-FEC-05 (trava da data), RN-03, RN-12. ARCHITECTURE §3.1, §7 (idempotência, caso de uso com mais de uma transação, `x-extensible-enum`), §11 (views `report_*`), §12.2 ("Pix na conta: recebimento no turno (M7 E15)" e "Devolução Pix: pedido, verificação e divergências (M7 E16)"). Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Segurança, autenticação e autorização` (step-up, limite), `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Schemas, migrações e views de relatório` e as capturas pendentes `… m7-pagamentos-fiscal E15` e `… E16`. Código-modelo, todo no `billing`: `application/ReceiptRequestService.kt` (`request`, `confirm`, `allocate`), `application/ReceiptRequestCharges.kt` (envio depois da transação, sem `500`), `domain/ReceiptRequest.kt`, `infrastructure/JdbcReceiptRequests.kt`, `web/ReceiptRequestsController.kt` e `ReceiptRequestDtos.kt`, `application/PaymentService.kt` (`refund` manual, `authorize` com o limite `maxAmount`, `PaymentSucceededListener`), `domain/Payment.kt` (`PaymentRefunds`), as migrações `billing/V2026_11_24_1000__create_receipt_requests.sql` e `V2026_11_24_1100__create_receipt_requests_report_view.sql`, e no `reporting` a pendência `RECEIPT_UNALLOCATED` (`ReportingApi.kt`, `ReportingApiService.kt`, `EndOfDayPendingService.kt`, `ReportingQueries.kt`, `JdbcReportingQueries.kt`, `ReportsController.kt`, `DayReportModel.kt`). Testes-modelo: `ReceiptRequestsApiTest`, `ReceiptRequestConfirmationTest`, `ReceiptRequestAllocationTest`, `ReceiptRequestConcurrencyTest`, `ReceiptRequestMigrationTest`, `ReceiptRequestEnumMirrorTest`, `UnallocatedReceiptRequestPendingTest`, `EndOfDayUnallocatedReceiptTest`, `PaymentsApiTest`.

**Architecture:** o `billing` ganha o **pedido de reembolso** (`billing.refund_request`), irmão do pedido de recebimento da E15, e a rota `/folios/{folioId}/refund-requests`. Nenhuma aresta nova: `billing → payments` (chamada e eventos) e `reporting → billing` (views) já existem.
- **Pedir** (`RefundRequestService.request`, transacional): confere permissão, valor e reembolsável (contando os pedidos em andamento), aprovação de superior (step-up com o limite), trava turno e conta, chama `PaymentsApi.requestRefund` e grava o pedido; o envio (`RefundRequestSending.send` → `PaymentsApi.sendRefund`) roda depois que a transação retorna, como o `ReceiptRequestCharges`.
- **Resultado** (`RefundRequestListeners`, `@ApplicationModuleListener`): `PaymentRefunded` registra a linha de reembolso no turno da H4 ou deixa "a alocar"; `PaymentRefundFailed` encerra o pedido.
- **Alocar** e **pendência do fechamento** como na E15.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Spring Security 7, Hibernate 7.4, Flyway 12, WireMock e Testcontainers nos testes.

**Riscos:**
- **autenticação ou autorização:** reembolso é ação sensível (step-up por aprovação de superior, RN-12) com o limite `maxAmount` sobre o total reembolsado, contando os pedidos em andamento; leitura com `billing.folios.read`; alocação com permissão (Tasks 1 e 2).
- **cálculo de valor monetário:** reembolsável = pago − reembolsado − pedidos em andamento; a confirmação com valor diferente do pedido; o total nunca passa do pago, nem com pedidos simultâneos nem com reembolso manual e integrado misturados (Tasks 1 e 2).
- **concorrência:** dois pedidos simultâneos do mesmo recebimento; confirmação × alocação; confirmação × fechamento de turno; confirmação × avanço da data operacional (Tasks 1, 2 e 3).
- **dado pessoal ou segredo:** o motivo do reembolso é texto livre e pode trazer dado de pessoa: vai ao pedido e à linha de reembolso (como o manual), nunca à trilha, à view `report_*`, ao log nem à resposta do pedido (Tasks 1 e 3).
- **migração ou escrita destrutiva de dados:** tabela nova `billing.refund_request` (mutável só pelas transições, nunca apagada) e view nova `billing.report_refund_requests` (Tasks 1 e 3).
- **parsing de entrada externa não confiável:** corpo do `POST …/refund-requests` (`paymentId`, `amount`, `reason` livre), header de aprovação, `?status=&cursor=&limit=` da lista e o caminho do `allocate`: entrada estrita (ARCHITECTURE §7), `status` fora do enum → `400`, cursor ilegível → `400 INVALID_CURSOR`, UUID inválido → `400` (Tasks 1 e 2).

## Global Constraints

- RN-03: `billing.payment` só recebe `INSERT`; a linha de reembolso só nasce da devolução confirmada (`PaymentRefunded`); o pedido de reembolso nunca é apagado e só muda pelas transições da D1.
- A linha de reembolso tem `payment_intent_id` nulo (`payment_kind_ck`): a idempotência do registro pelo evento vem da trava e da situação do pedido, nunca do índice da intenção.
- H4: turno guardado no pedido se ainda aberto; senão o turno aberto de quem pediu; senão "a alocar". Turno fechado nunca muda.
- Ordem das travas em todo caminho: pedido de reembolso, turno, conta, data operacional (no carimbo, `BillingOperations.stamp` → `HotelApi.lockBusinessDate()`); no pedir, que ainda não tem pedido: turno, conta e depois a intenção e a devolução no `payments`.
- Toda chamada ao provedor fora de transação: `PaymentsApi.sendRefund` só depois que a transação de `request` retorna, nunca num `afterCommit`; o envio que falha não vira `500` nem libera a `Idempotency-Key` (ARCHITECTURE §7, caso de uso com mais de uma transação).
- A devolução vai pelo provedor da intenção do recebimento original (a `PaymentsApi` já garante); o recebimento cuja intenção é `MANUAL` segue o reembolso manual de hoje, sem mudança de comportamento. O `POST …/payments/{paymentId}/refund` (manual) **não muda de comportamento** nesta etapa, nem para recebimento integrado (ruling do I5: a restrição é decisão do usuário, levada ao fim do lote); ele só passa a contar os pedidos em andamento no reembolsável.
- `payments` não chama `billing`; o `billing` só reage aos eventos `PaymentRefunded` e `PaymentRefundFailed`, casando pelo `refundId`.
- Nenhum texto do provedor em log, trilha, tabela ou resposta; o motivo da recusa é o código estável da `PaymentRefundFailed`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem o motivo (texto livre, H10) e sem referência do provedor.
- API: `POST` com efeito financeiro exige `Idempotency-Key`; entrada estrita; enums de resposta que crescem saem como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change* (`.github/scripts/check-api-breaking.sh`); `api/openapi.yaml` regenerado por `./gradlew updateOpenApi`.
- Views `report_*`: uma linha por registro, sem filtro; coluna publicada não muda de nome nem de sentido; `GRANT SELECT` e `REVOKE` de DML ao papel da aplicação.
- Migrações na pasta `billing`, versões posteriores a `V2026_11_24_1200`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Reembolso integrado e manual misturados no mesmo recebimento, e dois pedidos ao mesmo tempo:** o total (registrado + em andamento) nunca passa do pago; um passa e o outro recebe `422 REFUND_EXCEEDS_REFUNDABLE`; o manual de um recebimento integrado com pedido em andamento também respeita o total. Task 1.
2. **Confirmação que chega com o turno de quem pediu fechado ou a conta encerrada:** nunca muda turno fechado; vai ao turno aberto do mesmo operador ou fica "a alocar"; a conta encerrada também fica "a alocar". Task 2.
3. **Evento repetido ou fora de ordem:** `PaymentRefunded` reentregue não cria segunda linha; `PaymentRefundFailed` de um pedido já encerrado não muda nada; evento sem pedido, com valor diferente ou de outro destino é tratado como na E15 (anomalia visível no outbox ou ignorado). Task 2.
4. **Recebimento que não pode ir pelo provedor:** recebimento `MANUAL` no `refund-requests` → `422 REFUND_REQUEST_NOT_INTEGRATED`; provedor desligado → `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` sem nada gravado; recebimento ainda "a alocar" não tem pagamento para reembolsar. Task 1.
5. **Pendência "a alocar" no fechamento do dia:** aparece com referência opaca e só números/códigos; some depois da alocação; o avanço da data nunca registra o reembolso numa data já fechada. Task 3.

## Decisões do plano

- **D1 — pedido de reembolso** (`billing/domain/RefundRequest.kt`, tabela `billing.refund_request`): `id`; `folio_id`; `payment_id` (o recebimento original, FK `(payment_id, folio_id) → billing.payment (id, folio_id)`); `method` e `deposit` (copiados do original, para a linha de reembolso repetir a forma e a marca, como o `check_payment_refund` exige); `amount` (`> 0` e `<= 1000000`); `reason` (texto do motivo, normalizado por `Payment.reason`; vai à linha de reembolso, nunca à trilha); `refund_id` (a devolução do `payments`, opaca, `UNIQUE`); `requested_shift_id`, `requested_by`, `requested_at`; `approval_id`, `approved_by` (ambos nulos ou ambos preenchidos); `status` (`RefundRequestState`; o `payments` já tem um `RefundRequestStatus` com outro sentido, a situação do envio); `settled_at` (instante da confirmação ou da recusa: o `refundedAt`/`failedAt` do evento); `failure_code` (só em `FAILED`, `[A-Z][A-Z0-9_]{0,39}`); `refund_payment_id` (a linha de reembolso, só em `RECORDED`, FK `(refund_payment_id, folio_id)`); `version`. Situações (`RefundRequestState`): `AWAITING_REFUND → RECORDED | UNALLOCATED | FAILED` e `UNALLOCATED → RECORDED`, garantidas por `CHECK` de coerência e trigger de transição, como o `receipt_request`; trigger que recusa `DELETE`. Índices: `(folio_id, id)`, `(payment_id)` (soma dos em andamento) e parcial `WHERE status = 'UNALLOCATED'`.
- **D2 — pedir** (`billing/application/RefundRequestService.kt`, `request(folioId: FolioId, paymentId: PaymentId, amount: Money, reason: String?, approvalToken: String?): RefundRequestView`, `@Audited billing.refund-request.request`, `@Transactional`). Ordem: `billing.folios.read`; `PaymentDraft.requireAmount`; `Payment.reason`; turno aberto do próprio usuário (`422 CASHIER_SHIFT_REQUIRED`); conta travada e aberta (`409 FOLIO_CLOSED`); recebimento da conta: o `paymentId` vem no corpo, então inexistente **ou de outra conta** → `400 UNKNOWN_PAYMENT` com o campo `paymentId` (ARCHITECTURE §7, "Erros", H16 do M6; o de outra conta é tratado como inexistente para não revelar recebimento de outra conta, escolha registrada); a intenção do recebimento pela `PaymentsApi.intent`: provedor `MANUAL` → `422 REFUND_REQUEST_NOT_INTEGRATED` ("use o reembolso manual"); reembolsável = `billing.domain.PaymentRefunds` com os pedidos `AWAITING_REFUND` e `UNALLOCATED` do mesmo recebimento somados ao reembolsado (parâmetro novo `pending: Money` com padrão zero, para os testes de domínio existentes não mudarem; `RefundRequestStore.pendingAmountOf(paymentId, excluding = null)`) (`422 PAYMENT_NOT_REFUNDABLE` para reembolso, `422 REFUND_EXCEEDS_REFUNDABLE` acima); aprovação pelo mesmo `SensitiveAction` do reembolso manual (`billing.payment.refund`, `billing.payments.refund`, `billing.payment:<id>`, limite `maxAmount` sobre o cumulativo com os em andamento): sem aprovação `403 APPROVAL_REQUIRED`; depois `PaymentsApi.requestRefund(intentId, amount)` (as recusas dela, como `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`, sobem ao operador sem gravar nada) e o pedido `AWAITING_REFUND`. Nenhuma linha em `billing.payment`.
  - A aprovação é conferida antes de `requestRefund` (como no manual, as regras do `billing` vêm antes da aprovação; a conexão do provedor só a `PaymentsApi` sabe): com aprovação e provedor desligado, o operador recebe `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` depois de o superior aprovar; nada é gravado (a transação volta). O desenvolvedor confere e relata se o consumo do token de aprovação volta junto.
  - Trilha: o pedido grava a entrada `billing.refund-request.request` do `billing`, além das duas do `payments` aninhadas (`payments.refund.request` e `payments.refund.order`, handoff da E16); custo aceito (três entradas para um pedido, cada uma da sua entidade).
  - O `POST /folios/{folioId}/payments/{paymentId}/refund` (manual) **não muda** (ruling do I5): continua aceito em qualquer recebimento, agora contando os pedidos em andamento no reembolsável (`422 REFUND_EXCEEDS_REFUNDABLE`). *Alternativas levadas ao usuário no fim do lote:* bloquear o manual em recebimento integrado (`422`), recomendada pelo revisor de arquitetura; aceitá-lo só quando o `payments` prova que não devolve (`PAYMENT_REFUND_NOT_SUPPORTED` ou `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`) e sem pedido em andamento.
  - Recebimento ainda "a alocar" (E15): não há `billing.payment` para reembolsar; o operador aloca antes e depois reembolsa. *Alternativa descartada:* reembolsar o pedido de recebimento "a alocar" direto, que criaria um reembolso sem recebimento na conta (o `check_payment_refund` exige o original).
  - *Alternativa descartada para o contrato:* o mesmo `POST …/refund` devolvendo `201` com o pagamento (manual) ou `202` com o pedido (integrado): resposta polimórfica, ruim para o SDK gerado.
- **D3 — enviar** (`billing/application/RefundRequestSending.kt`, `send(id, fallback): RefundRequestView`, sem transação): `PaymentsApi.sendRefund(refundId)` e relê; nenhuma exceção escapa (log só com `ExceptionClasses.chain`), como o `ReceiptRequestCharges`.
- **D4 — HTTP** (`billing/web/RefundRequestsController.kt`, `RefundRequestDtos.kt`, base `/folios/{folioId}/refund-requests`): `POST /folios/{folioId}/refund-requests` (corpo `paymentId`, `amount` e `reason`, todos `required` (o motivo é exigido como no `RefundPaymentRequest`: `@NotBlank`, até 200 caracteres; ARCHITECTURE §7, "Contrato", H20 do M6); header de aprovação como o `/refund`; `Idempotency-Key`; `201`; *alternativa descartada:* `POST /folios/{f}/payments/{p}/refund-requests`, que dividiria o recurso em duas bases), `GET /folios/{folioId}/refund-requests?status=&cursor=&limit=` e `GET /folios/{folioId}/refund-requests/{refundRequestId}` (`billing.folios.read`; outra conta `404 REFUND_REQUEST_NOT_FOUND`), `POST /folios/{folioId}/refund-requests/{refundRequestId}/allocate` (Task 2; `Idempotency-Key`). `RefundRequestView`/resposta: `id`, `folioId`, `paymentId`, `method`, `amount`, `deposit`, `status` (`x-extensible-enum`), `requestedBy`, `requestedAt`, `approvalId`, `approvedBy`, `settledAt`, `failureCode`, `refundPaymentId` e `provider` (`refundStatus`: `REQUESTED`, `SUCCEEDED`, `FAILED`; `sending`: `PENDING`, `SENT`, `FAILED`, `DISMISSED`; ambos `x-extensible-enum`, lidos da `PaymentsApi.refund`, pelos espelhos do `billing` `RefundProviderStatus` e `RefundSending` em `billing/Payments.kt`, no molde de `ReceiptChargeStatus`/`ReceiptChargeSending`; a lista lê a `PaymentsApi.refund` linha a linha, o mesmo N+1 que a E15 deixou para a E05), sem o motivo (texto livre) e sem dado do provedor. O `refundable` do `PaymentView` (calculado em `PaymentService.kt`, a partir do `PaymentRow` de `PaymentPorts.kt`) passa a descontar os pedidos em andamento (Task 2; descrição da propriedade no contrato atualizada; `refunded` continua só as linhas registradas).
- **D5 — resultado** (`billing/application/RefundRequestService.kt`, `confirm(event: PaymentRefunded)`, `fail(event: PaymentRefundFailed)`, `@Audited`, `@Transactional`; ouvintes em `RefundRequestListeners`, `@ApplicationModuleListener`, ignoram `targetType != billing.folio`):
  - `confirm`: pedido pelo `refundId` travado; ausente → falha (anomalia visível no outbox, como a E15); fora de `AWAITING_REFUND` → nada (reentrega); valor diferente do pedido → falha sem registrar; turno pela H4 (o guardado se `OPEN`, senão o aberto de quem pediu, ambos travados), conta travada; com turno e conta aberta, a linha `REFUND` nasce por `billing.domain.PaymentRefunds.refund` com o reembolsável calculado **sem o próprio pedido** (`pendingAmountOf(paymentId, excluding = pedido.id)`; senão um pedido do valor total se recusaria a si mesmo) (forma, depósito e motivo do pedido, aprovação do pedido, carimbo com `postedBy = requested_by`) e o pedido fica `RECORDED`; senão `UNALLOCATED` com `settled_at`.
  - `fail`: pedido travado; `AWAITING_REFUND` → `FAILED` com o código e `settled_at`; já `FAILED` → nada; outra situação → falha (anomalia).
- **D6 — alocar** (`allocate(folioId, id): RefundRequestView`, `@Audited billing.refund-request.allocate`): `billing.payments.refund` (quem pode reembolsar aloca o reembolso já aprovado; sem novo step-up: a aprovação é a do pedido); só `UNALLOCATED` (`409 REFUND_REQUEST_NOT_UNALLOCATED`); turno aberto de quem aloca (`422 CASHIER_SHIFT_REQUIRED`) e conta aberta (`409 FOLIO_CLOSED`); a linha nasce no turno e em nome de quem aloca, com a data corrente e o reembolsável sem o próprio pedido (como na D5), e o pedido fica `RECORDED`. *Alternativa descartada:* `billing.payments.receive`, como a alocação do recebimento: daria a quem só recebe o poder de lançar uma saída de dinheiro.
- **D7 — pendência do fechamento** (Task 3): view `billing.report_refund_requests` (todas as colunas da D1 menos `reason` e `version`), `EndOfDayPendingKind.REFUND_UNALLOCATED`, item `"reembolso <method> a alocar da conta <número>"` com o id do pedido; `EndOfDayPending.refundRequests` (último parâmetro, padrão vazio), campo `refundRequests` na resposta de `GET /api/v1/reports/end-of-day-pending` (aditivo), no `day-report` e na exportação CSV/XLSX das pendências (aba "Reembolsos a alocar" em `ReportDocuments.kt`, como a dos recebimentos, ARCHITECTURE §12.2 da E15, D7). A aresta `endofday → reporting` não muda.
- **D8 — documentação:** ARCHITECTURE §12.2, subseção nova "Reembolso integrado na conta (M7 E17)" (D1 a D7, alternativas, custos aceitos: o reembolso com pedido `FAILED` ao provedor fica `AWAITING_REFUND` até `retry`/`dismiss` no `payments`; o recebimento "a alocar" precisa ser alocado antes de reembolsado; o `refundable` publicado passa a descontar os pedidos em andamento, mudança de sentido documentada no contrato; o `/refund` manual segue aceito em recebimento integrado até a decisão do usuário; o `paymentId` de outra conta responde `400 UNKNOWN_PAYMENT` e não o `422` da regra "Erros" da §7 (H16 do M6), para não revelar recebimento de outra conta, com a alternativa `422` descartada).

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus). Obrigatória: a etapa muda o contrato público (`/api/v1/folios/{folioId}/refund-requests`, DTOs, enum de pendência, campo novo em `end-of-day-pending` e na exportação) e a persistência (tabela `billing.refund_request`, view `billing.report_refund_requests`).
- **Rodada 0:** bloqueado, 5 Importantes: risco de parsing ausente em `Riscos:`; o reembolsável com os pedidos em andamento recusaria o próprio pedido no registro; a exportação CSV/XLSX das pendências ficaria sem a aba nova; áreas tocadas sem `PaymentService`/`PaymentPorts` e Task 1 acima do teto; bloquear o `/refund` manual de recebimento integrado é decisão do usuário. Mais 8 Menores. Corrigidos; o último virou ruling (o `/refund` manual não muda; as alternativas vão ao usuário no fim do lote).
- **Rodada 1:** bloqueado por 2 Importantes novos, criados pela correção: `paymentId` no corpo com `404` em vez do `400 UNKNOWN_*` da §7; `reason` opcional no schema, mas exigido pelo servidor. Corrigidos, com a descrição do `refundPayment` na Task 2.
- **Rodada 2:** aprovado com notas; 1 Menor incorporado (o `400 UNKNOWN_PAYMENT` para recebimento de outra conta registrado na D8 com a regra que contraria).
- **Notas:** sem ADRs no projeto. Não verificado pelo revisor: se o consumo do token de aprovação volta com a transação (o desenvolvedor confere e relata); o comportamento do PSP real (E09).

---

### Task 1: Pedido de reembolso integrado: tabela, pedir, enviar e ler pela API

**Objetivo:** implementar D1, D2, D3 e D4 (menos a alocação e o `refundable` do `PaymentView`).

**Áreas tocadas:**
- migração nova `billing/V2026_11_26_1000__create_refund_requests.sql`;
- `billing/Payments.kt` (`RefundRequestId`, `RefundRequestState`, `RefundProviderStatus`, `RefundSending`), `billing/BillingErrorCodes.kt` (`UNKNOWN_PAYMENT`, `REFUND_REQUEST_NOT_INTEGRATED`, `REFUND_REQUEST_NOT_FOUND`, `REFUND_REQUEST_NOT_UNALLOCATED`);
- novos `billing/domain/RefundRequest.kt`, `billing/application/RefundRequestService.kt` (`request`, `get`, `list`, `reread`; a porta `RefundRequestStore` no mesmo arquivo ou em `PaymentPorts.kt`), `billing/application/RefundRequestSending.kt`, `billing/infrastructure/JdbcRefundRequests.kt`, `billing/web/RefundRequestsController.kt`, `billing/web/RefundRequestDtos.kt`;
- `billing/application/PaymentService.kt` (o `/refund` manual conta os pedidos em andamento), `billing/domain/Payment.kt` (`PaymentRefunds` com `pending`), `billing/application/BillingSupport.kt` (`BillingAudit`);
- `api/openapi.yaml` (regenerado);
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o contrato.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentsApi.intent`, `PaymentsApi.requestRefund(intentId: PaymentIntentId, amount: Money): RefundView`, `PaymentsApi.sendRefund(refundId: UUID): RefundView`, `PaymentsApi.refund(refundId: UUID): RefundView?`, `Authorization.requireOrApproval`, `CashierStore`, `BillingStore.folioForUpdate`, `PaymentLedger`.
- Produz: `RefundRequest` (com `markRecorded(paymentId, settledAt)`, `markUnallocated(settledAt)`, `markFailed(code, settledAt)`, `markAllocated(paymentId)`, `requireUnallocated()`), `RefundRequestStore` (`add`, `save`, `find`, `forUpdate`, `forUpdateByRefund(refundId: UUID)`, `pendingAmountOf(paymentId: PaymentId, excluding: RefundRequestId?): Money`, `page`), `RefundRequestService.request/get/list/reread`, `RefundRequestView`, `RefundRequestSending.send(id: RefundRequestId, fallback: RefundRequestView?): RefundRequestView`, os códigos de erro da D2.

**Critérios de aceite:**
- `POST /folios/{folioId}/refund-requests` de um recebimento Pix confirmado pelo `FAKE_PSP` (WireMock): sem `Idempotency-Key` → `400`; sem aprovação → `403 APPROVAL_REQUIRED`, nada gravado; com aprovação → `201` com o pedido `AWAITING_REFUND`, `provider.sending = SENT`, um único `PUT /pix/{e2eid}/devolucao/{id}` no WireMock, trilha `billing.refund-request.request` com solicitante e aprovador e sem o motivo; nenhuma linha nova em `billing.payment`; repetir com a mesma chave devolve o mesmo pedido sem outro `PUT`. Teste: `RefundRequestsApiTest`.
- Valor acima do reembolsável contando os pedidos em andamento → `422 REFUND_EXCEEDS_REFUNDABLE`; dois pedidos simultâneos que juntos passam do pago → um `201` e um `422` (Review Focus 1). Teste no `RefundRequestsApiTest` (o simultâneo com barreira).
- Recebimento `MANUAL` no `refund-requests` → `422 REFUND_REQUEST_NOT_INTEGRATED`; reembolso → `422 PAYMENT_NOT_REFUNDABLE`; recebimento inexistente e recebimento de outra conta → `400 UNKNOWN_PAYMENT` (campo `paymentId`); conta encerrada → `409 FOLIO_CLOSED`; sem turno → `422 CASHIER_SHIFT_REQUIRED`; provedor desligado, com aprovação → `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; em todos, nada gravado e nenhum `PUT` (Review Focus 4). Teste no `RefundRequestsApiTest`.
- Entrada estrita: `amount` com mais de 2 casas ou não positivo, `paymentId` não UUID, `reason` ausente, em branco ou com mais de 200 caracteres, campo exigido ausente, `status` fora do enum na lista e cursor ilegível → `400` com o `code` da convenção (`INVALID_CURSOR` no cursor), nada gravado. Teste no `RefundRequestsApiTest`.
- Mistura: num recebimento integrado com um pedido em andamento, o `/refund` manual que passa do total (registrado + em andamento) → `422 REFUND_EXCEEDS_REFUNDABLE`; o que cabe passa, como hoje (Review Focus 1). Teste no `RefundRequestsApiTest`.
- Provedor fora do ar no envio: `201` com `provider.sending = PENDING`, sem `500`. Teste no `RefundRequestsApiTest`.
- Leitura: `GET` lista (filtro `status`) e lê um pedido; pedido de outra conta → `404 REFUND_REQUEST_NOT_FOUND`; sem `billing.folios.read` → `403`. Teste no `RefundRequestsApiTest`.
- Reembolso manual de um recebimento `MANUAL` segue como hoje: o `PaymentsApiTest` existente continua verde sem edição (regressão).
- Migração: transições válidas e inválidas, `CHECK` de coerência, `DELETE` recusado, FKs; a lista do `CHECK` de `status` igual a `RefundRequestState`. Teste: `RefundRequestMigrationTest`. Os espelhos `RefundProviderStatus` e `RefundSending` amarrados aos enums do `payments` (`RefundView.status`, `RefundRequestStatus`) como no `ReceiptRequestEnumMirrorTest`. Teste: `RefundRequestEnumMirrorTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

### Task 2: Resultado da devolução na conta: confirmação no turno da H4, "a alocar", recusa e alocação

**Objetivo:** implementar D5, D6 e o `refundable` do `PaymentView` (D4).

**Áreas tocadas:**
- `billing/application/RefundRequestService.kt` (`confirm`, `fail`, `allocate`), novo `billing/application/RefundRequestListeners.kt`;
- `billing/web/RefundRequestsController.kt` (`allocate`), `billing/web/PaymentDtos.kt` (descrição de `refundable`), `billing/web/PaymentsController.kt` (descrição do `refundPayment`: o reembolsável desconta também os pedidos em andamento), `billing/application/PaymentService.kt` (o `refundable` da view desconta os em andamento), `billing/application/PaymentPorts.kt` (o `PaymentRow` traz o em andamento), `billing/infrastructure/JdbcPaymentLedger.kt` (a consulta soma os pedidos `AWAITING_REFUND` e `UNALLOCATED`), `billing/application/BillingSupport.kt` (`BillingAudit`);
- `api/openapi.yaml` (regenerado);
- testes.

**Tamanho:** ~55 min; 9 arquivos de produção, mais o contrato.

**Depende de:** Task 1 (`RefundRequest` e transições, `RefundRequestStore.forUpdateByRefund` e `pendingAmountOf`, `RefundRequestService`, controller).

**Interfaces:**
- Consome: `PaymentRefunded(intentId, refundId, …, refundedAt)` e `PaymentRefundFailed(intentId, refundId, purpose, targetType, targetId, amount, code, failedAt)` do `payments`; `billing.domain.PaymentRefunds.refund`; `RefundRequestStore.pendingAmountOf(paymentId, excluding)`; `CashierStore.shiftForUpdate`, `openShiftOfForUpdate`, `requireOpenShiftOf`; `BillingOperations.stamp`.
- Produz: `RefundRequestService.confirm(event: PaymentRefunded)`, `fail(event: PaymentRefundFailed)`, `allocate(folioId: FolioId, id: RefundRequestId): RefundRequestView`; `POST …/refund-requests/{id}/allocate`.

**Critérios de aceite:**
- A devolução confirmada (job de verificação do `payments` com `DEVOLVIDO` no WireMock, ou `payments.application.PaymentRefunds.apply` direto) registra exatamente uma linha `REFUND` na conta, na forma e com o motivo do pedido, no turno guardado se aberto; com ele fechado, no turno aberto do mesmo operador; o pedido fica `RECORDED` com `refundPaymentId`; reentrega do evento não cria segunda linha; um pedido do valor total do recebimento confirma e registra a linha (o reembolsável exclui o próprio pedido). Teste: `RefundRequestConfirmationTest`.
- Sem turno aberto de quem pediu, ou com a conta encerrada → `UNALLOCATED`, nenhuma linha, nenhum turno fechado muda; aparece em `GET …/refund-requests?status=UNALLOCATED`; a alocação por quem tem `billing.payments.refund` registra a linha no turno de quem aloca, com trilha `billing.refund-request.allocate`; sem a permissão → `403`; fora de `UNALLOCATED` → `409 REFUND_REQUEST_NOT_UNALLOCATED`; a alocação de um pedido do valor total registra a linha; id do caminho não UUID → `400` (Review Focus 2). Teste: `RefundRequestAllocationTest`.
- A devolução recusada (`NAO_REALIZADO`) encerra o pedido `FAILED` com `failureCode = PROVIDER_NOT_DONE`, nenhuma linha na conta, e o valor volta ao reembolsável: um novo pedido do mesmo valor passa. Teste no `RefundRequestConfirmationTest`.
- Evento sem pedido → a publicação falha sem registrar; valor diferente do pedido → falha sem registrar; `PaymentRefundFailed` de pedido `RECORDED` → falha; evento de outro destino → ignorado (Review Focus 3). Teste no `RefundRequestConfirmationTest`.
- Confirmação × alocação e confirmação × fechamento do turno guardado, com barreira: uma linha só, turno fechado intacto. Teste: `RefundRequestConcurrencyTest`.
- `PaymentView.refundable` desconta os pedidos `AWAITING_REFUND` e `UNALLOCATED`; `refunded` só as linhas. Teste no `RefundRequestConfirmationTest`.
- Verificação da fatia: os mesmos comandos da Task 1.

### Task 3: Pendência do fechamento do reembolso "a alocar", trava da data e documentação

**Objetivo:** implementar D7 e D8 e provar a trava da data operacional no registro do reembolso.

**Áreas tocadas:**
- migração nova `billing/V2026_11_26_1100__create_refund_requests_report_view.sql`;
- `reporting/ReportingApi.kt` (`REFUND_UNALLOCATED`), `reporting/application/ReportingApiService.kt`, `reporting/application/EndOfDayPendingService.kt`, `reporting/application/ReportingQueries.kt`, `reporting/infrastructure/JdbcReportingQueries.kt`, `reporting/web/ReportsController.kt`, `reporting/application/DayReportModel.kt`, `reporting/application/ReportDocuments.kt` (aba "Reembolsos a alocar");
- `docs/ARCHITECTURE.md` §12.2;
- `api/openapi.yaml` (regenerado);
- testes.

**Tamanho:** ~55 min; 8 arquivos de produção, mais a migração, o contrato e o documento.

**Depende de:** Task 2 (`RefundRequestService.confirm`, que grava os pedidos `UNALLOCATED` que a pendência e os testes usam).

**Interfaces:**
- Consome: `billing.refund_request` (Task 1) pela view nova; `EndOfDayPendingItem`, `EndOfDayPendingKind`.
- Produz: view `billing.report_refund_requests`; `EndOfDayPendingKind.REFUND_UNALLOCATED`; `EndOfDayPending.refundRequests`; campo `refundRequests` em `GET /api/v1/reports/end-of-day-pending`.

**Critérios de aceite:**
- O pedido `UNALLOCATED` aparece em `GET /api/v1/reports/end-of-day-pending` (`refundRequests`, só id, número da conta, forma e valor) e em `ReportingApi.endOfDayPendingItems()` como `REFUND_UNALLOCATED`; some depois da alocação. Teste: `UnallocatedRefundRequestPendingTest` (filtrando pelas próprias referências).
- A exportação das pendências (`GET /api/v1/reports/end-of-day-pending/csv` e `/xlsx`) traz a aba "Reembolsos a alocar" com o pedido. Teste: `UnallocatedRefundExportTest` (no molde do `UnallocatedReceiptExportTest`).
- O fechamento do dia com as etapas reais levanta a pendência (etapa 950) e a linha do `day-report`. Teste: `EndOfDayUnallocatedRefundTest` (`@EndOfDayIntegrationTest`).
- A confirmação concorrente ao avanço da data operacional nunca registra o reembolso numa data já fechada (duas ordens forçadas, como o `ReceiptRequestBusinessDateConcurrencyTest`). Teste: `RefundRequestBusinessDateConcurrencyTest` (`@EndOfDayIntegrationTest`).
- View: uma linha por pedido em qualquer situação, sem `reason` nem `version`, só `SELECT` para o papel da aplicação. Teste no `BillingReportViewsTest` ou em `RefundRequestReportViewTest` (novo).
- ARCHITECTURE escrita (D8): `grep -n "Reembolso integrado na conta (M7 E17)" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.endofday.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E04:** a caução por Pix (cobrança seguida de devolução do excedente) pode usar o pedido de reembolso integrado; o estorno de cartão é outro contrato (E03).
- **E05:** pedidos `AWAITING_REFUND` parados (pedido `FAILED` ao provedor) e divergências de devolução entram na conciliação.
- **E05:** N+1 na lista de pedidos de reembolso (a `PaymentsApi.refund` por linha), como na lista de recebimentos.
- **E12:** aviso em tempo real quando um pedido de reembolso vira `UNALLOCATED` ou `FAILED`; pendência do fechamento para pedido `AWAITING_REFUND` antigo.
