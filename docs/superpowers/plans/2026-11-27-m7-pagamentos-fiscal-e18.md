# E18 do M7 — Cartão Smart POS pelo provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** vender por cartão no modo Smart POS (ARCHITECTURE §12), no `payments`: o servidor envia o pedido ao terminal pela API em nuvem do adquirente, atrás da porta `TerminalProvider` (no `FAKE_PSP`, testado por WireMock), pelos pedidos idempotentes da E14, e confirma, recusa, vence ou registra a divergência só pela consulta ao provedor, pelo polling com cadência; resposta que não casa não confirma nada. O webhook do terminal e o recebimento na conta ficam na E22 (H17).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E18", **H17** (a divisão da etapa), H3, H9, H13, H14, "Restrições e invariantes" e os handoffs da E01, E14, E02 e E03. SPEC §5.11 (RF-PAG-02, RF-PAG-06), §8.2.8 (`CardTransaction`, `PaymentIntent`), §8.3 (`PaymentSucceeded`), RNF-02, RNF-10, RN-03. ARCHITECTURE §3.1, §7, §8.3, §11, §12 ("Cartão — Smart POS"; conciliação ambígua falha fechado), §12.1 (D8), §12.2 ("Cartão TEF (M7 E03)", contrato das escritas, "Confirmação endurecida", "Intenção segurada por divergência"), §13. `docs/payments/provider-port-matrix.md` (linhas `TerminalProvider.*` e "Onde a porta casa com o Smart POS"). Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (parte `payments`), `ZenyHotelManager - Eventos e jobs` e as capturas pendentes do M7 (E02, E14, E03). Código-modelo: `payments` (`PaymentProviders`, `ProviderRequestHandlers` com `PixChargeRequestHandler`, `PaymentRequests.enqueueCharge`, `domain/PaymentProviderRequest.kt` (fábricas `charge`/`refund`), `PaymentRequestSender`, `PaymentPixCharges.start` (`markPending`, `configuredProvider`), `pix_charge_check`, `PixChargeChecks`, `PixChecksJob`, `CardPayments`, `domain/CardTransaction.kt`, `ExpiryProof`, `infrastructure/fake/FakePspPaymentProvider.kt` e `FakePspWire.kt`, `PaymentRefundOrders.support`).

