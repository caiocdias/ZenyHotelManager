# E18 do M7 — Cartão Smart POS pelo provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** vender por cartão no modo Smart POS (ARCHITECTURE §12): o servidor envia o pedido ao terminal pela API em nuvem do adquirente, atrás da porta `TerminalProvider` (no `FAKE_PSP`, testado por WireMock), pelos pedidos idempotentes da E14, e confirma o resultado só pela consulta ao provedor, disparada por webhook (credencial de serviço da H3) ou por polling com cadência; o pagamento entra na conta uma única vez pelo pedido de recebimento neutro da E15, e resposta que não casa não confirma nada.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E18", H3, H4, H9, H13, H14, "Restrições e invariantes" e os handoffs da E01, E14, E02, E15 e E03. SPEC §5.11 (RF-PAG-02, RF-PAG-06), §8.2.8 (`CardTransaction`, `PaymentIntent`), §8.3 (`PaymentSucceeded`), RNF-02, RNF-10, RN-03. ARCHITECTURE §3.1, §7, §8.1 (realms), §8.3, §11, §12 ("Cartão — Smart POS"), §12.1 (D8), §12.2 ("Cartão TEF (M7 E03)", "Recebimento integrado na conta (M7 E15)", contrato das escritas), §13. `docs/payments/provider-port-matrix.md` (linhas `TerminalProvider.*` e "Onde a porta casa com o Smart POS"). Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Segurança, autenticação e autorização` e as capturas pendentes do M7 (E02, E14, E15, E03). Código-modelo: `payments` (`PaymentProviders`, `ProviderRequestHandlers` com `PixChargeRequestHandler`, `PaymentRequests.enqueueCharge`, `PaymentRequestSender`, `PaymentPixCharges` com `pix_charge_check`, `PixChargeChecks`, `PixWebhooks`, `PixWebhookController` e `PixWebhookBodyLimit`, `PixChecksJob`, `CardPayments`, `domain/CardTransaction.kt`, `ExpiryProof`, `infrastructure/fake/FakePspPaymentProvider.kt` e `FakePspWire.kt`); `billing` (`ReceiptRequestService`, `ReceiptRequestCharges`, `PaymentService` `CardInfo`).

**Architecture:** tudo no `payments` (porta, adaptador falso, pedido `START_TERMINAL_OPERATION`, verificação pela consulta, webhook e job), no molde do Pix da E02; o `billing` só ganha o modo `SMART_POS` no pedido de recebimento por cartão. A confirmação grava a venda na `payments.card_transaction` da E03 (`mode = SMART_POS`, `source = PROVIDER`) e sai pelo `PaymentSucceeded` de sempre. Nenhuma aresta nova; nenhum realm novo (o `payments-webhook` já cobre `/api/v1/payments/webhooks/`).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Security 7 (`ServiceCredentialRealm`), Hibernate 7.4, Flyway 12, ShedLock 7, WireMock, Testcontainers.

