# E03 do M7 — Cartão TEF e guarda de PAN: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** recusar e mascarar qualquer sequência que pareça número de cartão nos DTOs de pagamento e no log; receber cartão integrado no modo TEF em duas fases (o servidor cria a intenção, o cliente executa o TEF e reporta, idempotente por NSU + terminal, com a resposta dizendo se o cliente confirma ou desfaz, e o aprovado tardio registrado como divergência), com o pagamento "não verificado" na conta pela regra H4; e aceitar o reembolso manual de recebimento integrado só quando o provedor não devolve.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E03", **H14** (decisões do usuário de 2026-11-26), H13, H4, "Restrições e invariantes" e os handoffs da E01, E14, E15, E16 e E17. SPEC §5.11 (RF-PAG-02, RF-PAG-05), §8.2.8 (`CardTransaction`), §8.3, RNF-10, RN-03. ARCHITECTURE §3.1, §7, §8 (PCI), §11, §12 ("Cartão — TEF"; "a conciliação cobre o TEF reportado"), §12.1 (D8), §12.2 ("Recebimento integrado na conta (M7 E15)", "Reembolso integrado na conta (M7 E17)"). `docs/payments/provider-port-matrix.md`. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (regras de cartão do manual), `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Docker, observabilidade e CI` (logs, ECS no `prod`), `ZenyHotelManager - Arquitetura e estrutura de módulos` (API pública na raiz do pacote) e as capturas pendentes do M7. Código-modelo: `shared` (raiz: `ExtensibleEnum`; `shared/web/ApiExceptionHandler` `validationProblem` e `FieldViolations`; `shared/infrastructure/scheduling/ShedLockLogFilterInstaller.kt` e o teste `ShedLockLogFilterStructuredOutputTest`); `payments` (`PaymentIntentService`, `PaymentProviders`, `ManualPaymentProvider`, `PaymentPixCharges`, `PixChargeChecks` e a expiração de intenção, `domain/PaymentIntent.kt`, `ConfirmationDiscrepancy`, a migração `V2026_11_21_1000` com `payment_intent_provider_reference_uk`); `billing` (`ReceiptRequestService`, `ReceiptRequestCharges`, `domain/ReceiptRequest.kt`, `domain/Payment.kt` `PaymentReferences`, `PaymentService.refund`, `RefundRequestService`).