**Architecture:** tudo no `payments`, no molde do Pix da E02: porta e adaptador falso; a intenção Smart POS com a linha de operação e o pedido `START_TERMINAL_OPERATION`; a verificação pela consulta, que grava a venda na `payments.card_transaction` da E03 (`mode = SMART_POS`, `source = PROVIDER`) e sai pelo `PaymentSucceeded` de sempre. Nenhuma aresta nova; nenhum endpoint novo (o webhook e o `billing` são da E22).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Hibernate 7.4, Flyway 12, ShedLock 7, WireMock, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** a resposta do adquirente traz `card.first_digits`, que nunca é lido, gravado nem registrado; só bandeira, 4 últimos e autorização (Tasks 1 e 3).
- **cálculo de valor monetário:** valor da operação e do pagamento (`amount`, nunca `paid_amount`) contra o da intenção (Tasks 1 e 3).
- **concorrência:** envio direto × job da E14 no mesmo pedido; enfileiramento repetido da mesma intenção; verificação × expiração (Tasks 2 e 3).
- **parsing de entrada externa não confiável:** respostas de criar, consultar e buscar a operação (situações, ids, valores, cartão) (Tasks 1, 2 e 3).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.terminal_operation`; `CHECK`s de `remote_ref` alargados e índice único parcial novo em `provider_request`; `payments.card_transaction` (*append-only*, com linhas) ganha coluna, modos e `CHECK` de coerência por modo (Tasks 2 e 3).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; da resposta do adquirente só bandeira, 4 últimos, autorização e ids; `first_digits` nunca lido. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração. Id remoto que pareça número de cartão (`CardNumbers.looksLikeCardNumber`) nunca é gravado.
- Coerência com o M3 e a E03: apelido de terminal `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos no total; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$`; autorização até 20 letras e dígitos e no máximo 12 dígitos.
- RN-03: transação de cartão, pagamento e divergência nunca editados nem apagados.
- Resultado incerto (§12): nada é reenviado às cegas; reenvio só com a mesma referência idempotente (`external_reference` e `X-Idempotency-Key` = a referência do pedido) ou depois de conciliar pela consulta; a conciliação ambígua falha fechado.
- Um pedido por recurso (§12.2): um `START_TERMINAL_OPERATION` por intenção, com a referência derivada do que está gravado (a `providerReference` da intenção).
- RF-PAG-06 e §12.1 D8: a escolha `zeny.payments.card-provider` vale só para operações novas; envio, consulta e conciliação vão pelo provedor da intenção.
- Webhook e polling (RNF-02): nenhum fluxo depende só de webhook; o polling confirma, recusa, vence e acha o aprovado tardio sozinho.
- Provedor nunca chamado dentro de transação do banco; `send` só depois de o método transacional retornar (nunca num `afterCommit`).
- Nenhum texto livre do provedor em log, trilha, evento ou tabela *append-only*; falha da intenção com código estável.
- `payments` não chama `billing`.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_27_1200`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final de trailers.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Resposta que não casa:** outra `external_reference`, outro terminal, outro valor (na operação ou no pagamento), aprovado sem pagamento, situação desconhecida (`refunded`, `action_required`, texto qualquer), id de order ou de pagamento fora do formato ou com cara de PAN → nada confirmado nem gravado na `card_transaction`; a intenção fica segura, visível na leitura. Task 3.
2. **Aprovado depois de a intenção vencer, só pelo polling** (sem aviso nenhum): `DISCREPANCY` gravada uma vez, sem segundo pagamento; o mesmo com a intenção já paga por outra operação. Task 3.
3. **Dados de cartão da resposta:** `first_digits` (um PAN de teste no WireMock) e qualquer campo além de bandeira, 4 últimos e autorização nunca chegam à tabela, ao registro de integração, ao log nem à trilha. Tasks 1 e 3.
4. **Um pedido por intenção:** enfileirar de novo a mesma intenção devolve o mesmo pedido; envio direto e job simultâneos fazem uma única criação; a busca da conciliação com zero, dois ou um resultado que não casa não reenvia às cegas. Task 2.
5. **Terminal e provedor:** apelido desconhecido → `422 CARD_TERMINAL_UNKNOWN` sem intenção; apelido repontado ou removido da configuração depois de criada a intenção → o envio e a conferência usam o id gravado; trocar `card-provider` com uma operação pendente → ela segue pelo provedor dela; TEF com terminal, ou Smart POS sem terminal → `400 PAYMENT_INTENT_INVALID`. Tasks 1 e 2.

## Decisões do plano