**Riscos:**
- **autenticação ou autorização:** webhook do terminal chamado por terceiro, no realm `payments-webhook` (segredo de outro provedor, ausente ou trocado); quem pede o recebimento Smart POS (`billing.payments.receive`) (Tasks 1 e 3).
- **dado pessoal ou segredo:** a resposta do adquirente traz `card.first_digits`, que nunca é lido, gravado nem registrado; só bandeira e 4 últimos; o segredo do webhook segue só em hash (Tasks 1, 2 e 3).
- **cálculo de valor monetário:** valor da operação e do pagamento contra o da intenção (Tasks 1 e 2).
- **concorrência:** envio direto × job da E14; webhook × polling × expiração na mesma operação (Tasks 1, 2 e 3).
- **parsing de entrada externa não confiável:** respostas de criar e consultar a operação (situações, ids, valores, cartão) e o corpo do webhook (Tasks 1, 2 e 3).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.terminal_operation`; `CHECK`s de `remote_ref` alargados; `payments.card_transaction` (*append-only*, com linhas) ganha coluna, modos e `CHECK` de coerência por modo (Tasks 1 e 2).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; da resposta do adquirente só bandeira, 4 últimos, autorização e ids; `first_digits` nunca lido. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração. Todo DTO de request novo em `billing.web`/`payments.web` leva `@NoCardNumber` e `@Valid` em cascata (teste de arquitetura da E21).
- Coerência com o M3 e a E03: apelido de terminal `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos no total; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$`; autorização até 20 letras e dígitos e no máximo 12 dígitos.
- RN-03: transação de cartão, pagamento e divergência nunca editados nem apagados.
- Resultado incerto (§12): nada é reenviado às cegas; reenvio só com a mesma referência idempotente (`external_reference` e `X-Idempotency-Key` = a referência do pedido) ou depois de conciliar pela consulta.
- Webhook e polling (RNF-02, H3): o corpo do webhook é só um aviso; só a consulta ao provedor confirma; os dois modos selecionados por configuração; nenhum fluxo depende só de webhook.
- Idempotência da confirmação pelo id do pagamento no provedor; `POST` com efeito financeiro exige `Idempotency-Key`.
- `payments` não chama `billing`; o `billing` registra o pagamento pelo `PaymentSucceeded`, no turno da H4.
- Provedor nunca chamado dentro de transação do banco; `send` só depois de o método transacional retornar (nunca num `afterCommit`).
- Nenhum texto livre do provedor em log, trilha, evento ou tabela *append-only*; falha da intenção com código estável.
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_27_1200`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final de trailers.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Webhook e polling ao mesmo tempo na mesma operação aprovada:** uma transação `RECORDED`, um `PaymentSucceeded`, um pagamento na conta, nenhum `500`. Teste concorrente na Task 3.
2. **Resposta que não casa:** outra `external_reference`, outro terminal, outro valor (na operação ou no pagamento), aprovado sem pagamento, situação desconhecida (`refunded`, `action_required`, texto qualquer), id de pagamento fora do formato ou com cara de PAN → nada confirmado, intenção `PENDING`, nada gravado na `card_transaction`. Task 2.
3. **Aprovado depois de a intenção ficar final** (vencida com prova, ou já paga por outra operação), chegando por aviso tardio: `DISCREPANCY` gravada uma vez, sem segundo pagamento. Tasks 2 e 3.
4. **Dados de cartão da resposta:** `first_digits` e qualquer campo além de bandeira, 4 últimos e autorização nunca chegam à tabela, ao log nem à trilha (o WireMock devolve um PAN de teste em `first_digits` e o teste procura os dígitos). Tasks 1 e 2.
5. **Terminal:** apelido desconhecido → `422 CARD_TERMINAL_UNKNOWN` sem intenção; apelido removido da configuração depois de criada a intenção → `REQUEST_INVALID` sem chamada; TEF com terminal, ou Smart POS sem terminal → `400 PAYMENT_INTENT_INVALID`. Task 1.

## Decisões do plano

