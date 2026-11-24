# E15 do M7 — Pix na conta: recebimento no turno: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** receber por Pix numa conta do `billing` (pagamento comum ou sinal), mostrando a cobrança à recepção, e registrar o pagamento confirmado de forma assíncrona (`PaymentSucceeded`) no turno de caixa da regra H4, ou deixá-lo "a alocar" quando não há turno, com alocação manual e pendência no fechamento do dia. A devolução integrada é da E16 e a `cobv`, da E09 (H11).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E15", H1, H4, H10, H11, "Restrições e invariantes", "Base técnica herdada do M6" (trava da data, `ReportingApi`, entrada estrita) e o handoff da E02 (notas para a E15). `docs/roadmaps/roadmap-m3-hospedes-contas.md`, handoff da E08 ("Notas para o marco M7"). SPEC §5.10 (RF-CTA-06, 07, 10), §5.11 (RF-PAG-01), §8.2.7, §8.3; RN-03; RF-FEC-04 e RF-FEC-05. ARCHITECTURE §3.1, §7, §11, §12.2 ("Cobrança Pix") e §13. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Schemas, migrações e views de relatório`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo endofday`, `ZenyHotelManager - Testes de integração` e as capturas pendentes `… m7-pagamentos-fiscal E01`, `… E14`, `… E02` e as do M6 sobre `reporting` (E09, E13, E23). Código-modelo: `billing/application/PaymentService.kt` (`receive`, `PaymentSucceededListener`), `billing/domain/Payment.kt`, `billing/infrastructure/JdbcPaymentLedger.kt`, `billing/web/PaymentsController.kt`, `payments/PaymentsApi.kt` (`startPixCharge`, `sendPixCharge`, `pixCharge`), `payments/application/PixChargeChecks.kt` (como a cobrança segurada por divergência é lida), `reporting/application/EndOfDayPendingService.kt`, `reporting/application/ReportingApiService.kt`, `billing/V2026_10_20_0347__create_billing_report_views.sql`, `MilestoneM6EndToEndTest` e os testes `@EndOfDayIntegrationTest`.

**Architecture:** nenhuma aresta nova de módulo (`billing → payments` e `reporting` lendo views `report_*` já existem; `endofday → reporting` continua com as três operações).
- O `billing` guarda um **pedido de recebimento Pix** (`billing.pix_receipt`): conta, valor, depósito, turno e operador de quem pediu e a intenção. O `POST` grava o pedido e chama `PaymentsApi.startPixCharge` numa transação e, depois que ela retorna, `sendPixCharge` (fora de transação).
- O `PaymentSucceededListener` deixa de falhar para a intenção que tem pedido: registra o `Payment` (com `ON CONFLICT (payment_intent_id) DO NOTHING`) no turno da H4, ou marca o pedido `UNALLOCATED`. A alocação manual registra o `Payment` no turno aberto de quem aloca.
- O `reporting` lê os pedidos `UNALLOCATED` por uma view `report_*` do `billing` e os publica como pendência do fechamento (`EndOfDayPendingKind` novo).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, WireMock e Testcontainers nos testes.