- **D1 — terminais por apelido** (`zeny.payments.smart-pos.terminals`: mapa apelido → id do terminal no adquirente, validado no boot: apelido `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos; id remoto `^[A-Za-z0-9_-]{1,64}$`). O apelido vai para `card_transaction.terminal_id`; o id remoto é resolvido **na criação da intenção** e gravado em `payments.terminal_operation.terminal_ref`, e é esse valor que o envio manda (`config.point.terminal_id`) e a verificação confere. Motivo: o id do adquirente (ex.: `PAX_A910__SMARTPOS1234567890`) pode passar de 32 caracteres e de 12 dígitos, e o cliente não escolhe terminal arbitrário. *Alternativa descartada:* o cliente manda o id remoto (alarga a coluna e afrouxa a regra de 12 dígitos da tabela *append-only*).
- **D2 — intenção Smart POS:** `CardMode.SMART_POS`; `CardIntentRequest` ganha `terminal: String?` (apelido; obrigatório no Smart POS, proibido no TEF: `400 PAYMENT_INTENT_INVALID`); `CardPayments.start` roteia por modo (o guarda `tef.enabled` só vale para o TEF). A intenção usa o provedor de `zeny.payments.card-provider`, **com conexão** (como o `configuredProvider` do Pix; senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`); apelido fora do mapa → `422 CARD_TERMINAL_UNKNOWN`; validade de 1 a 60 min (padrão `zeny.payments.smart-pos.intent-validity`, `PT5M`). Na mesma transação: intenção `PENDING` com `markPending(PaymentIdentifiers.newServerReference())` (a `providerReference` é a referência do servidor `[a-z]{32}`; o id da order fica só em `provider_request.remote_ref`), a linha `terminal_operation` e o pedido `START_TERMINAL_OPERATION` (`PaymentRequests.enqueueTerminalOperation`, com a referência derivada da `providerReference`, nova fábrica `PaymentProviderRequest.terminalOperation`). `PaymentsApi.sendTerminalOperation(intentId)` envia depois que a transação retorna; `PaymentsApi.terminalOperation(intentId)` lê apelido, situação do envio e se está segura. Trilha: `payments.card-intent.start` (a da E03) com o modo.
- **D3 — porta e `FAKE_PSP`** (molde da API Orders da matriz): `NewTerminalOperation(operationId /* a referência do pedido, [a-z]{32} */, terminalRef, amount, correlationRef)`; `TerminalProvider.startOperation(op): TerminalOperationStatus`, `operation(orderId, correlationRef): TerminalOperationStatus` e `operationsByReference(externalReference, correlationRef): List<TerminalOperationStatus>` (a conciliação do resultado incerto; no falso, `GET /v1/orders?external_reference=`; a E10 confere a consistência da busca no adquirente real). `PaymentProviders.terminals(code): TerminalProvider?` (pelo provedor da intenção); `card()` fica só para operações novas. `TerminalOperationStatus(orderId /* ^ORD[0-9A-Z]{1,32}$, não looksLikeCardNumber */, externalReference, terminalRef, state, final: Boolean, amount, payment: TerminalPayment?)`, com `state = APPROVED` ⇔ `payment != null`; `TerminalPayment(paymentId /* ^[A-Z0-9]{1,40}$, não looksLikeCardNumber */, amount /* o amount, nunca paid_amount */, brand?, last4?, authorizationCode?, approvedAt)`. Mapeamento fechado **pela situação da order**: `created`, `at_terminal` → `PENDING` (não final; uma recusa de pagamento dentro dela não decide nada); `processed` com pagamento `processed` → `APPROVED` (final); `failed` → `DECLINED` (final); `canceled`, `expired` → `CANCELED` (final); qualquer outra (inclusive `refunded`, `action_required`), campo fora do formato, aprovado sem pagamento ou pagamento sem aprovado → `UNKNOWN_OUTCOME`. Bandeira e autorização normalizadas para os formatos do M3; fora deles, nulas (nunca derrubam a confirmação). Escrita com `X-Idempotency-Key` = `external_reference` = a referência do pedido. `first_digits` nunca é lido.
- **D4 — pedido e `remote_ref`:** o id da order (`^ORD[0-9A-Z]{1,32}$`) entra como formato explícito nos `CHECK`s de `payments.provider_request.remote_ref` e `payments.integration_call.remote_ref`; índice único parcial `provider_request_terminal_uk ON (payment_intent_id) WHERE operation = 'START_TERMINAL_OPERATION'`. Handler `TerminalOperationRequestHandler`: `send` só com a intenção `PENDING` e não vencida (`REQUEST_INVALID` sem chamada), pelo `terminals(provedor da intenção)`, com o `terminal_ref` gravado; `reconcile` por `operationsByReference`: exatamente um resultado que casa (referência, terminal e valor) → `Found(orderId)`; zero → `NotFound` (só no contrato do falso; a E10 confere); dois ou mais, ou um que não casa → `Ambiguous`.
- **D5 — confirmação pela consulta** (`TerminalOperationChecks.check(intentId)`, fora de transação, o único caminho que confirma): com o pedido `SENT`, `terminals(provedor da intenção).operation(remoteRef)`; casa só se `externalReference` = referência do pedido, `terminalRef` = o gravado, e o `amount` da operação e do pagamento = o da intenção. Grava em `terminal_operation` a última situação vista (`last_state`, `last_final`). Aprovado e casando, numa transação com a intenção travada: intenção `PENDING` → `card_transaction` (`SMART_POS`, `SALE`, `PROVIDER`, apelido, `acquirer` = código do provedor, `provider_payment_id`, bandeira, 4 últimos, autorização, `outcome = RECORDED`, `reported_by` nulo, `reported_at` = agora), intenção `SUCCEEDED` com `succeededAt` = `approvedAt` limitado a `[criação, agora]` (a regra da E02), `PaymentSucceeded`; intenção já final (`EXPIRED`, ou `SUCCEEDED` por outra operação) → `card_transaction` `DISCREPANCY` + divergência `CARD_APPROVED_AFTER_FINAL` (a da E03), uma vez por pagamento. `DECLINED`/`CANCELED` (finais) com a intenção `PENDING` → intenção `FAILED` com `SMART_POS_DECLINED`/`SMART_POS_CANCELED`, sem linha de cartão. Não casa ou `UNKNOWN_OUTCOME` (salvo falha de transporte, que é `QueryFailed` e só anda a cadência) → nada gravado na intenção nem na `card_transaction`; a intenção fica **segura** (`terminal_operation.held_reason` = `MISMATCH` ou `UNKNOWN_STATE`), sai da verificação automática e não vence, à espera da conciliação (E05), como a "intenção segurada por divergência" da §12.2; o log leva só o motivo estável.
- **D6 — expiração e aprovado tardio, nos dois modos:** vencida além da margem (`zeny.payments.smart-pos.expiry-grace`, `PT2M`): pedido `SENT` com a consulta dizendo `PENDING` → `expire(ExpiryProof.NotPaid)` (a order segue viva no terminal até a E19 cancelá-la); nunca marcado nem enviado → `NeverSent`; marcado sem `SENT` → só com a prova `NotFound` da conciliação (D4), depois da margem, como o Pix. **Intenção `EXPIRED` cuja última order vista não era final** (`last_final = false`): o job segue consultando na cadência, dentro de `zeny.payments.smart-pos.late-notice-window` (`P1D`), com ou sem aviso e com o polling ligado ou não; aprovado → `DISCREPANCY` (D5); order final sem pagamento → para de consultar. Assim nenhum aprovado tardio depende do webhook (RNF-02).
- **D7 — `card_transaction` do Smart POS:** coluna nova `provider_payment_id` (anulável, `CHECK` `^[A-Z0-9]{1,40}$`); `mode IN ('TEF','SMART_POS')`; `source IN ('CLIENT_REPORT','PROVIDER')`; coerência por modo: TEF ⇔ `CLIENT_REPORT` e aprovado com NSU; Smart POS ⇔ `PROVIDER`, aprovado com `provider_payment_id`, NSU nulo; índice único `(provider_payment_id, kind) WHERE provider_payment_id IS NOT NULL`. Nenhuma linha reescrita.
- **D8 — cadência e job:** `payments.terminal_operation` (`intent_id` PK/FK, `terminal_alias`, `terminal_ref`, `next_check_at`, `checks`, `requested_at` (para o aviso da E22), `last_state`, `last_final`, `held_reason`, `created_at`); a fórmula do Pix: próxima em `max(30 s, min(idade / 10, 30 min))`. Job `payments-terminal-checks` (ShedLock, `lockAtMostFor` `PT10M`, `zeny.payments.smart-pos.checks.interval` `PT30S`, `batch-size` 50; com `zeny.payments.smart-pos.polling-enabled=false`, só as avisadas, as vencidas e as do aprovado tardio), cada intenção isolada.
- **D9 — devolução:** o `refundSupport` de uma intenção Smart POS é `NOT_SUPPORTED` até a E19 (o estorno de cartão), o que leva ao reembolso manual pela H14 c; com teste.
- **D10 — documentação:** ARCHITECTURE §12.2, subseção "Cartão Smart POS (M7 E18)" (D1 a D9, custos aceitos); §13, job `payments-terminal-checks`; `docs/payments/provider-port-matrix.md` (linhas do terminal, `terminals(code)`, mapeamento, formatos; corrige a nota "a variante de `Paid` fica para o Smart POS da E18": o Smart POS tem caminho próprio de confirmação, como o TEF; `operationsByReference` e a semântica do `X-Idempotency-Key` a conferir na E10).