- **D1 — terminais por apelido** (`zeny.payments.smart-pos.terminals`: mapa apelido → id do terminal no adquirente). O apelido segue o formato do terminal do TEF (`^[A-Z0-9_-]{1,32}$`, no máximo 12 dígitos) e é o que vai para `card_transaction.terminal_id`; o id remoto (`^[A-Za-z0-9_-]{1,64}$`) fica só na configuração e no corpo do pedido ao provedor (`config.point.terminal_id`), resolvido no envio. O boot recusa apelido ou id fora do formato. Motivo: o id do adquirente (ex.: `PAX_A910__SMARTPOS1234567890`) pode passar de 32 caracteres e de 12 dígitos, e o cliente não escolhe terminal arbitrário. *Alternativa descartada:* o cliente manda o id remoto (alarga a coluna e afrouxa a regra de 12 dígitos da tabela *append-only*).
- **D2 — intenção Smart POS:** `CardMode.SMART_POS`; `CardIntentRequest` ganha `terminal: String?` (apelido; obrigatório no Smart POS, proibido no TEF: `400 PAYMENT_INTENT_INVALID`). A intenção usa o provedor de `zeny.payments.card-provider` (vazio → `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido fora do mapa → `422 CARD_TERMINAL_UNKNOWN`), validade de 1 a 60 min (padrão `zeny.payments.smart-pos.intent-validity`, `PT5M`). Na mesma transação: a linha `payments.terminal_operation` (intenção, apelido, cadência) e o pedido `START_TERMINAL_OPERATION` (`PaymentRequests.enqueueTerminalOperation`). `PaymentsApi.sendTerminalOperation(intentId)` envia depois que a transação retorna, como o `sendPixCharge`; `PaymentsApi.terminalOperation(intentId)` lê apelido e situação do envio.
- **D3 — porta e `FAKE_PSP`** (molde da API Orders da matriz): `NewTerminalOperation(operationId /* referência do pedido, [a-z]{32} */, terminalRef /* id remoto */, amount, correlationRef)`; `TerminalProvider.startOperation(op): TerminalOperationStatus`, `operation(orderId, correlationRef): TerminalOperationStatus` e `operationByReference(externalReference, correlationRef): TerminalOperationStatus` (a conciliação do resultado incerto; no falso, `GET /v1/orders?external_reference=`; a E10 confere contra a API real). `TerminalOperationStatus(orderId /* ^ORD[0-9A-Z]{1,32}$ */, externalReference, terminalRef, state, amount, payment: TerminalPayment?)`, com `state = APPROVED` ⇔ `payment != null`; `TerminalPayment(paymentId /* ^[A-Z0-9]{1,40}$ e não CardNumbers.looksLikeCardNumber */, amount, brand?, last4?, authorizationCode?, approvedAt)`. Mapeamento fechado da order: `created`, `at_terminal` → `PENDING`; `processed` com pagamento `processed` → `APPROVED`; `failed` ou pagamento `rejected` → `DECLINED`; `canceled`, `expired` → `CANCELED`; qualquer outra (inclusive `refunded`, `action_required`) ou campo fora do formato → `UNKNOWN_OUTCOME`. Bandeira e autorização normalizadas para os formatos do M3; fora deles, nulas (nunca derrubam a confirmação). Escrita com `X-Idempotency-Key` = `external_reference` = a referência do pedido. `first_digits` nunca é lido.
- **D4 — `remote_ref`:** o id da order (`^ORD[0-9A-Z]{1,32}$`) entra como formato explícito no `CHECK` de `payments.provider_request.remote_ref` e de `payments.integration_call.remote_ref` (hoje só casa pelo ramo do `txid` se tiver de 26 a 35 caracteres).
- **D5 — confirmação pela consulta** (`TerminalOperationChecks.check(intentId)`, fora de transação, o único caminho que confirma): intenção `PENDING` com o pedido `SENT` → `operation(remoteRef)`; casa só se `externalReference` = referência do pedido, `terminalRef` = id remoto do apelido, e o valor da operação e do pagamento = o da intenção. Aprovado e casando, numa transação com a intenção travada: intenção `PENDING` → `card_transaction` (`SMART_POS`, `SALE`, `PROVIDER`, apelido, `acquirer` = código do provedor, `provider_payment_id`, bandeira, 4 últimos, autorização, `outcome = RECORDED`, `reported_by` nulo), intenção `SUCCEEDED` com `providerReference` = id da order, `PaymentSucceeded`; intenção já final → `DISCREPANCY` + divergência `CARD_APPROVED_AFTER_FINAL` (a da E03), uma vez por pagamento. `DECLINED`/`CANCELED` com a intenção `PENDING` → intenção `FAILED` com `SMART_POS_DECLINED`/`SMART_POS_CANCELED`, sem linha de cartão. Não casa ou `UNKNOWN_OUTCOME` → nada gravado, log só com a falha estável, a cadência segue e a intenção não vence (não há prova de que não foi paga; a E05 concilia). Expiração: vencida além da margem (`zeny.payments.smart-pos.expiry-grace`, `PT2M`) com a consulta dizendo `PENDING` → `expire(ExpiryProof.NotPaid)`; nunca enviada e sem marca → `NeverSent`; marcada sem `SENT` → espera a conciliação da E14. Intenção `EXPIRED` com aviso dentro de `late-notice-window` (`P1D`) → consulta; aprovado → `DISCREPANCY`. *Custo aceito:* sem webhook, um aprovado depois da expiração só aparece na conciliação (E05); a E19 cancela a order no vencimento.
- **D6 — `card_transaction` do Smart POS:** coluna nova `provider_payment_id` (anulável); `mode IN ('TEF','SMART_POS')`; `source IN ('CLIENT_REPORT','PROVIDER')`; coerência por modo: TEF ⇔ `CLIENT_REPORT` e aprovado com NSU; Smart POS ⇔ `PROVIDER`, aprovado com `provider_payment_id`, NSU nulo; índice único `(provider_payment_id, kind) WHERE provider_payment_id IS NOT NULL`. Nenhuma linha reescrita.
- **D7 — cadência e job:** `payments.terminal_operation` (`intent_id` PK/FK, `terminal_alias`, `next_check_at`, `checks`, `requested_at`, `created_at`); a mesma fórmula do Pix: próxima em `max(30 s, min(idade / 10, 30 min))`. Job `payments-terminal-checks` (ShedLock, `zeny.payments.smart-pos.checks.interval` `PT30S`, `batch-size` 50; com `zeny.payments.smart-pos.polling-enabled=false`, só as avisadas e as vencidas), cada intenção isolada.
- **D8 — webhook:** `POST /api/v1/payments/webhooks/{code}/terminal`, realm e segredo do provedor (o mesmo do Pix), `204` sem revelar existência, `403` para segredo de outro provedor, `401` sem segredo, limite de 16 KiB (o `PixWebhookBodyLimit` passa a valer para os dois controllers), corpo no formato da notificação de order (`{"type":"order","action":"…","data":{"id":"ORD…"}}`), só `data.id` lido, como texto estrito (`^[A-Za-z0-9]{1,40}$`; fora do formato de order → ignorado, lixo → `400`). Marca `requested_at`/`next_check_at = agora` da intenção do provedor com esse `remote_ref` (`PENDING`, ou `EXPIRED` dentro da janela) e despacha ao executor de verificações (`CHECKS_EXECUTOR`, com o conjunto em voo do `PixWebhooks`); com ele cheio, o job atende.
- **D9 — no `billing`:** o pedido de recebimento por cartão aceita `card: { mode: SMART_POS, terminal: "<apelido>" }` (`@NoCardNumber`, `@Valid`), sobre `startCardIntent`; o `ReceiptRequestCharges.send` chama `sendTerminalOperation` para o Smart POS. O `card-result` num pedido Smart POS → `409 RECEIPT_REQUEST_NOT_TEF`, sem chamar o `payments`. Leitura: `card.mode = SMART_POS`, `terminalId` = apelido (já antes da venda, pela `terminalOperation`), `verification = VERIFIED` (valor novo do `x-extensible-enum`: confirmado pela consulta ao adquirente). O registro na conta continua pelo `PaymentSucceededListener` (regra H4), com as referências da transação `RECORDED` (autorização, bandeira e 4 últimos; NSU nulo).
- **D10 — documentação:** ARCHITECTURE §12.2, subseção "Cartão Smart POS (M7 E18)" (D1 a D9, custos aceitos); §13, job `payments-terminal-checks`; `docs/payments/provider-port-matrix.md` (linhas do terminal, formatos, `operationByReference` a conferir na E10); a descrição de `terminalId`/`acquirer` do `CardResultRequest` no OpenAPI passa a dizer "no máximo 12 dígitos no total" (nota da E03).

## Revisão de arquitetura

(a preencher pelo orquestrador depois da revisão do `revisor-arquitetura`)

### Task 1: Porta de terminal, `FAKE_PSP` e envio da operação

**Objetivo:** implementar D1 a D4 e o lado de envio da D2: a intenção Smart POS nasce com a linha de operação e o pedido `START_TERMINAL_OPERATION`, que o envio direto e o job da E14 levam ao `FAKE_PSP`.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1300__create_terminal_operations.sql` (`terminal_operation`; `CHECK`s de `remote_ref` com o formato da order);
- `payments/application/PaymentProviders.kt` (tipos da porta), novo `payments/application/TerminalOperations.kt` (início, envio, leitura e a interface `TerminalOperationStore`), novo `payments/infrastructure/TerminalOperationPersistence.kt`, novo `payments/application/TerminalOperationRequestHandler.kt`, `payments/application/PaymentRequests.kt` (`enqueueTerminalOperation`), `payments/infrastructure/fake/FakePspPaymentProvider.kt` e novo `payments/infrastructure/fake/FakePspTerminalWire.kt`, `payments/PaymentsApi.kt` e `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsErrorCodes.kt`, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.smart-pos.*`);
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentRequests`, `PaymentRequestSender`/`PaymentRequestRecorder` (E14), `PaymentIntentStore`, `PaymentProviders.card()`, `PaymentIntegrationLog`, `CardNumbers`.
- Produz: `CardMode.SMART_POS`; `CardIntentRequest.terminal: String?`; `PaymentsApi.sendTerminalOperation(intentId: PaymentIntentId): TerminalOperationView` e `terminalOperation(intentId: PaymentIntentId): TerminalOperationView?` com `TerminalOperationView(intentId, terminal /* apelido */, requestStatus /* situação do pedido */)`; `TerminalProvider.startOperation`, `operation`, `operationByReference`; `TerminalOperationStatus`, `TerminalOperationState { PENDING, APPROVED, DECLINED, CANCELED }`, `TerminalPayment`; `TerminalOperationStore` (`add`, `find(intentId)`, e o ponto para a cadência da Task 2); códigos `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`, `CARD_TERMINAL_UNKNOWN`.

**Critérios de aceite:**
- `startCardIntent` com `SMART_POS` e apelido conhecido cria a intenção `PENDING` do provedor de cartão com `expiresAt`, a linha `terminal_operation` e o pedido `START_TERMINAL_OPERATION` na mesma transação; sem provedor de cartão → `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido desconhecido → `422 CARD_TERMINAL_UNKNOWN`; TEF com terminal ou Smart POS sem terminal → `400 PAYMENT_INTENT_INVALID`; nada gravado nos recusados (Review Focus 5). Teste: `SmartPosIntentTest` (`@IntegrationTest`).
- `sendTerminalOperation` leva ao WireMock `POST /v1/orders` com `X-Idempotency-Key` e `external_reference` iguais à referência do pedido, `config.point.terminal_id` = id remoto e o valor em texto; o pedido fica `SENT` com o id da order em `remote_ref`; intenção que já não está `PENDING`, vencida ou com o apelido removido da configuração → `REQUEST_INVALID` sem chamada; timeout de leitura → conciliação por `operationByReference`, sem segunda criação. Teste: `TerminalOperationSendTest`.
- Adaptador: mapeamento fechado das situações; situação desconhecida, id de order ou de pagamento fora do formato, aprovado sem pagamento ou pagamento sem aprovado → `UNKNOWN_OUTCOME`; `first_digits` (um PAN de teste no WireMock) nunca aparece no log nem no registro de integração (Review Focus 4). Teste: `FakePspTerminalWireTest`.
- Migração: `terminal_operation` com FK e índice de cadência; `remote_ref` aceita o id da order nas duas tabelas. Teste: no `TerminalOperationSendTest` ou num `TerminalOperationMigrationTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Verificação pela consulta, polling, expiração e a venda na `card_transaction`

**Objetivo:** implementar D5 a D7: a consulta que confirma, recusa, vence ou registra a divergência, com a cadência e o job.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1400__allow_smart_pos_card_transactions.sql` (D6);
- novo `payments/application/TerminalOperationChecks.kt`, novo `payments/infrastructure/TerminalChecksJob.kt`, `payments/infrastructure/TerminalOperationPersistence.kt` (cadência e devidas), `payments/domain/CardTransaction.kt` (a venda do provedor), `payments/infrastructure/CardTransactionPersistence.kt`, `payments/PaymentsApi.kt` (`CardTransactionSource.PROVIDER`, `providerPaymentId` na view), `payments/application/PaymentsAudit.kt` se a trilha da confirmação pedir código novo, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`polling-enabled`, `expiry-grace`, `late-notice-window`, `checks.*`);
- `docs/ARCHITECTURE.md` §13;
- testes.

**Tamanho:** ~60 min; 8 arquivos de produção, mais a migração e o documento.

**Depende de:** Task 1 (`TerminalOperations`, `TerminalOperationStore`, a porta e o `FAKE_PSP`).

**Interfaces:**
- Consome: `TerminalProvider.operation`, `TerminalOperationStore`, `PaymentIntentService.expire` com `ExpiryProof.NotPaid`/`NeverSent`, `ConfirmationDiscrepancyStore` (`CARD_APPROVED_AFTER_FINAL`), o outbox.
- Produz: `TerminalOperationChecks.check(intentId: PaymentIntentId): TerminalCheckOutcome` (`Confirmed`, `AlreadyConfirmed`, `Failed`, `Expired`, `StillPending`, `Discrepancy`, `Mismatch`, `QueryFailed`, `NotApplicable`) e `checkDue(): TerminalCheckRun`; `TerminalOperationStore.markRequested(provider, orderId, now): List<PaymentIntentId>` para o webhook da Task 3; `TerminalChecksJob` com `LOCK_NAME = "payments-terminal-checks"`; `CardTransactionView.providerPaymentId`.

**Critérios de aceite:**
- Com o polling ligado, o job confirma a operação aprovada no WireMock: uma `card_transaction` `RECORDED` (`SMART_POS`, `PROVIDER`, apelido, bandeira e 4 últimos, sem NSU), intenção `SUCCEEDED` com `providerReference` = id da order, um `PaymentSucceeded`; repetir a verificação → `AlreadyConfirmed`, sem linha nem evento. Teste: `TerminalChecksJobTest`.
- Recusada ou cancelada → intenção `FAILED` com `SMART_POS_DECLINED`/`SMART_POS_CANCELED`, sem linha de cartão. Teste no `TerminalOperationChecksTest`.
- Resposta que não casa (Review Focus 2): outra referência, outro terminal, outro valor, aprovado sem pagamento, situação desconhecida, id de pagamento fora do formato ou com cara de PAN → nada confirmado nem gravado, intenção `PENDING`, sem vencer mesmo depois da validade. Teste: `TerminalOperationMismatchTest`.
- Vencida: consulta `PENDING` além da margem → `EXPIRED`; nunca enviada → `EXPIRED` sem consulta; aprovada depois de vencida, com aviso dentro da janela → `DISCREPANCY` uma vez (Review Focus 3). Teste: `TerminalOperationExpiryTest` (relógio controlado).
- Migração sobre linhas TEF existentes: seguem válidas; Smart POS exige `provider_payment_id` e `PROVIDER`; o mesmo pagamento duas vezes → índice único; a tabela segue *append-only*; sem colunas de PAN (o `CardTransactionMigrationTest` continua passando). Teste: `SmartPosCardTransactionMigrationTest`.
- ARCHITECTURE: `grep -n "payments-terminal-checks" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia: os mesmos comandos da Task 1.

### Task 3: Webhook do terminal, Smart POS na conta e documentação

**Objetivo:** implementar D8 a D10 e o fluxo ponta a ponta pelo `billing`.

**Áreas tocadas:**
- novo `payments/web/TerminalWebhookController.kt`, novo `payments/application/TerminalWebhooks.kt`, `payments/web/PixWebhookController.kt` (o limite de corpo para os dois);
- `billing/Payments.kt` (`CardMode.SMART_POS`, `CardVerification.VERIFIED`), `billing/application/ReceiptRequestService.kt`, `billing/application/ReceiptRequestCharges.kt`, `billing/application/PaymentService.kt` (`CardInfo`), `billing/web/ReceiptRequestDtos.kt`, `billing/web/ReceiptRequestsController.kt` (descrições), `billing/BillingErrorCodes.kt`;
- `api/openapi.yaml` (por `updateOpenApi`), `docs/ARCHITECTURE.md` §12.2, `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais o contrato e os documentos.

**Depende de:** Task 2 (`TerminalOperationChecks`, `markRequested`).

**Interfaces:**
- Consome: `PixWebhooks.REALM`, `PaymentProviderSettingsStore.webhookCredential`, `CHECKS_EXECUTOR`, `TerminalOperationChecks.check`, `PaymentsApi.startCardIntent`/`sendTerminalOperation`/`terminalOperation`/`cardTransactions`.
- Produz: `POST /api/v1/payments/webhooks/{code}/terminal` (`receiveTerminalWebhook`); `card: { mode: SMART_POS, terminal }` no pedido de recebimento; `409 RECEIPT_REQUEST_NOT_TEF`; `CardVerification.VERIFIED`.

**Critérios de aceite:**
- Ponta a ponta pelo webhook: pedido de recebimento Smart POS → order no WireMock → webhook autenticado com o id da order → consulta → pagamento na conta uma única vez, no turno da H4, com `card.mode = SMART_POS` e `verification = VERIFIED`. Teste: `SmartPosReceiptWebhookTest`.
- Ponta a ponta pelo polling, com o webhook nunca chamado: o mesmo resultado pelo job. Teste: `SmartPosReceiptPollingTest`.
- Webhook e polling simultâneos na mesma operação aprovada (barreira) → um pagamento, um `PaymentSucceeded`, nenhum `500` (Review Focus 1). Teste: `SmartPosConfirmationConcurrencyTest`.
- Webhook sem segredo → `401`; segredo de outro provedor → `403`; corpo acima de 16 KiB → `413`; `data.id` numérico, booleano ou objeto → `400`; id desconhecido ou de operação já confirmada → `204` sem consulta ao WireMock; nada vai a log nem trilha do corpo. Teste: `TerminalWebhookAttackTest` (e o `ApiSecurityTest` segue verde sem exceção nova).
- `card-result` num pedido Smart POS → `409 RECEIPT_REQUEST_NOT_TEF`, sem chamada ao `payments`; pedido Smart POS com apelido desconhecido → `422 CARD_TERMINAL_UNKNOWN` e nada gravado; corpo com PAN no apelido → `400 CARD_NUMBER_NOT_ACCEPTED`. Teste: `SmartPosReceiptRequestTest`.
- Contrato: `./gradlew checkOpenApi` sem diff; `.github/scripts/check-api-breaking.sh` sem `ERR`; `grep -n "Cartão Smart POS (M7 E18)" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.shared.web.ApiSecurityTest' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E19:** cancelar a order no vencimento da intenção (a operação de cancelar entra na porta) e a pré-autorização no terminal pelo mesmo pedido; `kind` cresce na `card_transaction` (o índice único do Smart POS já inclui o `kind`).
- **E05:** casar o Smart POS pelo `provider_payment_id` e pela order; a intenção segura por resposta que não casa (D5) e o aprovado depois da expiração sem webhook.
- **E10:** conferir `operationByReference` (busca por `external_reference`), o mapeamento das situações e o formato dos ids contra o adquirente real; o esquema de autenticação do webhook dele.
