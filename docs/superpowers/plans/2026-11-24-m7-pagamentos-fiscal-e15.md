# E15 do M7 — Pix na conta: recebimento no turno: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** receber por Pix numa conta do `billing` (pagamento comum ou sinal), mostrando a cobrança à recepção, e registrar o pagamento confirmado de forma assíncrona (`PaymentSucceeded`) no turno de caixa da regra H4, ou deixá-lo "a alocar" quando não há turno, com alocação manual e pendência no fechamento do dia. A devolução integrada é da E16 e a `cobv`, da E09 (H11).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E15", H1, H4, H10, H11, "Restrições e invariantes", "Base técnica herdada do M6" (trava da data, `ReportingApi`, entrada estrita) e o handoff da E02 (notas para a E15). `docs/roadmaps/roadmap-m3-hospedes-contas.md`, handoff da E08 ("Notas para o marco M7"). SPEC §5.10 (RF-CTA-06, 07, 10), §5.11 (RF-PAG-01), §8.2.7, §8.3; RN-03; RF-FEC-04 e RF-FEC-05. ARCHITECTURE §3.1, §7, §11, §12.2 ("Cobrança Pix") e §13. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Schemas, migrações e views de relatório`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Módulo endofday`, `ZenyHotelManager - Testes de integração` e as capturas pendentes `… m7-pagamentos-fiscal E01`, `… E14`, `… E02` e as do M6 sobre `reporting` (E09, E13, E23). Código-modelo: `billing/application/PaymentService.kt` (`receive`, `PaymentSucceededListener`), `billing/domain/Payment.kt`, `billing/infrastructure/JdbcPaymentLedger.kt`, `billing/web/PaymentsController.kt`, `payments/PaymentsApi.kt` (`startPixCharge`, `sendPixCharge`, `pixCharge`), `payments/application/PixChargeChecks.kt` (como a cobrança segurada por divergência é lida), `reporting/application/EndOfDayPendingService.kt`, `reporting/application/ReportingApiService.kt`, `billing/V2026_10_20_0347__create_billing_report_views.sql`, `fnrh.report_submissions` (view com uma linha por fato, filtrada pelo `reporting`), `MilestoneM6EndToEndTest` e os testes `@EndOfDayIntegrationTest`.

**Architecture:** nenhuma aresta nova de módulo (`billing → payments` e `reporting` lendo views `report_*` já existem; `endofday → reporting` continua com as três operações).
- O `billing` guarda um **pedido de recebimento** (`billing.receipt_request`), neutro quanto à forma: conta, forma (`method`, hoje só `PIX`), valor, depósito, turno e operador de quem pediu e a intenção. O `POST` grava o pedido e chama `PaymentsApi.startPixCharge` numa transação e, depois que ela retorna, `sendPixCharge` (fora de transação).
- O `PaymentSucceededListener` deixa de falhar para a intenção que tem pedido: registra o `Payment` (com `ON CONFLICT … DO NOTHING` no índice único da intenção) no turno da H4, ou marca o pedido `UNALLOCATED`. A alocação manual registra o `Payment` no turno aberto de quem aloca.
- O `reporting` lê os pedidos pela view `billing.report_receipt_requests` (uma linha por pedido), filtra os `UNALLOCATED` e os publica como pendência do fechamento (`EndOfDayPendingKind` novo).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, WireMock e Testcontainers nos testes.