## Revisão de arquitetura

(a preencher pelo orquestrador depois da revisão do `revisor-arquitetura`)

### Task 1: Porta de terminal, `FAKE_PSP` e terminais configurados

**Objetivo:** implementar D3 (a porta, `terminals(code)` e o adaptador falso com o mapeamento fechado) e a configuração de terminais da D1, validada no boot.

**Áreas tocadas:**
- `payments/application/PaymentProviders.kt` (tipos da porta, `terminals(code)`), `payments/infrastructure/fake/FakePspPaymentProvider.kt`, novo `payments/infrastructure/fake/FakePspTerminalWire.kt`, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.smart-pos.terminals` e os demais `smart-pos.*` que as Tasks 2 e 3 usam, com os padrões da D2, D6 e D8);
- `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~45 min; 5 arquivos de produção, mais o documento.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentIntegrationLog`, `PaymentProviderConnection`, `CardNumbers`, o protocolo do `FakePspWire` (classificação de falhas, registro de chamadas).
- Produz: `TerminalProvider.startOperation(op: NewTerminalOperation): TerminalOperationStatus`, `operation(orderId: String, correlationRef: String): TerminalOperationStatus`, `operationsByReference(externalReference: String, correlationRef: String): List<TerminalOperationStatus>`; `NewTerminalOperation(operationId, terminalRef, amount, correlationRef)`; `TerminalOperationStatus(orderId, externalReference, terminalRef, state, final, amount, payment)`; `TerminalOperationState { PENDING, APPROVED, DECLINED, CANCELED }`; `TerminalPayment(paymentId, amount, brand, last4, authorizationCode, approvedAt)`; `PaymentProviders.terminals(code: PaymentProviderCode): TerminalProvider?`; `PaymentsProperties.smartPos` (`terminals: Map<String, String>`, `intentValidity`, `expiryGrace`, `lateNoticeWindow`, `pollingEnabled`, `checks.interval`, `checks.batchSize`) e `ProviderIds.isOrderId(value)`.

**Critérios de aceite:**
- WireMock: criar manda `POST /v1/orders` com `X-Idempotency-Key` e `external_reference` iguais ao `operationId`, `config.point.terminal_id` = `terminalRef` e o valor em texto (`"50.00"`); consultar e buscar devolvem o status; o mapeamento fechado da D3 (cada situação da order, recusa de pagamento dentro de order não final → `PENDING`); situação desconhecida, id de order ou de pagamento fora do formato ou com cara de PAN, aprovado sem pagamento ou pagamento sem aprovado → `UNKNOWN_OUTCOME`; `first_digits` com um PAN de teste nunca aparece no log nem no `integration_call` (Review Focus 3). Teste: `FakePspTerminalWireTest`.
- `terminals(code)` acha o adaptador pelo código, escolhido ou não; `card()` segue a seleção. Teste: no `PaymentProvidersTest` (existente) ou num novo.
- Boot: apelido fora do formato (inclusive com 13 dígitos) ou id remoto fora do formato → o contexto não sobe. Teste: `SmartPosPropertiesTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Intenção Smart POS, pedido ao terminal e envio