**Architecture:** a guarda de PAN no `shared` (API pública na raiz, tratamento do erro em `shared/web`, máscara no log em `shared/infrastructure/logging`); o cartão TEF no `payments` (provedor `TEF` próprio, não integrado, H14 b); o `billing` o recebe pelo pedido de recebimento neutro da E15. Nenhuma aresta nova.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (log estruturado ECS no `prod`), Jakarta Validation, Logback, Hibernate 7.4, Flyway 12, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** PAN e CVV nunca entram (RNF-10): recusa nos DTOs, defesa no domínio e máscara no log nos dois formatos (texto e ECS), inclusive na pilha de exceção (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** o reporte do cliente TEF (NSU, autorização, bandeira, 4 últimos, terminal, adquirente, resultado, código de recusa) e todo texto livre dos DTOs de pagamento (Tasks 1, 2 e 3).
- **cálculo de valor monetário:** valor reportado contra o da intenção; reembolso manual de recebimento integrado contra os pedidos em andamento (Tasks 2 e 3).
- **concorrência:** dois reportes simultâneos do mesmo NSU + terminal (na mesma intenção e em intenções diferentes); reporte × expiração da intenção TEF (Task 2).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.card_transaction` (*append-only*); `confirmation_discrepancy` (*append-only*, com linhas) ganha tipo e colunas de cartão; `CHECK` de `method` do `billing.receipt_request` alargado (Tasks 2 e 3).
- **autenticação ou autorização:** quem reporta o resultado TEF (`billing.payments.receive`) e o reembolso manual que muda de regra (Task 3).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só bandeira, 4 últimos, NSU, autorização, terminal e adquirente. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração.
- Coerência com o M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$` — a guarda não afrouxa essas regras.
- RN-03: transação de cartão, pagamento e divergência nunca editados nem apagados; correção é linha nova.
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key`; o reporte TEF aprovado é idempotente por `(terminal_id, nsu)` normalizados (maiúsculas, sem espaços nas pontas).
- Contrato TEF de duas fases (H14 a), escrito no OpenAPI e na §12.2: `2xx` com `outcome = RECORDED` → o cliente confirma no TEF; `2xx` com `outcome = DISCREPANCY` → o cliente desfaz se ainda puder (a divergência fica para a conciliação); `409`/`422` → desfazer; `5xx` ou timeout → repetir o mesmo reporte antes de decidir.
- `payments` não chama `billing`; o `billing` registra o pagamento pelo `PaymentSucceeded`, no turno da H4.
- Nenhum texto livre do cliente ou do provedor em log, trilha, evento ou tabela *append-only*; o código de recusa do TEF é normalizado (`^[0-9A-Z]{1,6}$`) e a falha da intenção é o código estável `TEF_DECLINED`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem NSU nem autorização (só se existem).
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Migrações nas pastas `payments` e `billing`, versões posteriores a `V2026_11_26_1100`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN em campo livre e falsos positivos:** PAN no `reason` de estorno, ajuste, transferência, reabertura, movimento de caixa e reembolso → `400 CARD_NUMBER_NOT_ACCEPTED`; PAN seguido de CVV ou validade ("4111 1111 1111 1111 123") também; um CNPJ com máscara, um código de reserva e um `endToEndId` passam. Task 1.
2. **Log em `prod`:** o PAN numa mensagem, num argumento estruturado e na mensagem de uma exceção sai mascarado no ECS e no texto. Task 1.
3. **Reporte TEF repetido, concorrente, tardio ou contraditório:** mesmo NSU + terminal duas vezes (sequencial e simultâneo, inclusive em duas intenções) → um pagamento e, na outra intenção, `409`; mesmo NSU em dois terminais → dois pagamentos; aprovado com a intenção já `EXPIRED`/`FAILED`/`SUCCEEDED` → `DISCREPANCY` registrada, sem segundo pagamento. Task 2.
4. **Valor reportado diferente do da intenção:** `422 CARD_AMOUNT_MISMATCH`, nada gravado. Task 2.
5. **Reembolso manual de recebimento integrado:** Pix integrado sem pedido em andamento → `422` apontando para `/refund-requests`; cartão TEF (o provedor não devolve) → passa; provedor desligado → passa; com pedido integrado em andamento → `422`. Task 3.

## Decisões do plano

- **D1 — guarda de PAN** (`shared`):
  - `CardNumbers` na raiz do `shared`: **candidato** = sequência de dígitos em grupos separados por um espaço ou um hífen (ou contígua), delimitada por não dígito; para a **recusa nos DTOs**, é PAN se a sequência inteira, ou um prefixo dela formado por grupos inteiros, tem de 13 a 19 dígitos e passa no Luhn (pega o PAN seguido de CVV ou validade); sequência contígua acima de 19 dígitos não é janelada (o `endToEndId` e o `txid` passam). Para a **máscara no log**, a mesma regra mais janelas de 13 a 19 dígitos dentro de grupos (mais agressiva: no log, o falso positivo só esconde dígitos). `looksLikeCardNumber(text): Boolean`, `mask(text): String` (só os 4 últimos). Custo aceito: cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são cartão (um CNPJ sem máscara, um telefone com DDI) é recusada num texto livre; a mensagem de erro diz para separar ou mascarar.
  - Anotação `@NoCardNumber` (Jakarta) e o validador na raiz do `shared`, ao lado de `ExtensibleEnum`; aplicada **a toda propriedade `String` (e `List<String>`) dos DTOs de request** de `billing.web` e `payments.web` (inclusive `BillingDtos.kt`, `FolioStatementDtos.kt`, `CashierDtos.kt`, `PaymentDtos.kt`, `ReceiptRequestDtos.kt`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt` e os desta etapa); teste de arquitetura que falha quando uma propriedade `String` de um DTO de request desses pacotes fica sem ela (E18, E19 e o PDV do M8 herdam a regra). Campo desconhecido no corpo segue ignorado pelo Jackson, como hoje (não é gravado nem logado; os testes que o exigem não mudam).
  - Erro: `400` com `code = CARD_NUMBER_NOT_ACCEPTED` **no nível do problema** sempre que houver uma violação de `@NoCardNumber`, vencendo as demais; no campo, o mesmo código; o valor nunca vai ao problema. Testes existentes que mudam de propósito (sem trailer, do M3): `PaymentsApiTest` (~648-666, `4111111111111111` em `nsu`, `cardLast4`, `cardBrand`) e `CardPreAuthorizationsApiTest` (~159-163) passam a esperar `CARD_NUMBER_NOT_ACCEPTED`; o desenvolvedor troca só o código esperado e a revisora justifica o apontamento da verificação mecânica.
  - Máscara no log nos dois formatos: no ECS do `prod` por um customizador dos membros JSON do log estruturado do Boot (valor de texto de mensagem, de argumentos e de `error.*` passa por `CardNumbers.mask`); no texto do `local`, por conversores de mensagem e de exceção instalados programaticamente (molde do `ShedLockLogFilterInstaller`, sem `logback-spring.xml`). O desenvolvedor confere os pontos de extensão do Boot 4.1 e relata se algum não existir.
  - *Alternativa descartada:* só validar campos de cartão (o PAN entra por campo livre).