**Riscos:**
- **autenticação ou autorização:** três endpoints novos na conta (`billing.payments.receive` para pedir e alocar, `billing.folios.read` para ler); o listener age como sistema em nome do operador do pedido (Tasks 1 e 2).
- **dado pessoal ou segredo:** o copia-e-cola traz a chave Pix do recebedor: fora do log, da trilha e de `toString` (Task 1).
- **cálculo de valor monetário:** o valor do pagamento registrado é o do pedido e o da intenção confirmada; depósito e esperado do turno (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `billing.pix_receipt` e view nova de relatório (Tasks 1 e 3).
- **concorrência:** reentrega do evento; confirmação × fechamento do turno; confirmação × alocação; confirmação × encerramento da conta; confirmação × avanço da data operacional (Tasks 2 e 3).

## Global Constraints

- RF-CTA-10: pedir a cobrança e alocar exigem turno de caixa aberto do próprio usuário (`422 CASHIER_SHIFT_REQUIRED`); H4: turno fechado nunca muda e `billing.payment.cashier_shift_id` segue `NOT NULL`.
- RN-03: `billing.payment` continua só inserido; o pedido de recebimento é uma linha de fluxo mutável (situação), como o turno de caixa, sem `DELETE`.
- Ordem das travas, a mesma em todo caminho: pedido de recebimento → turno → conta → data operacional (`BillingOperations.stamp()` chama `HotelApi.lockBusinessDate()`).
- Toda chamada ao provedor fora de transação: `startPixCharge` dentro da transação do `billing`, `sendPixCharge` depois que ela retorna (nunca num `afterCommit`); `sendPixCharge` recusa transação ativa.
- O copia-e-cola só sai na resposta HTTP com a intenção `PENDING`; nunca em log, trilha, exceção nem `toString`. Nenhum dado de cartão nem de pessoa nas tabelas e nos eventos novos.
- `payments` não chama `billing`; `notifications` não escuta `payments`; a aresta `endofday → reporting` não muda (H24 a do M6).
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key` (`@Idempotent`); o registro pelo evento é idempotente pela intenção (`payment_intent_uk`).
- Contrato: entrada estrita (§7) e `required` nos campos exigidos; `x-extensible-enum` para enum de resposta que cresce; `pattern` ECMA-262; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `check-api-breaking.sh` sem `ERR`.
- Auditoria: escrita `@Transactional` pública com `@Audited` (inclusive ação de sistema); retrato sem copia-e-cola e sem `txid`.
- Arredondamento só pela função única de `Money`.
- Migrações: pasta `billing`, versões posteriores a `V2026_11_23_1350`; privilégios e views `report_*` pelas convenções da nota de schemas.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Confirmação que chega com a conta já encerrada:** o pagamento não se perde nem entra em conta fechada; o pedido fica `UNALLOCATED` e a alocação pede a conta reaberta (`409 FOLIO_CLOSED`). Teste na Task 2.
2. **Evento reentregue, ou entregue junto com a alocação manual:** exatamente um `Payment` por intenção, nenhum `500` que deixe a publicação presa. Teste na Task 2.
3. **Turno fechando no mesmo instante da confirmação:** o pagamento entra no turno antes do fechamento (e no esperado dele) ou vai para outro turno aberto do operador ou "a alocar"; nunca num turno fechado. Teste concorrente na Task 2.
4. **Provedor fora do ar no `POST`:** `201` sem copia-e-cola e com o envio pendente; a leitura posterior mostra o QR quando o job enviar; a repetição com a mesma chave não cria outra cobrança. Teste na Task 1.
5. **Leitura de cobrança que não é mais pagável, ou de outra conta:** paga, vencida ou recusada não mostra copia-e-cola; pedido de outra conta é `404`; sem `billing.folios.read` é `403`. Teste na Task 1.

## Decisões do plano

- **D1 — pedido de recebimento** (`billing.pix_receipt`, domínio `PixReceipt`, id `PixReceiptId` na raiz do `billing`): `id`, `folio_id` (FK), `payment_intent_id` (único, opaco), `amount`, `deposit`, `requested_shift_id` (FK do turno), `requested_by`, `requested_at`, `status` (`AWAITING_PAYMENT`, `UNALLOCATED`, `RECORDED`), `confirmed_at` (o `succeededAt` do evento; nulo em `AWAITING_PAYMENT`), `payment_id` (FK de `billing.payment`; só em `RECORDED`), `version`. `CHECK`s amarram a situação às colunas. Transições: `AWAITING_PAYMENT → RECORDED | UNALLOCATED`, `UNALLOCATED → RECORDED`. A cobrança vencida ou recusada não muda o pedido (não há evento de vencimento): a leitura mostra a situação da intenção. *Alternativa descartada:* guardar o pedido no `payments` (ele não conhece conta nem turno, §3.1) ou criar o `Payment` já no `POST` (RN-03: pagamento só existe confirmado).
- **D2 — pedir a cobrança** (`PixReceiptService.request`, sem transação, que orquestra): `billing.payments.receive`; valor positivo nos limites do `PaymentDraft`; `expiresInMinutes` opcional de 1 a 10080 (padrão 30); numa transação (`@Audited billing.pix-receipt.request`): turno aberto do usuário travado (`CASHIER_SHIFT_REQUIRED`), conta travada e aberta (`FOLIO_CLOSED`), `PaymentsApi.startPixCharge` com a finalidade `billing.folio-payment` ou `billing.folio-deposit` e o destino `billing.folio`, e o pedido gravado; depois que ela retorna, `PaymentsApi.sendPixCharge`. Falha no envio não desfaz o pedido: a resposta sai sem copia-e-cola e o job da E14 envia. `422 PAYMENT_PIX_NOT_CONFIGURED` do `payments` sobe como está.
- **D3 — API** (`billing/web/PixReceiptsController.kt`):
  - `POST /api/v1/folios/{folioId}/pix-receipts` (`@Idempotent`, `201`): corpo `{amount, deposit, expiresInMinutes?}`;
  - `GET /api/v1/folios/{folioId}/pix-receipts` (cursor; filtro `status`) e `GET …/{id}`: `billing.folios.read`;
  - `POST …/{id}/allocate` (`@Idempotent`, `200`): D5.
  - Resposta `PixReceiptResponse`: `id`, `folioId`, `amount`, `deposit`, `status` (`x-extensible-enum`), `chargeStatus` (situação da intenção, `x-extensible-enum`), `requestStatus` (situação do envio), `txid`, `copyAndPaste` (só com a intenção `PENDING`), `expiresAt`, `held` (cobrança segurada por divergência, à espera da conciliação da E05), `requestedBy`, `requestedAt`, `confirmedAt`, `paymentId`. Erros: `404 PIX_RECEIPT_NOT_FOUND` (inclusive pedido de outra conta), `409 PIX_RECEIPT_NOT_UNALLOCATED`.
  - `PixChargeView` (`payments`) ganha `held: Boolean`, pela mesma leitura que o `PixChargeChecks` já usa (`ConfirmationDiscrepancyKind.HOLDING_PENDING`), exigida pela nota da E02 "mostrar ao operador a intenção segurada por divergência".
- **D4 — registro pelo evento** (`PaymentSucceededListener` → `PixReceiptService.confirm`, transação do listener, `@Audited billing.pix-receipt.confirm`, ator sistema): intenção com pagamento já registrado → ignora (como hoje); intenção da conta sem pagamento **e sem pedido** → continua falhando (anomalia visível no outbox); com pedido: trava o pedido; se já não está `AWAITING_PAYMENT`, nada; confere que o valor do evento é o do pedido (diferente: falha, sem registrar); escolhe o turno pela H4, com a linha travada: o `requested_shift_id` se aberto, senão o turno aberto de `requested_by`; trava a conta; com turno e conta aberta, carimba (`stamp()`, que trava a data) com `requested_by` como quem recebeu, registra o `Payment` (forma `PIX`, `deposit` do pedido, `paymentIntentId`) por `PaymentLedger.addIfAbsent` (`INSERT … ON CONFLICT (payment_intent_id) DO NOTHING`), marca `RECORDED` e `store.markChanged(folio)`; sem turno, ou com a conta encerrada, marca `UNALLOCATED` com `confirmed_at`.
- **D5 — alocação** (`PixReceiptService.allocate`, `@Transactional`, `@Audited billing.pix-receipt.allocate`): `billing.payments.receive`; trava o pedido (`409 PIX_RECEIPT_NOT_UNALLOCATED` fora de `UNALLOCATED`), o turno aberto de quem aloca (`CASHIER_SHIFT_REQUIRED`) e a conta (`FOLIO_CLOSED` se encerrada); registra o `Payment` no turno e em nome de quem aloca, com a data operacional corrente, pelo mesmo `addIfAbsent`; marca `RECORDED`.
- **D6 — "aparece na conta":** pela lista `GET …/pix-receipts?status=UNALLOCATED` da conta. O `FolioResponse` não muda: o saldo só conta pagamento registrado (RN-03), e um total "a alocar" no saldo esconderia que o dinheiro ainda não está em turno nenhum.
- **D7 — pendência do fechamento:** view `billing.report_unallocated_pix_receipts` (id do pedido, conta e número da conta, valor, `confirmed_at`); `ReportingQueries.unallocatedPixReceipts()`; `EndOfDayPending.pixReceipts` (`PendingPixReceipt`); `GET /api/v1/reports/end-of-day-pending` ganha `pixReceipts` (aditivo); `EndOfDayPendingKind.PIX_RECEIPT_UNALLOCATED`, referência = id do pedido, `detail` = `"Pix a alocar da conta <número>"` (sem valor nem nome, RN-13); o PDF do dia lista a pendência onde já lista as outras. A etapa 950 do fechamento não muda (transforma cada item em `EndOfDayIssue`).
- **D8 — documentação:** ARCHITECTURE §12.2, subseção nova "Recebimento Pix na conta (M7 E15)": pedido de recebimento, regra do turno (H4), "a alocar", ordem das travas, conta encerrada, D6 e D7, com as alternativas descartadas; KDoc do `PaymentSucceededListener` e do `BillingModule` em dia.

---

### Task 1: Pedido de recebimento Pix na conta: `POST` e leitura da cobrança

**Objetivo:** implementar D1, D2 e a parte de pedir e ler da D3 (inclusive `held` na `PixChargeView`).

**Áreas tocadas:**
- novos `billing/domain/PixReceipt.kt`, `billing/application/PixReceiptService.kt` (`request`, `get`, `list`), `billing/web/PixReceiptsController.kt`, `billing/web/PixReceiptDtos.kt`;
- `billing/Payments.kt` (`PixReceiptId`, `PixReceiptStatus`), `billing/application/PaymentPorts.kt` (`PixReceiptStore`), `billing/infrastructure/BillingPersistence.kt` ou arquivo novo de persistência do pedido, `billing/BillingErrorCodes.kt`, `billing/application/BillingSupport.kt` (`BillingAudit`);
- `payments/PaymentsApi.kt` e `payments/application/PaymentPixCharges.kt` (`held`);
- migração nova `billing/V2026_11_24_1000__create_pix_receipts.sql`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o contrato.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentsApi.startPixCharge(PixChargeRequest): PixChargeView`, `sendPixCharge(PaymentIntentId)`, `pixCharge(PaymentIntentId)`; `CashierStore.requireOpenShiftOf`; `BillingStore.folioForUpdate`; `BillingPaymentIntents`.
- Produz: `PixReceipt` (domínio, com `markRecorded(paymentId)` e `markUnallocated(confirmedAt)` já prontos para a Task 2); `PixReceiptStore` (`add`, `find(id)`, `forUpdate(id)`, `forUpdateByIntent(intentId: UUID)`, `page(folioId, status, afterId, limit)`, `save`); `PixReceiptService.request(folioId, amount, deposit, expiresInMinutes): PixReceiptView`; `PixChargeView.held: Boolean`.

**Critérios de aceite:**
- `POST` com `Idempotency-Key`, turno aberto e conta aberta, pelo `FAKE_PSP` (WireMock) → `201` com `txid`, `copyAndPaste`, `expiresAt`, `status = AWAITING_PAYMENT` e `chargeStatus = PENDING`; a intenção tem a finalidade `billing.folio-payment` (ou `billing.folio-deposit` com `deposit = true`) e o destino da conta; nenhum `billing.payment` nasce. Sem `Idempotency-Key` → `400`; repetido com a mesma chave → a mesma resposta e uma cobrança só. Teste: `PixReceiptsApiTest` (`@IntegrationTest`).
- Sem turno aberto → `422 CASHIER_SHIFT_REQUIRED` e nada gravado (nem pedido nem intenção); conta encerrada → `409 FOLIO_CLOSED`; sem `billing.payments.receive` → `403`; Pix sem provedor configurado → `422 PAYMENT_PIX_NOT_CONFIGURED`; valor não positivo, `expiresInMinutes` fora de 1..10080 ou campo desconhecido → `400`. Teste no `PixReceiptsApiTest`.
- Provedor fora do ar no envio → `201` sem `copyAndPaste`, `requestStatus = PENDING`; depois do envio pelo job, o `GET` mostra o copia-e-cola (Review Focus 4). Teste no `PixReceiptsApiTest`.
- `GET` e lista: exigem `billing.folios.read`; pedido de outra conta → `404 PIX_RECEIPT_NOT_FOUND`; com a intenção `SUCCEEDED`, `EXPIRED` ou `FAILED`, sem `copyAndPaste`; `held = true` quando a intenção tem divergência que a segura (Review Focus 5). Teste no `PixReceiptsApiTest`.
- Trilha `billing.pix-receipt.request` sem copia-e-cola nem `txid`; nada do copia-e-cola no log; `CHECK`s e FKs da tabela. Teste no `PixReceiptsApiTest` e num teste de migração do `billing`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 2: Registro pelo `PaymentSucceeded` no turno da H4, "a alocar" e alocação

**Objetivo:** implementar D4, D5 e D6.

**Áreas tocadas:**
- `billing/application/PaymentService.kt` (`PaymentSucceededListener`), `billing/application/PixReceiptService.kt` (`confirm`, `allocate`), `billing/domain/PixReceipt.kt`, `billing/domain/Payment.kt` (recebimento em nome do operador do pedido, se o `receive` atual não servir);
- `billing/application/PaymentPorts.kt` e `billing/infrastructure/JdbcPaymentLedger.kt` (`addIfAbsent`);
- `billing/web/PixReceiptsController.kt`, `billing/web/PixReceiptDtos.kt` (`allocate`), `billing/BillingErrorCodes.kt`, `billing/application/BillingSupport.kt`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais o contrato.

**Depende de:** Task 1 (`PixReceipt`, `PixReceiptStore`, `PixReceiptService`).

**Interfaces:**
- Consome: `PixReceiptStore.forUpdateByIntent`, `forUpdate`, `save`; `CashierStore.shiftForUpdate`, `openShiftOfForUpdate`, `requireOpenShiftOf`; `BillingOperations.stamp()`; `PaymentSucceeded`.
- Produz: `PaymentLedger.addIfAbsent(payment: Payment): Boolean`; `PixReceiptService.confirm(event: PaymentSucceeded)`; `PixReceiptService.allocate(folioId, id): PixReceiptView`; `POST …/pix-receipts/{id}/allocate`.

**Critérios de aceite:**
- Cobrança paga no `FAKE_PSP` e confirmada pelo webhook, e outra pelo job de polling → exatamente um `Payment` `PIX` em cada conta, com o valor do pedido, `paymentIntentId`, `receivedBy` = quem pediu, no turno guardado, somado ao esperado do turno e ao saldo da conta; com `deposit = true`, o pagamento é depósito; pedido `RECORDED` com `paymentId`. Teste: `PixReceiptConfirmationTest` (`@IntegrationTest`).
- Turno guardado já fechado e o operador com outro turno aberto → o pagamento entra no turno aberto; o turno fechado não muda (esperado e contagem iguais). Teste no `PixReceiptConfirmationTest`.
- Operador sem turno aberto → nenhum `Payment`, pedido `UNALLOCATED` com `confirmedAt`, visível em `GET …/pix-receipts?status=UNALLOCATED`; `POST …/allocate` por outro usuário com `billing.payments.receive` e turno aberto → `Payment` no turno e em nome de quem aloca, trilha `billing.pix-receipt.allocate`; sem turno → `422 CASHIER_SHIFT_REQUIRED`; sem a permissão → `403`; pedido que não está `UNALLOCATED` → `409 PIX_RECEIPT_NOT_UNALLOCATED`; sem `Idempotency-Key` → `400`. Teste: `PixReceiptAllocationTest`.
- Conta encerrada na confirmação → `UNALLOCATED`, sem `Payment`; alocar com a conta encerrada → `409 FOLIO_CLOSED`; reaberta, aloca (Review Focus 1). Teste no `PixReceiptAllocationTest`.
- Evento entregue duas vezes, e evento junto com `allocate` (barreira) → um `Payment`, nenhuma exceção; intenção da conta sem pedido e sem pagamento → o listener falha, como hoje; intenção `MANUAL` (com pagamento) → ignorada (Review Focus 2). Teste no `PixReceiptConfirmationTest`.
- Confirmação simultânea ao fechamento do turno guardado (barreira) → o pagamento está no turno e no esperado conferido, ou fora dele (outro turno ou `UNALLOCATED`); nunca num turno `CLOSED` (Review Focus 3). Teste: `PixReceiptConcurrencyTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Pendência do fechamento para o Pix "a alocar", trava da data e documentação

**Objetivo:** implementar D7 e D8 e provar a confirmação concorrente ao avanço da data operacional.

**Áreas tocadas:**
- migração nova `billing/V2026_11_24_1100__create_unallocated_pix_receipts_report_view.sql`;
- `reporting/ReportingApi.kt` (`EndOfDayPendingKind`), `reporting/application/ReportingQueries.kt`, `reporting/infrastructure/JdbcReportingQueries.kt`, `reporting/application/EndOfDayPendingService.kt`, `reporting/application/ReportingApiService.kt`, `reporting/web/ReportsController.kt` (e o DTO da resposta), `reporting/application/DayReportModel.kt` e `ReportDocuments.kt` (o PDF do dia);
- `docs/ARCHITECTURE.md` §12.2; KDoc do `PaymentSucceededListener` e do `BillingModule`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~50 min; 8 arquivos de produção, mais a migração, o documento e o contrato.

**Depende de:** Task 2 (situação `UNALLOCATED` gravada pelo `PixReceiptService.confirm`; `PixReceiptService.allocate`).

**Interfaces:**
- Consome: a tabela `billing.pix_receipt` (Task 1) e o `confirm`/`allocate` da Task 2.
- Produz: `EndOfDayPendingKind.PIX_RECEIPT_UNALLOCATED`; `EndOfDayPending.pixReceipts: List<PendingPixReceipt>`; `pixReceipts` em `GET /api/v1/reports/end-of-day-pending`.

**Critérios de aceite:**
- Pedido `UNALLOCATED` aparece em `GET /api/v1/reports/end-of-day-pending` (`pixReceipts`, com id, conta, número da conta, valor e `confirmedAt`) e em `ReportingApi.endOfDayPendingItems()` como `PIX_RECEIPT_UNALLOCATED` com `detail` `"Pix a alocar da conta <número>"`, sem valor nem nome; depois de alocado, some dos dois; `AWAITING_PAYMENT` e `RECORDED` nunca aparecem. Teste: no teste de pendências do `reporting` e num teste novo `UnallocatedPixReceiptPendingTest`.
- O fechamento do dia com as etapas reais registra a pendência como `EndOfDayIssue` da etapa `end-of-day-pending` e o PDF do dia a lista. Teste `@EndOfDayIntegrationTest`, filtrando pela própria referência.
- Confirmação do `PaymentSucceeded` concorrente ao avanço da data operacional (barreira, `@EndOfDayIntegrationTest`): a `businessDate` do `Payment` é a data vigente no commit dele, nunca uma data já fechada; o avanço espera o registro ou o registro carimba a data nova. Teste: `PixReceiptBusinessDateConcurrencyTest`.
- A view segue as convenções das views `report_*` (privilégios do papel de relatório, sem dado pessoal). Teste: `BillingReportViewsTest`.
- ARCHITECTURE §12.2 com a subseção "Recebimento Pix na conta (M7 E15)" (D8); contrato regenerado sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.endofday.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

## Notas para as próximas etapas

- **E16:** a devolução integrada segue o desenho do pedido de recebimento (o reembolso na conta só nasce com a devolução confirmada; turno pela H4; "a alocar"); `PAYMENT_REFUND_EXCEEDS_CONFIRMED` ainda cobre "intenção não confirmada".
- **E05:** o pedido `AWAITING_PAYMENT` de cobrança segurada por divergência (`held`) fica à espera da conciliação.
- **E09:** `cobv` (H11 b).