**Objetivo:** implementar D2 e D4: a intenção nasce com a linha de operação e um único pedido `START_TERMINAL_OPERATION`, que o envio direto e o job da E14 levam ao provedor da intenção, com a conciliação por busca.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1300__create_terminal_operations.sql` (`terminal_operation` com as colunas da D8; `CHECK`s de `remote_ref`; `provider_request_terminal_uk`);
- novo `payments/application/TerminalOperations.kt` (início, envio, leitura e a interface `TerminalOperationStore`), novo `payments/infrastructure/TerminalOperationPersistence.kt`, novo `payments/application/TerminalOperationRequestHandler.kt`, `payments/application/PaymentRequests.kt` (`enqueueTerminalOperation`), `payments/domain/PaymentProviderRequest.kt` (fábrica `terminalOperation`, KDoc da operação), `payments/application/CardPayments.kt` (roteamento por modo), `payments/PaymentsApi.kt` e `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsErrorCodes.kt`;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais a migração.

**Depende de:** Task 1 (a porta, `terminals(code)`, `PaymentsProperties.smartPos`).

**Interfaces:**
- Consome: `PaymentRequests`, `PaymentRequestSender`/`PaymentRequestRecorder` (E14), `PaymentIntentStore`, `PaymentProviders.card()`/`terminals(code)`, `PaymentProviderConnectionSource`, `PaymentIdentifiers.newServerReference()`.
- Produz: `CardMode.SMART_POS`; `CardIntentRequest.terminal: String?`; `PaymentsApi.sendTerminalOperation(intentId: PaymentIntentId): TerminalOperationView` e `terminalOperation(intentId: PaymentIntentId): TerminalOperationView?` com `TerminalOperationView(intentId, terminal /* apelido */, requestStatus, held: Boolean)`; `TerminalOperationStore` (`add`, `find(intentId)`; a Task 3 acrescenta a cadência); `PaymentRequests.enqueueTerminalOperation(intentId): ProviderRequestSummary`; códigos `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`, `CARD_TERMINAL_UNKNOWN`.

**Critérios de aceite:**
- `startCardIntent` com `SMART_POS` e apelido conhecido cria, na mesma transação, a intenção `PENDING` do provedor de cartão com `expiresAt` e `providerReference` `[a-z]{32}`, a linha `terminal_operation` com o `terminal_ref` resolvido e o pedido; sem provedor de cartão ou sem conexão → `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido desconhecido → `422 CARD_TERMINAL_UNKNOWN`; TEF com terminal ou Smart POS sem terminal → `400 PAYMENT_INTENT_INVALID`; nada gravado nos recusados (Review Focus 5). Teste: `SmartPosIntentTest` (`@IntegrationTest`).
- `sendTerminalOperation` leva a order ao WireMock com o `terminal_ref` gravado (mesmo depois de o apelido ser repontado na configuração) e deixa o pedido `SENT` com o id da order em `remote_ref`, inclusive um id de 29 caracteres com 13 dígitos ou mais; intenção que já não está `PENDING` ou vencida → `REQUEST_INVALID` sem chamada; o provedor da intenção, não a seleção, recebe o envio depois de trocar `card-provider`. Teste: `TerminalOperationSendTest`.
- Um pedido por intenção e conciliação (Review Focus 4): `enqueueTerminalOperation` repetido devolve o mesmo pedido (o índice recusa o segundo); envio direto e job simultâneos → uma única criação no WireMock; timeout de leitura → busca: um resultado que casa grava `SENT` sem segunda criação, zero reenvia com a mesma referência, dois ou um que não casa → nada reenviado (`Ambiguous`). Teste: `TerminalOperationReconciliationTest`.
- Migração: `terminal_operation` com FK e índice de cadência; `remote_ref` aceita o id da order nas duas tabelas. Teste: num `TerminalOperationMigrationTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 3: Verificação pela consulta, polling, expiração e a venda na `card_transaction`

**Objetivo:** implementar D5 a D9: a consulta que confirma, recusa, vence, segura ou registra a divergência, com a cadência, o aprovado tardio pelo polling e o job.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1400__allow_smart_pos_card_transactions.sql` (D7);
- novo `payments/application/TerminalOperationChecks.kt`, novo `payments/infrastructure/TerminalChecksJob.kt`, `payments/infrastructure/TerminalOperationPersistence.kt` (cadência, devidas, última situação, segura), `payments/domain/CardTransaction.kt` (a venda do provedor), `payments/infrastructure/CardTransactionPersistence.kt`, `payments/PaymentsApi.kt` (`CardTransactionSource.PROVIDER`, `providerPaymentId` na view), `payments/application/PaymentRefundOrders.kt` se o `NOT_SUPPORTED` do Smart POS pedir;
- `docs/ARCHITECTURE.md` §12.2 e §13;
- testes.