- **D2 — transação de cartão** (`payments.card_transaction`, *append-only*, `REVOKE UPDATE, DELETE, TRUNCATE`, em `AppendOnlyTables`): `id`; `intent_id` (FK); `mode` (`TEF`; a E18 acrescenta `SMART_POS`); `kind` (`SALE`; a E19 acrescenta os dela); `source` (`CLIENT_REPORT`; a E18 acrescenta a do provedor; a verificação é derivada pela E05, não coluna); `terminal_id` (`^[A-Za-z0-9_-]{1,32}$`); `acquirer` (anulável, `^[A-Z0-9_]{1,30}$`, H14 b); `nsu` (anulável só em `DECLINED`); `authorization_code`, `brand`, `last4` (anuláveis); `amount`; `result` (`APPROVED`, `DECLINED`); `decline_code` (só em `DECLINED`, `^[0-9A-Z]{1,6}$`); `reported_by` (anulável: sistema na E18); `reported_at`. Índice único `(terminal_id, nsu, kind) WHERE nsu IS NOT NULL`. Uma intenção pode ter várias transações (SPEC §8.2.8): `cardTransactions(intentId): List`.
- **D3 — provedor TEF e reporte** (`payments`):
  - `PaymentProviderCode.TEF`, **não integrado** (como o `MANUAL`: sem linha de configuração nem credencial), ligado por `zeny.payments.tef.enabled` (padrão `false`; `true` no `local` e nos testes) e com a validade `zeny.payments.tef.intent-validity` (`PT15M`); um `TefPaymentProvider` que só deixa a intenção `PENDING` com `expiresAt`; a expiração pela validade entra no job de expiração existente (ou num passo dele), sem consulta (o TEF não tem provedor a consultar).
  - `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView` (finalidade, destino, valor, `mode = TEF`, validade opcional de 1 a 60 min); TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`.
  - `PaymentsApi.reportCardResult(intentId, report: CardReport): CardReportOutcome` (`@Transactional`, `@Audited payments.card.report`): `CardReport` confere formatos e chama `CardNumbers.looksLikeCardNumber` em cada texto no `init` (defesa no domínio); trava a intenção; normaliza NSU, autorização, bandeira; com `(terminal, nsu)` já gravado: mesma intenção e mesmos dados → o mesmo resultado (idempotente), dados diferentes ou outra intenção → `409 CARD_REPORT_CONFLICT` (o `23505` da corrida também vira esse `409`); valor diferente do da intenção → `422 CARD_AMOUNT_MISMATCH`, nada gravado; aprovado numa intenção `PENDING` → transação, intenção `SUCCEEDED` com **`providerReference` nulo** (o NSU só na `card_transaction`, por causa do `payment_intent_provider_reference_uk`), `PaymentSucceeded` pelo outbox, `outcome = RECORDED`; aprovado numa intenção já final (`EXPIRED`, `FAILED`, `SUCCEEDED` por outro NSU) → transação gravada, divergência `CARD_APPROVED_AFTER_FINAL` em `confirmation_discrepancy` (coluna nova `card_transaction_id`; `observed_end_to_end_id` passa a anulável só nesse tipo, por `CHECK`; deduplicada por transação), nenhum evento, `outcome = DISCREPANCY`; recusado → transação `DECLINED`, intenção `FAILED` com `TEF_DECLINED` e o evento de falha, `outcome = DECLINED` (nova tentativa = novo pedido).
  - `PaymentsApi.cardTransactions(intentId): List<CardTransactionView>` para o `billing`.
  - A confirmação de cartão não passa pelo `ProviderObservations` do Pix (evita o falso `DIFFERENT_END_TO_END_ID` da nota da E01).
  - *Alternativas descartadas (H14):* aceitar sempre o aprovado; recusar e deixar à E05; o código do adquirente com `mode = TEF`.
- **D4 — no `billing`:**
  - O pedido de recebimento (E15) aceita `CREDIT_CARD` e `DEBIT_CARD` (`CHECK` de `method` alargado) com o subobjeto `card: { mode: TEF }` e `expiresInMinutes` de 1 a 60 (padrão a validade do TEF), sobre `PaymentsApi.startCardIntent`; o controller não chama o envio da cobrança Pix para o cartão.
  - `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result` (`billing.payments.receive`, `Idempotency-Key`, corpo `terminalId`, `acquirer?`, `nsu?`, `authorizationCode?`, `brand?`, `last4?`, `amount`, `approved`, `declineCode?`; todos `@NoCardNumber`) chama `reportCardResult` e devolve o `outcome` com a instrução do contrato de duas fases no OpenAPI. Qualquer um com `billing.payments.receive` reporta (custo aceito: o reporte não é amarrado a quem pediu; a trilha registra quem reportou).
  - O `PaymentSucceededListener` registra o pagamento pela regra H4 com as referências da transação aprovada (`ReceiptRequest.draft()` passa a levar NSU, autorização, bandeira e 4 últimos lidos de `cardTransactions`).
  - A leitura do pedido e do pagamento expõe `card: { mode, terminalId, acquirer, verification }` com `verification = UNVERIFIED` (`x-extensible-enum`, derivada: reportado pelo cliente e ainda não conciliado).
- **D5 — reembolso manual de recebimento integrado (H14 c):** `PaymentService.refund` de um recebimento cuja intenção não é `MANUAL`: só passa se o `payments` provar que não devolve por ele — `PaymentsApi.refundSupport(intentId): RefundSupport` (`SUPPORTED`, `NOT_SUPPORTED`, `PROVIDER_NOT_CONFIGURED`), nova, sem gravar nada — e sem pedido integrado `AWAITING_REFUND`/`UNALLOCATED` do mesmo recebimento; senão `422 REFUND_REQUIRES_PROVIDER` (aponta para `/refund-requests`). O cartão TEF sai `NOT_SUPPORTED` até a E19.
- **D6 — documentação:** ARCHITECTURE §12.2, subseção nova "Cartão TEF e guarda de PAN (M7 E03)" (D1 a D5, o contrato de duas fases, alternativas e custos aceitos); a §12.2 da E17 passa a citar a regra D5; corrigir "na E03, o pedido ao terminal" para E18; `docs/payments/provider-port-matrix.md` (linha do TEF e a nota da variante de `Paid`); SPEC §8.3 se o evento de falha mudar.

## Revisão de arquitetura

(a preencher pelo orquestrador depois do `revisor-arquitetura`)

---

### Task 1: Guarda de PAN nos DTOs de pagamento e no log

**Objetivo:** implementar D1.

**Áreas tocadas:**
- novos `shared/CardNumbers.kt` e `shared/NoCardNumber.kt` (anotação e validador), `shared/infrastructure/logging/CardNumberLogMasking.kt` (customizador do ECS e conversores do texto, com o instalador);
- `shared/web/ApiExceptionHandler.kt` (precedência do `CARD_NUMBER_NOT_ACCEPTED`), `src/main/resources/application.yaml` (registro do customizador, se for por propriedade);
- `billing/web/BillingDtos.kt`, `FolioStatementDtos.kt`, `CashierDtos.kt`, `PaymentDtos.kt`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt` (a anotação nas propriedades `String` de request; `ReceiptRequestDtos.kt` não tem `String` hoje);
- testes (inclusive a troca do código esperado no `PaymentsApiTest` e no `CardPreAuthorizationsApiTest`, D1).