**Riscos:**
- **autenticação ou autorização:** quatro operações novas na conta (`billing.payments.receive` para pedir e alocar, `billing.folios.read` para ler); o listener age como sistema em nome do operador do pedido (Tasks 1 e 2).
- **dado pessoal ou segredo:** o copia-e-cola traz a chave Pix do recebedor: fora do log, da trilha e de `toString` (Task 1).
- **cálculo de valor monetário:** o valor do pagamento registrado é o do pedido e o da intenção confirmada; depósito e esperado do turno (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `billing.receipt_request` e view nova de relatório (Tasks 1 e 3).
- **concorrência:** reentrega do evento; confirmação × fechamento do turno; confirmação × alocação; confirmação × encerramento da conta; confirmação × avanço da data operacional (Tasks 2 e 3).
- **parsing de entrada externa não confiável:** corpo do `POST` (`method`, `amount`, `deposit`, `expiresInMinutes`), filtro `status` e cursor da lista, UUIDs do caminho (Tasks 1 e 2).

## Global Constraints

- RF-CTA-10: pedir a cobrança e alocar exigem turno de caixa aberto do próprio usuário (`422 CASHIER_SHIFT_REQUIRED`); H4: turno fechado nunca muda e `billing.payment.cashier_shift_id` segue `NOT NULL`.
- RN-03: `billing.payment` continua só inserido; o pedido de recebimento é uma linha de fluxo mutável (situação), como o turno de caixa, sem `DELETE`.
- Ordem das travas, a mesma em todo caminho: pedido de recebimento → turno → conta → data operacional (`BillingOperations.stamp()` chama `HotelApi.lockBusinessDate()`).
- Toda chamada ao provedor fora de transação: `startPixCharge` dentro da transação do `billing`, `sendPixCharge` depois que ela retorna (nunca num `afterCommit`); `sendPixCharge` recusa transação ativa.
- O copia-e-cola só sai na resposta HTTP com a intenção `PENDING` **e** não segurada por divergência; nunca em log, trilha, exceção nem `toString`. Nenhum dado de cartão nem de pessoa nas tabelas e nos eventos novos.
- O `billing` só tira um pedido de `AWAITING_PAYMENT` por `PaymentSucceeded`: `payments` não chama `billing` (§3.1); `notifications` não escuta `payments`; a aresta `endofday → reporting` não muda (H24 a do M6).
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key` (`@Idempotent`); o registro pelo evento é idempotente pela intenção (`payment_intent_uk`, índice parcial: o `ON CONFLICT` repete o predicado `WHERE payment_intent_id IS NOT NULL`).
- Contrato: entrada estrita (§7) e `required` nos campos exigidos; `x-extensible-enum` para enum de resposta que cresce; `pattern` ECMA-262; sem `DELETE`; `api/openapi.yaml` só por `./gradlew updateOpenApi`; `check-api-breaking.sh` sem `ERR`.
- Views `report_*` (§11 e nota de schemas): uma linha por fato, sem filtro de situação; quem consulta filtra e agrega; cada coluna documentada na migração.
- Auditoria: escrita `@Transactional` pública com `@Audited` (inclusive ação de sistema); retrato sem copia-e-cola e sem `txid`.
- Arredondamento só pela função única de `Money`.
- Migrações: pasta `billing`, versões posteriores a `V2026_11_23_1350`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Confirmação que chega com a conta já encerrada:** o pagamento não se perde nem entra em conta fechada; o pedido fica `UNALLOCATED` e a alocação pede a conta reaberta (`409 FOLIO_CLOSED`). Teste na Task 2.
2. **Evento reentregue, ou entregue junto com a alocação manual:** exatamente um `Payment` por intenção, nenhum `500` que deixe a publicação presa. Teste na Task 2.
3. **Turno fechando no mesmo instante da confirmação:** o pagamento entra no turno antes do fechamento (e no esperado dele) ou vai para outro turno aberto do operador ou "a alocar"; nunca num turno fechado. Teste concorrente na Task 2.
4. **Provedor fora do ar no `POST`:** `201` sem copia-e-cola e com o envio pendente; a leitura posterior mostra o QR quando o job enviar; a repetição com a mesma chave não cria outra cobrança. Teste na Task 1.
5. **Leitura de cobrança que não é mais pagável, ou de outra conta:** paga, vencida, recusada ou segurada por divergência não mostra copia-e-cola; pedido de outra conta é `404`; sem `billing.folios.read` é `403`. Teste na Task 1.

## Decisões do plano

- **D1 — pedido de recebimento neutro** (`billing.receipt_request`, domínio `ReceiptRequest`, id `ReceiptRequestId` na raiz do `billing`): `id`, `folio_id` (FK), `method` (`CHECK` = `PIX` por enquanto), `payment_intent_id` (único, opaco), `amount`, `deposit`, `requested_shift_id` (FK do turno), `requested_by`, `requested_at`, `status` (`AWAITING_PAYMENT`, `UNALLOCATED`, `RECORDED`), `confirmed_at` (o `succeededAt` do evento; nulo em `AWAITING_PAYMENT`), `payment_id` (FK de `billing.payment`; só em `RECORDED`), `version`. `CHECK`s amarram a situação às colunas. Transições: `AWAITING_PAYMENT → RECORDED | UNALLOCATED`, `UNALLOCATED → RECORDED`. A cobrança vencida ou recusada não muda o pedido (não há evento de vencimento): a leitura mostra a situação da intenção.
  - **Por que neutro** (roadmap, escopo da E15, e handoff da M3 E08: "guarda o pedido (conta, **forma**, turno, depósito)"): o Smart POS da E03 é outro recebimento assíncrono, com o mesmo turno da H4 e o mesmo "a alocar"; ele acrescenta a forma ao `CHECK` e o próprio subobjeto, sem tabela, view, pendência nem rota novas. Os dados só do Pix (`txid`, copia-e-cola, vencimento, `held`) não ficam na tabela: vêm da `PaymentsApi.pixCharge`.
  - *Alternativas descartadas:* pedido específico do Pix (`pix_receipt`, `/pix-receipts`, `PIX_RECEIPT_UNALLOCATED`), que obrigaria a E03 a duplicar tabela, regra e pendência ou a renomear contrato publicado; guardar o pedido no `payments` (ele não conhece conta nem turno, §3.1); criar o `Payment` já no `POST` (RN-03: pagamento só existe confirmado).
- **D2 — pedir a cobrança**, em duas operações públicas chamadas pelo controller (nunca chamada interna do mesmo bean, que não passaria pelo proxy):
  1. `ReceiptRequestService.request` (`@Transactional`, `@Audited billing.receipt-request.request`): `billing.payments.receive`; `method` = `PIX` (outra forma: `422 RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`); valor positivo nos limites do `PaymentDraft`; `expiresInMinutes` opcional de 1 a 10080 (padrão 30); turno aberto do usuário travado (`CASHIER_SHIFT_REQUIRED`), conta travada e aberta (`FOLIO_CLOSED`), `PaymentsApi.startPixCharge` com a finalidade `billing.folio-payment` ou `billing.folio-deposit` e o destino `billing.folio`, e o pedido gravado. `422 PAYMENT_PIX_NOT_CONFIGURED` do `payments` sobe como está.
  2. `ReceiptRequestCharges.send(id)` (bean sem transação): `PaymentsApi.sendPixCharge` e a releitura do pedido. **Qualquer exceção** do envio ou da releitura é capturada e vai ao log só com a classe (`ExceptionClasses.chain`); a resposta sai `201` com o pedido relido (sem copia-e-cola, envio pendente), e o job da E14 envia depois. Assim nenhum `500` fica guardado pela `Idempotency-Key` e nenhum `409 CONCURRENT_UPDATE` libera a chave depois de a cobrança existir (§7, caso de uso com mais de uma transação).
- **D3 — API** (`billing/web/ReceiptRequestsController.kt`):
  - `POST /api/v1/folios/{folioId}/receipt-requests` (`@Idempotent`, `201`): corpo `{method, amount, deposit, expiresInMinutes?}`;
  - `GET /api/v1/folios/{folioId}/receipt-requests` (cursor; filtro `status`) e `GET …/{id}`: `billing.folios.read`;
  - `POST …/{id}/allocate` (`@Idempotent`, `200`): D5.
  - Resposta `ReceiptRequestResponse`: `id`, `folioId`, `method`, `amount`, `deposit`, `status`, `requestedBy`, `requestedAt`, `confirmedAt`, `paymentId` e o subobjeto `pix` (nulo se a forma não é Pix): `txid`, `copyAndPaste` (só com a intenção `PENDING` e `held = false`), `expiresAt`, `chargeStatus` (situação da intenção), `requestStatus` (situação do envio), `held` (cobrança segurada por divergência, à espera da conciliação da E05: o dinheiro já chegou, e mostrar o QR de novo convidaria a um segundo pagamento). `method`, `status`, `chargeStatus` e `requestStatus` são `x-extensible-enum`. Erros: `404 RECEIPT_REQUEST_NOT_FOUND` (inclusive pedido de outra conta), `409 RECEIPT_REQUEST_NOT_UNALLOCATED`, `400 INVALID_CURSOR`.
  - `PixChargeView` (`payments`) ganha `held: Boolean`, pela mesma leitura que o `PixChargeChecks` já usa (`ConfirmationDiscrepancyKind.HOLDING_PENDING`), exigida pela nota da E02 "mostrar ao operador a intenção segurada por divergência".
- **D4 — registro pelo evento** (`PaymentSucceededListener` → `ReceiptRequestService.confirm`, transação do listener, `@Audited billing.receipt-request.confirm`, ator sistema): intenção com pagamento já registrado e sem pedido → ignora (como hoje, o `MANUAL`); intenção da conta sem pagamento **e sem pedido** → continua falhando (anomalia visível no outbox); com pedido: trava o pedido; se já não está `AWAITING_PAYMENT`, nada; confere que o valor do evento é o do pedido (diferente: falha, sem registrar); escolhe o turno pela H4, com a linha travada: o `requested_shift_id` se aberto, senão o turno aberto de `requested_by`; trava a conta; com turno e conta aberta, carimba (`stamp()`, que trava a data) com `requested_by` como quem recebeu, registra o `Payment` (forma do pedido, `deposit` do pedido, `paymentIntentId`) por `PaymentLedger.addIfAbsent` (`INSERT … ON CONFLICT (payment_intent_id) WHERE payment_intent_id IS NOT NULL DO NOTHING`), marca `RECORDED` e `store.markChanged(folio)`; sem turno, ou com a conta encerrada, marca `UNALLOCATED` com `confirmed_at`. `addIfAbsent` que devolve `false` com o pedido ainda `AWAITING_PAYMENT` ou `UNALLOCATED` é anomalia (pagamento da intenção sem pedido `RECORDED`): falha sem marcar `RECORDED`.
- **D5 — alocação** (`ReceiptRequestService.allocate`, `@Transactional`, `@Audited billing.receipt-request.allocate`): `billing.payments.receive`; trava o pedido (`409 RECEIPT_REQUEST_NOT_UNALLOCATED` fora de `UNALLOCATED`), o turno aberto de quem aloca (`CASHIER_SHIFT_REQUIRED`) e a conta (`FOLIO_CLOSED` se encerrada); registra o `Payment` no turno e em nome de quem aloca, com a data operacional corrente, pelo mesmo `addIfAbsent` (`false` aqui também é anomalia: falha sem marcar `RECORDED`); marca `RECORDED`.
- **D6 — "aparece na conta":** pela lista `GET …/receipt-requests?status=UNALLOCATED` da conta. O `FolioResponse` não muda: o saldo só conta pagamento registrado (RN-03), e um total "a alocar" no saldo esconderia que o dinheiro ainda não está em turno nenhum.
- **D7 — pendência do fechamento:** view `billing.report_receipt_requests`, uma linha por pedido, sem filtro: `receipt_request_id`, `folio_id`, `method`, `status`, `amount`, `deposit`, `requested_shift_id`, `requested_by`, `requested_at`, `confirmed_at`, `payment_id`, `payment_intent_id` (opaco), cada coluna documentada na migração; `ReportingQueries.unallocatedReceiptRequests()` filtra `status = 'UNALLOCATED'` e pega o número da conta em `report_folios`; `EndOfDayPending.receiptRequests` (`PendingReceiptRequest`); `GET /api/v1/reports/end-of-day-pending` ganha `receiptRequests` (aditivo); `EndOfDayPendingKind.RECEIPT_UNALLOCATED`, referência = id do pedido, `detail` = `"recebimento <forma> a alocar da conta <número>"` (sem valor nem nome, RN-13); o PDF do dia lista a pendência onde já lista as outras. A etapa 950 do fechamento não muda (usa o nome do tipo, sem `when` exaustivo).
- **D8 — documentação:** ARCHITECTURE §12.2, subseção nova "Recebimento integrado na conta (M7 E15)": pedido de recebimento neutro (D1, com as alternativas), as duas operações do `POST` (D2), regra do turno (H4), "a alocar", ordem das travas, conta encerrada, D6 e D7; KDoc do `PaymentSucceededListener` e do `BillingModule` em dia.

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 1 (`revisor-arquitetura`, modelo opus). Obrigatória: a etapa cria contrato público (rotas e DTOs), tabela e view novas.
- **Rodada 0:** bloqueado, 3 Importantes: faltava o risco "parsing de entrada externa não confiável"; a view de relatório já vinha filtrada, contra a convenção das views `report_*`; o pedido de recebimento era específico do Pix, sem a "forma" que o roadmap e o handoff da M3 E08 pedem e sem alternativa registrada. Mais 6 Menores. Corrigidos: risco e critério de entrada estrita; view `billing.report_receipt_requests` com uma linha por pedido; pedido neutro com `method` (D1, com as alternativas); predicado do índice parcial no `ON CONFLICT`; as duas operações do `POST` com captura das exceções do envio; copia-e-cola só sem divergência; enums extensíveis; notas para E03, E16, E04, E05 e E09; contagem da Task 3.
- **Rodada 1:** aprovado com notas; todos os achados resolvidos, nenhum Crítico ou Importante novo.
- **Notas:** N1, a Task 1 está no teto (12 arquivos de produção, sem contar a migração, como nos planos anteriores): mantida, porque levar o `held` para a Task 2 mudaria a resposta do `GET` duas vezes; se o desenvolvedor estourar o teto, relata. N2, incorporada na D5. Sem ADRs no projeto. Não verificado pelo revisor: as notas do brain, `JdbcReportingQueries`, o DTO do `ReportsController` e como o `@Audited` trata o ator sistema num `@ApplicationModuleListener`.

---

### Task 1: Pedido de recebimento Pix na conta: `POST` e leitura da cobrança

**Objetivo:** implementar D1, D2 e a parte de pedir e ler da D3 (inclusive `held` na `PixChargeView`).

**Áreas tocadas:**
- novos `billing/domain/ReceiptRequest.kt`, `billing/application/ReceiptRequestService.kt` (`request`, `get`, `list`), `billing/application/ReceiptRequestCharges.kt` (`send`), `billing/web/ReceiptRequestsController.kt`, `billing/web/ReceiptRequestDtos.kt`;
- `billing/Payments.kt` (`ReceiptRequestId`, `ReceiptRequestStatus`), `billing/application/PaymentPorts.kt` (`ReceiptRequestStore`), `billing/infrastructure/BillingPersistence.kt` ou arquivo novo de persistência do pedido, `billing/BillingErrorCodes.kt`, `billing/application/BillingSupport.kt` (`BillingAudit`);
- `payments/PaymentsApi.kt` e `payments/application/PaymentPixCharges.kt` (`held`);
- migração nova `billing/V2026_11_24_1000__create_receipt_requests.sql`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração e o contrato.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentsApi.startPixCharge(PixChargeRequest): PixChargeView`, `sendPixCharge(PaymentIntentId)`, `pixCharge(PaymentIntentId)`; `CashierStore.requireOpenShiftOf`; `BillingStore.folioForUpdate`; `BillingPaymentIntents`.
- Produz: `ReceiptRequest` (domínio, com `markRecorded(paymentId)` e `markUnallocated(confirmedAt)` já prontos para a Task 2); `ReceiptRequestStore` (`add`, `find(id)`, `forUpdate(id)`, `forUpdateByIntent(intentId: UUID)`, `page(folioId, status, afterId, limit)`, `save`); `ReceiptRequestService.request(folioId, method, amount, deposit, expiresInMinutes): ReceiptRequestView`; `ReceiptRequestCharges.send(id): ReceiptRequestView`; `PixChargeView.held: Boolean`.

**Critérios de aceite:**
- `POST` com `Idempotency-Key`, turno aberto e conta aberta, pelo `FAKE_PSP` (WireMock) → `201` com `method = PIX`, `status = AWAITING_PAYMENT` e `pix` com `txid`, `copyAndPaste`, `expiresAt` e `chargeStatus = PENDING`; a intenção tem a finalidade `billing.folio-payment` (ou `billing.folio-deposit` com `deposit = true`) e o destino da conta; nenhum `billing.payment` nasce. Sem `Idempotency-Key` → `400`; repetido com a mesma chave → a mesma resposta e uma cobrança só. Teste: `ReceiptRequestsApiTest` (`@IntegrationTest`).
- Sem turno aberto → `422 CASHIER_SHIFT_REQUIRED` e nada gravado (nem pedido nem intenção); conta encerrada → `409 FOLIO_CLOSED`; sem `billing.payments.receive` → `403`; Pix sem provedor configurado → `422 PAYMENT_PIX_NOT_CONFIGURED`; forma que não é `PIX` → `422 RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`. Teste no `ReceiptRequestsApiTest`.
- Entrada estrita: `amount` não positivo, com 3 casas ou que não é o formato de `Money` da API; `expiresInMinutes` fora de 1..10080, fracionário ou texto; `deposit` em texto; campo desconhecido; `folioId` ou `id` que não é UUID → `400` com o campo, sem eco do valor; `status` desconhecido no filtro → `400`; cursor ilegível → `400 INVALID_CURSOR`. Teste no `ReceiptRequestsApiTest`.
- Provedor fora do ar no envio → `201` sem `copyAndPaste`, `requestStatus = PENDING`; depois do envio pelo job, o `GET` mostra o copia-e-cola; exceção no envio nunca vira `500` nem libera a `Idempotency-Key` (Review Focus 4). Teste no `ReceiptRequestsApiTest`.
- `GET` e lista: exigem `billing.folios.read`; pedido de outra conta → `404 RECEIPT_REQUEST_NOT_FOUND`; com a intenção `SUCCEEDED`, `EXPIRED` ou `FAILED`, ou `PENDING` com `held = true`, sem `copyAndPaste` (Review Focus 5). Teste no `ReceiptRequestsApiTest`.
- Trilha `billing.receipt-request.request` sem copia-e-cola nem `txid`; nada do copia-e-cola no log; `CHECK`s e FKs da tabela. Teste no `ReceiptRequestsApiTest` e num teste de migração do `billing`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 2: Registro pelo `PaymentSucceeded` no turno da H4, "a alocar" e alocação

**Objetivo:** implementar D4, D5 e D6.

**Áreas tocadas:**
- `billing/application/PaymentService.kt` (`PaymentSucceededListener`), `billing/application/ReceiptRequestService.kt` (`confirm`, `allocate`), `billing/domain/ReceiptRequest.kt`, `billing/domain/Payment.kt` (recebimento em nome do operador do pedido, se o `receive` atual não servir);
- `billing/application/PaymentPorts.kt` e `billing/infrastructure/JdbcPaymentLedger.kt` (`addIfAbsent`);
- `billing/web/ReceiptRequestsController.kt`, `billing/web/ReceiptRequestDtos.kt` (`allocate`), `billing/BillingErrorCodes.kt`, `billing/application/BillingSupport.kt`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais o contrato.

**Depende de:** Task 1 (`ReceiptRequest`, `ReceiptRequestStore`, `ReceiptRequestService`).

**Interfaces:**
- Consome: `ReceiptRequestStore.forUpdateByIntent`, `forUpdate`, `save`; `CashierStore.shiftForUpdate`, `openShiftOfForUpdate`, `requireOpenShiftOf`; `BillingOperations.stamp()`; `PaymentSucceeded`.
- Produz: `PaymentLedger.addIfAbsent(payment: Payment): Boolean`; `ReceiptRequestService.confirm(event: PaymentSucceeded)`; `ReceiptRequestService.allocate(folioId, id): ReceiptRequestView`; `POST …/receipt-requests/{id}/allocate`.

**Critérios de aceite:**
- Cobrança paga no `FAKE_PSP` e confirmada pelo webhook, e outra pelo job de polling → exatamente um `Payment` `PIX` em cada conta, com o valor do pedido, `paymentIntentId`, `receivedBy` = quem pediu, no turno guardado, somado ao esperado do turno e ao saldo da conta; com `deposit = true`, o pagamento é depósito; pedido `RECORDED` com `paymentId`. Teste: `ReceiptRequestConfirmationTest` (`@IntegrationTest`).
- Turno guardado já fechado e o operador com outro turno aberto → o pagamento entra no turno aberto; o turno fechado não muda (esperado e contagem iguais). Teste no `ReceiptRequestConfirmationTest`.
- Operador sem turno aberto → nenhum `Payment`, pedido `UNALLOCATED` com `confirmedAt`, visível em `GET …/receipt-requests?status=UNALLOCATED`; `POST …/allocate` por outro usuário com `billing.payments.receive` e turno aberto → `Payment` no turno e em nome de quem aloca, trilha `billing.receipt-request.allocate`; sem turno → `422 CASHIER_SHIFT_REQUIRED`; sem a permissão → `403`; pedido que não está `UNALLOCATED` → `409 RECEIPT_REQUEST_NOT_UNALLOCATED`; sem `Idempotency-Key` → `400`; `id` que não é UUID → `400`. Teste: `ReceiptRequestAllocationTest`.
- Conta encerrada na confirmação → `UNALLOCATED`, sem `Payment`; alocar com a conta encerrada → `409 FOLIO_CLOSED`; reaberta, aloca (Review Focus 1). Teste no `ReceiptRequestAllocationTest`.
- Evento entregue duas vezes, e evento junto com `allocate` (barreira) → um `Payment`, nenhuma exceção; intenção da conta sem pedido e sem pagamento → o listener falha, como hoje; intenção `MANUAL` (com pagamento) → ignorada; evento com valor diferente do pedido → falha sem registrar (Review Focus 2). Teste no `ReceiptRequestConfirmationTest`.
- Confirmação simultânea ao fechamento do turno guardado (barreira) → o pagamento está no turno e no esperado conferido, ou fora dele (outro turno ou `UNALLOCATED`); nunca num turno `CLOSED` (Review Focus 3). Teste: `ReceiptRequestConcurrencyTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Pendência do fechamento para o recebimento "a alocar", trava da data e documentação

**Objetivo:** implementar D7 e D8 e provar a confirmação concorrente ao avanço da data operacional.

**Áreas tocadas:**
- migração nova `billing/V2026_11_24_1100__create_receipt_requests_report_view.sql`;
- `reporting/ReportingApi.kt` (`EndOfDayPendingKind`), `reporting/application/ReportingQueries.kt`, `reporting/infrastructure/JdbcReportingQueries.kt`, `reporting/application/EndOfDayPendingService.kt`, `reporting/application/ReportingApiService.kt`, `reporting/web/ReportsController.kt` (e o DTO da resposta), `reporting/application/DayReportModel.kt` e `ReportDocuments.kt` (o PDF do dia);
- `billing/application/PaymentService.kt` e `billing/BillingModule.kt` (só KDoc); `docs/ARCHITECTURE.md` §12.2;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~50 min; 10 arquivos de produção, mais a migração, o documento e o contrato.

**Depende de:** Task 2 (situação `UNALLOCATED` gravada pelo `ReceiptRequestService.confirm`; `ReceiptRequestService.allocate`).

**Interfaces:**
- Consome: a tabela `billing.receipt_request` (Task 1) e o `confirm`/`allocate` da Task 2.
- Produz: view `billing.report_receipt_requests`; `EndOfDayPendingKind.RECEIPT_UNALLOCATED`; `EndOfDayPending.receiptRequests: List<PendingReceiptRequest>`; `receiptRequests` em `GET /api/v1/reports/end-of-day-pending`.

**Critérios de aceite:**
- Pedido `UNALLOCATED` aparece em `GET /api/v1/reports/end-of-day-pending` (`receiptRequests`, com id, conta, número da conta, forma, valor e `confirmedAt`) e em `ReportingApi.endOfDayPendingItems()` como `RECEIPT_UNALLOCATED` com `detail` `"recebimento PIX a alocar da conta <número>"`, sem valor nem nome; depois de alocado, some dos dois; `AWAITING_PAYMENT` e `RECORDED` nunca aparecem. Teste: no teste de pendências do `reporting` e num teste novo `UnallocatedReceiptRequestPendingTest`.
- O fechamento do dia com as etapas reais registra a pendência como `EndOfDayIssue` da etapa `end-of-day-pending` e o PDF do dia a lista. Teste `@EndOfDayIntegrationTest`, filtrando pela própria referência.
- Confirmação do `PaymentSucceeded` concorrente ao avanço da data operacional (barreira, `@EndOfDayIntegrationTest`): a `businessDate` do `Payment` é a data vigente no commit dele, nunca uma data já fechada; o avanço espera o registro ou o registro carimba a data nova. Teste: `ReceiptRequestBusinessDateConcurrencyTest`.
- A view tem uma linha por pedido, em qualquer situação, com as colunas da D7 documentadas, e os privilégios das views `report_*`. Teste: `BillingReportViewsTest`.
- ARCHITECTURE §12.2 com a subseção "Recebimento integrado na conta (M7 E15)" (D8); contrato regenerado sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.endofday.*' --tests 'com.zeny.hotel.MilestoneM6EndToEndTest' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

## Notas para as próximas etapas

- **E03:** o recebimento assíncrono do Smart POS usa o mesmo pedido de recebimento (D1): acrescenta a forma ao `CHECK` de `method`, o próprio subobjeto na resposta e o caminho de início; a regra do turno (H4), o "a alocar", a view e a pendência já servem.
- **E16:** a devolução integrada segue o desenho do pedido de recebimento (o reembolso na conta só nasce com a devolução confirmada; turno pela H4); decidir como devolver um recebimento ainda "a alocar" (hoje: reabrir a conta se preciso, alocar e então reembolsar); `PAYMENT_REFUND_EXCEEDS_CONFIRMED` ainda cobre "intenção não confirmada".
- **E04:** a caução por Pix que confirma sem turno aberto cai no "a alocar", e o check-out depende de alguém alocá-la.
- **E05:** contrato para a conciliação: o `billing` só tira o pedido de `AWAITING_PAYMENT` por `PaymentSucceeded`, e recusa evento com valor diferente do pedido. Ficam para ela: a cobrança segurada (`held`), em que o pedido segue `AWAITING_PAYMENT` com o dinheiro recebido; e o `PAID_AFTER_EXPIRY`, em que o pedido fica `AWAITING_PAYMENT` com a intenção `EXPIRED` e o dinheiro recebido. Levar esse dinheiro à conta precisa caber nesse contrato (evento do `payments`, ou caminho novo decidido na E05).
- **E09:** `cobv` (H11 b); o corpo do `POST` aceita um vencimento como campo novo, sem quebra.