**Tamanho:** ~60 min; 7 arquivos de produção, mais a migração e o documento.

**Depende de:** Task 2 (`TerminalOperations`, `TerminalOperationStore`, o pedido `SENT` com `remote_ref`).

**Interfaces:**
- Consome: `TerminalProvider.operation` por `terminals(provedor da intenção)`, `TerminalOperationStore`, `PaymentIntentService.expire` com `ExpiryProof.NotPaid`/`NeverSent`/`NotFound`, `ConfirmationDiscrepancyStore` (`CARD_APPROVED_AFTER_FINAL`), o outbox.
- Produz: `TerminalOperationChecks.check(intentId: PaymentIntentId): TerminalCheckOutcome` (`Confirmed`, `AlreadyConfirmed`, `Failed`, `Expired`, `StillPending`, `Discrepancy`, `Held`, `QueryFailed`, `NotApplicable`) e `checkDue(): TerminalCheckRun`; `TerminalOperationStore.markRequested(provider: PaymentProviderCode, orderId: String, now: Instant): List<PaymentIntentId>` (para o webhook da E22: marca a `PENDING`, ou `EXPIRED` dentro da janela e não segura); `TerminalChecksJob` com `LOCK_NAME = "payments-terminal-checks"`; `CardTransactionView.providerPaymentId`.