**Tamanho:** ~60 min; 12 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces:**
- Produz: `CardNumbers.looksLikeCardNumber(text: String): Boolean`, `CardNumbers.mask(text: String): String`, `@NoCardNumber`, o código `CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- `CardNumbers`: positivos — números de teste de bandeiras (13, 15, 16 e 19 dígitos), com espaços, com hífens, PAN seguido de CVV e de validade; negativos — 16 dígitos que falham no Luhn, 12 e 20 dígitos contíguos, um `endToEndId`, um CNPJ com máscara, um telefone com DDD formatado; `mask` deixa só os 4 últimos, e a máscara do log pega janelas dentro de grupos. Teste: `CardNumbersTest` (unitário).
- PAN no `reason` de estorno, ajuste, transferência, divisão, reabertura de conta, movimento de caixa, reembolso manual e pedido de reembolso, e no NSU ou na autorização do recebimento manual → `400` com `code = CARD_NUMBER_NOT_ACCEPTED` no problema e no campo, sem o valor no corpo, nada gravado (Review Focus 1). Teste: `CardNumberGuardApiTest` (`@IntegrationTest`).
- Toda propriedade `String` de DTO de request em `billing.web` e `payments.web` tem `@NoCardNumber`. Teste: `CardNumberGuardArchitectureTest` (no pacote `architecture`).
- Mensagem, argumento estruturado e exceção com PAN saem mascarados no ECS e no texto (Review Focus 2). Teste: `CardNumberLogMaskingTest` (no molde do `ShedLockLogFilterStructuredOutputTest`).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

### Task 2: Cartão TEF no `payments`: intenção, reporte em duas fases, idempotência e divergência

**Objetivo:** implementar D2 e D3.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1000__create_card_transactions.sql` (tabela; tipo e colunas de cartão em `confirmation_discrepancy`);
- novos `payments/domain/CardTransaction.kt` (com `CardReport`), `payments/application/CardPayments.kt` (`start`, `report`, leitura), `payments/infrastructure/CardTransactionPersistence.kt`, `payments/infrastructure/TefPaymentProvider.kt`;
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação e expiração do TEF), `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`, `payments/domain/ConfirmationDiscrepancy.kt` e `payments/infrastructure/PaymentsPersistence.kt` (divergência de cartão), `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.tef.*`);
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração.