**Critérios de aceite:**
- Polling: o job confirma a operação aprovada no WireMock: uma `card_transaction` `RECORDED` (`SMART_POS`, `PROVIDER`, apelido, bandeira e 4 últimos, sem NSU), intenção `SUCCEEDED` com `succeededAt` limitado a `[criação, agora]`, um `PaymentSucceeded`; repetir a verificação → `AlreadyConfirmed`, sem linha nem evento. Teste: `TerminalChecksJobTest`.
- Recusada ou cancelada (order final) → intenção `FAILED` com `SMART_POS_DECLINED`/`SMART_POS_CANCELED`, sem linha de cartão; recusa de pagamento com a order ainda `at_terminal` → segue `PENDING`. Teste: `TerminalOperationChecksTest`.
- Resposta que não casa (Review Focus 1) → nada confirmado nem gravado, intenção `PENDING` segura (`held = true` na leitura), fora da verificação automática e sem vencer depois da validade. Teste: `TerminalOperationMismatchTest`.
- Expiração e aprovado tardio (Review Focus 2), com `polling-enabled` ligado e desligado e sem aviso: consulta `PENDING` além da margem → `EXPIRED`; nunca enviada → `EXPIRED` sem consulta; marcada sem `SENT` → só com `NotFound`; aprovada depois de vencida → `DISCREPANCY` uma vez; aprovada por outra operação depois de `SUCCEEDED` → `DISCREPANCY`; order final sem pagamento depois de vencida → para de consultar. Teste: `TerminalOperationExpiryTest` (relógio controlado).
- Migração sobre linhas TEF existentes: seguem válidas; Smart POS exige `provider_payment_id` no formato e `PROVIDER`; o mesmo pagamento duas vezes → índice único; a tabela segue *append-only*; o `CardTransactionMigrationTest` continua passando. Teste: `SmartPosCardTransactionMigrationTest`.
- `refundSupport` de uma intenção Smart POS → `NOT_SUPPORTED`. Teste: no `RefundSupportTest`.
- ARCHITECTURE: `grep -n "payments-terminal-checks" docs/ARCHITECTURE.md` e `grep -n "Cartão Smart POS (M7 E18)" docs/ARCHITECTURE.md` devolvem as linhas.
- Verificação da fatia: os mesmos comandos da Task 2.

## Notas para as próximas etapas

- **E22:** webhook `POST /payments/webhooks/{code}/terminal` (realm e segredo do provedor, corpo só como aviso, `markRequested`, executor de verificações com conjunto em voo próprio ou extraído do `PixWebhooks`, limite de corpo para os dois controllers); o `billing` com `card: { mode: SMART_POS, terminal }`, `sendTerminalOperation` no `ReceiptRequestCharges`, `409` no `card-result` de pedido Smart POS, `card.mode`/`terminalId` antes da venda e o valor de verificação `PROVIDER_CONFIRMED`; o contrato para os clientes (como descobrir os apelidos; a situação do envio na resposta, como o `sending` do Pix); o critério ponta a ponta da E18 (webhook e polling, o pagamento na conta uma única vez).
- **E19:** cancelar a order no vencimento da intenção (a operação de cancelar entra na porta) e a pré-autorização no terminal pelo mesmo pedido; `kind` cresce (o índice único do Smart POS já inclui o `kind`); o estorno de cartão faz o `refundSupport` do Smart POS virar `SUPPORTED`.
- **E05:** casar o Smart POS pelo `provider_payment_id`, pela order e pelo `terminal_ref`; resolver a intenção segura (D5) e as divergências.
- **E10:** conferir `operationsByReference` (consistência da busca), o `X-Idempotency-Key` repetido, o mapeamento das situações, recusa seguida de outro cartão na mesma order, `amount` × `paid_amount` no parcelado e o formato dos ids contra o adquirente real.