**Depende de:** Task 1 (`CardNumbers.looksLikeCardNumber` no `init` do `CardReport`).

**Interfaces:**
- Consome: `PaymentIntentStore`, a trava da intenção, o outbox (`PaymentSucceeded`, `PaymentFailed`), a expiração de intenção, `CardNumbers`.
- Produz: `PaymentProviderCode.TEF`; `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView`, `reportCardResult(intentId: PaymentIntentId, report: CardReport): CardReportOutcome` (`outcome`: `RECORDED`, `DISCREPANCY`, `DECLINED`; e a `CardTransactionView`), `cardTransactions(intentId: PaymentIntentId): List<CardTransactionView>`; `CardTransactionView(id, intentId, mode, kind, source, terminalId, acquirer, nsu, authorizationCode, brand, last4, amount, result, declineCode, reportedAt)`; códigos `PAYMENT_TEF_NOT_ENABLED`, `CARD_AMOUNT_MISMATCH`, `CARD_REPORT_CONFLICT`.

**Critérios de aceite:**
- `startCardIntent` cria intenção `PENDING` do `TEF` com `expiresAt`; TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`; a intenção vencida expira pelo job, sem consulta. Teste: `CardPaymentsTest` (`@IntegrationTest`, relógio controlado).
- Aprovado → `RECORDED`, intenção `SUCCEEDED` com `providerReference` nulo, uma transação `CLIENT_REPORT`, um `PaymentSucceeded`, trilha `payments.card.report` sem NSU nem autorização; recusado → `DECLINED`, intenção `FAILED` com `TEF_DECLINED`, nenhum `PaymentSucceeded`. Teste no `CardPaymentsTest`.
- Idempotência e conflitos: mesmo NSU + terminal repetido → o mesmo resultado, sem segundo evento; simultâneo na mesma intenção e em duas intenções (barreira) → um evento e, na outra, `409 CARD_REPORT_CONFLICT`, nenhum `500`; mesmo NSU em dois terminais → duas transações aprovadas; valor diferente → `422 CARD_AMOUNT_MISMATCH`, nada gravado (Review Focus 3 e 4). Teste no `CardPaymentsTest` e `CardReportConcurrencyTest`.
- Aprovado com a intenção já `EXPIRED`, `FAILED` ou `SUCCEEDED` por outro NSU → `DISCREPANCY`, transação e divergência `CARD_APPROVED_AFTER_FINAL` gravadas uma vez, nenhum evento. Teste no `CardPaymentsTest`.
- `CardReport` com PAN em qualquer texto → recusado no domínio. Teste no `CardPaymentsTest`.
- Migração: `card_transaction` *append-only*, índice único parcial, `CHECK`s de formato e de `result`/`decline_code`/`nsu`; `confirmation_discrepancy` aceita o tipo novo só com `card_transaction_id` e sem `endToEndId`, sem mudar as linhas existentes; as listas de tipos em Kotlin e SQL seguem amarradas; nenhuma coluna `pan`/`card_number`/`cvv` em migração (inspeção do texto dos `.sql`). Teste: `CardTransactionMigrationTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 3: TEF na conta e reembolso manual de recebimento integrado

**Objetivo:** implementar D4, D5 e D6.

**Áreas tocadas:**
- migração nova `billing/V2026_11_27_1100__allow_card_receipt_requests.sql`;
- `billing/application/ReceiptRequestService.kt` (forma de cartão, `reportCardResult`, referências na confirmação), `billing/domain/ReceiptRequest.kt` (`draft()` com as referências), `billing/application/ReceiptRequestCharges.kt` (não envia cobrança Pix para cartão), `billing/web/ReceiptRequestsController.kt` e `ReceiptRequestDtos.kt` (subobjeto `card`, `card-result` e a instrução de duas fases), `billing/web/PaymentDtos.kt` e `billing/application/PaymentService.kt` (`card` na leitura do pagamento; a regra D5 no `refund`), `billing/BillingErrorCodes.kt` (`REFUND_REQUIRES_PROVIDER`), `billing/Payments.kt` (espelhos `CardVerification`, `CardMode`);
- `payments/PaymentsApi.kt` e `payments/application/PaymentRefundOrders.kt` (`refundSupport`);
- `docs/ARCHITECTURE.md` §12.2, `docs/payments/provider-port-matrix.md`; `api/openapi.yaml` (regenerado);
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração, o contrato e os documentos.

**Depende de:** Task 2 (`startCardIntent`, `reportCardResult`, `cardTransactions`).

**Interfaces:**
- Consome: a `PaymentsApi` de cartão da Task 2; o pedido de recebimento da E15; o `RefundRequestStore.pendingAmountOf` da E17.
- Produz: `POST /folios/{folioId}/receipt-requests` com `method` `CREDIT_CARD`/`DEBIT_CARD` e `card`; `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result`; `PaymentsApi.refundSupport(intentId: PaymentIntentId): RefundSupport`; o código `REFUND_REQUIRES_PROVIDER`.

**Critérios de aceite:**
- TEF na conta: o pedido por cartão cria a intenção TEF (sem envio de cobrança); o `card-result` aprovado devolve `outcome = RECORDED` e registra exatamente um pagamento na conta pela regra H4, com NSU, autorização, bandeira e 4 últimos; o reporte repetido não gera segundo pagamento; o pagamento e o pedido mostram `card.verification = UNVERIFIED`; recusado → `DECLINED`, nenhum pagamento; aprovado depois da validade → `DISCREPANCY`, nenhum pagamento. Teste: `CardReceiptRequestTest` (`@IntegrationTest`).
- Reembolso manual (Review Focus 5): Pix integrado sem pedido em andamento → `422 REFUND_REQUIRES_PROVIDER`; com o provedor desligado → passa; cartão TEF → passa; recebimento integrado com pedido em andamento → `422`; recebimento `MANUAL` → como hoje. Teste: `IntegratedManualRefundTest`; o `PaymentsApiTest` continua verde.
- Contrato: as descrições do `card-result` trazem as instruções de duas fases (busca no `api/openapi.yaml`: `grep -n "desfaz" api/openapi.yaml` devolve linhas).
- ARCHITECTURE escrita (D6): `grep -n "Cartão TEF e guarda de PAN (M7 E03)" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E18:** `mode = SMART_POS` e a `source` do provedor na `card_transaction`; a confirmação pela consulta ao terminal; os primeiros dígitos da resposta do adquirente nunca são gravados.
- **E19:** `kind` cresce; o índice único inclui o `kind`; o estorno de cartão faz o `refundSupport` do TEF/Smart POS virar `SUPPORTED`.
- **E05:** conciliar o `UNVERIFIED` pela fonte de transações do `acquirer` gravado (H14 b); as divergências `CARD_APPROVED_AFTER_FINAL`; o pedido `AWAITING_PAYMENT` de cartão cuja intenção expirou.
- **E20:** a tokenização (H14 d), com a §8.3 e a rotação de chaves.
