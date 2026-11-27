# E03 do M7 — Cartão TEF: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** receber cartão integrado no modo TEF em duas fases (o servidor cria a intenção, o cliente executa o TEF e reporta, idempotente por NSU + terminal, com a resposta dizendo se o cliente confirma ou desfaz, e o aprovado tardio registrado como divergência), com o pagamento "não verificado" na conta pela regra H4; e aceitar o reembolso manual de recebimento integrado só quando o provedor não devolve.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E03", **H14**, **H15** (a guarda de PAN saiu para a E21, da qual esta etapa depende) (decisões do usuário de 2026-11-26), H13, H4, "Restrições e invariantes" e os handoffs da E01, E14, E15, E16 e E17. SPEC §5.11 (RF-PAG-02, RF-PAG-05), §8.2.8 (`CardTransaction`), §8.3, RNF-10, RN-03. ARCHITECTURE §3.1, §7, §8 (PCI), §11, §12 ("Cartão — TEF"; "a conciliação cobre o TEF reportado"), §12.1 (D8), §12.2 ("Recebimento integrado na conta (M7 E15)", "Reembolso integrado na conta (M7 E17)"). `docs/payments/provider-port-matrix.md`. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (regras de cartão do manual), `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Docker, observabilidade e CI` (logs, ECS no `prod`), `ZenyHotelManager - Arquitetura e estrutura de módulos` (API pública na raiz do pacote) e as capturas pendentes do M7. Código-modelo: `shared` (raiz: `ExtensibleEnum`; `shared/web/ApiExceptionHandler` `validationProblem` e `FieldViolations`; `shared/infrastructure/scheduling/ShedLockLogFilterInstaller.kt` e o teste `ShedLockLogFilterStructuredOutputTest`); `payments` (`PaymentIntentService`, `PaymentProviders`, `ManualPaymentProvider`, `PaymentPixCharges`, `PixChargeChecks` e a expiração de intenção, `domain/PaymentIntent.kt`, `ConfirmationDiscrepancy`, a migração `V2026_11_21_1000` com `payment_intent_provider_reference_uk`); `billing` (`ReceiptRequestService`, `ReceiptRequestCharges`, `domain/ReceiptRequest.kt`, `domain/Payment.kt` `PaymentReferences`, `PaymentService.refund`, `RefundRequestService`).

**Architecture:** a guarda de PAN da E21 (`CardNumbers`, `@NoCardNumber`) vale para os DTOs e tipos desta etapa; o cartão TEF no `payments` (provedor `TEF` próprio, não integrado, H14 b); o `billing` o recebe pelo pedido de recebimento neutro da E15. Nenhuma aresta nova.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (log estruturado ECS no `prod`), Jakarta Validation, Logback, Hibernate 7.4, Flyway 12, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** PAN e CVV nunca entram (RNF-10): a guarda da E21 nos DTOs novos e a defesa no domínio do `CardReport` (Tasks 1 e 3).
- **parsing de entrada externa não confiável:** o reporte do cliente TEF (NSU, autorização, bandeira, 4 últimos, terminal, adquirente, resultado, código de recusa) e o corpo do `card-result` (Tasks 1 e 3).
- **cálculo de valor monetário:** valor reportado contra o da intenção; reembolso manual de recebimento integrado contra os pedidos em andamento (Tasks 2 e 3).
- **concorrência:** dois reportes simultâneos do mesmo NSU + terminal (na mesma intenção e em intenções diferentes); reporte × expiração da intenção TEF (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.card_transaction` (*append-only*); `confirmation_discrepancy` (*append-only*, com linhas) ganha tipo e colunas de cartão; `CHECK` de `method` do `billing.receipt_request` alargado (Tasks 1, 2 e 3).
- **autenticação ou autorização:** quem reporta o resultado TEF (`billing.payments.receive`) e o reembolso manual que muda de regra (Task 3).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só bandeira, 4 últimos, NSU, autorização, terminal e adquirente. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração.
- Coerência com o M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$` — a guarda não afrouxa essas regras.
- RN-03: transação de cartão, pagamento e divergência nunca editados nem apagados; correção é linha nova.
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key`; o reporte TEF aprovado é idempotente por `(terminal_id, nsu, kind = SALE)` normalizados (maiúsculas, sem espaços nas pontas).
- Contrato TEF de duas fases (H14 a), escrito no OpenAPI e na §12.2: o contrato **por `code`** da D4, exaustivo (o cliente decide confirmar, desfazer ou repetir pelo `outcome` e pelo `code`, nunca só pelo status HTTP).
- `payments` não chama `billing`; o `billing` registra o pagamento pelo `PaymentSucceeded`, no turno da H4.
- Nenhum texto livre do cliente ou do provedor em log, trilha, evento ou tabela *append-only*; o código de recusa do TEF é normalizado (`^[0-9A-Z]{1,6}$`) e a falha da intenção é o código estável `TEF_DECLINED`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem NSU nem autorização (só se existem).
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Migrações nas pastas `payments` e `billing`, versões posteriores a `V2026_11_26_1100`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Intenção TEF vencida:** expira pelo job sem consulta; o reporte aprovado que chega depois vira `DISCREPANCY`. Task 2.
2. **Contrato por `code`:** `CARD_REPORT_CONFLICT` nunca manda desfazer; `CONCURRENT_UPDATE` repete. Task 3.
3. **Reporte TEF repetido, concorrente, tardio ou contraditório:** mesmo NSU + terminal duas vezes (sequencial e simultâneo, inclusive em duas intenções) → um pagamento e, na outra intenção, `409`; mesmo NSU em dois terminais → dois pagamentos; aprovado com a intenção já `EXPIRED`/`FAILED`/`SUCCEEDED` → `DISCREPANCY` registrada, sem segundo pagamento. Tasks 1 e 2.
4. **Valor reportado diferente do da intenção:** `422 CARD_AMOUNT_MISMATCH`, nada gravado. Task 1.
5. **Reembolso manual de recebimento integrado:** Pix integrado sem pedido em andamento → `422` apontando para `/refund-requests`; cartão TEF (o provedor não devolve) → passa; provedor desligado → passa; com pedido integrado em andamento → `422`. Task 3.

## Decisões do plano

- **D1 — guarda de PAN:** da E21 (H15). Todo DTO de request novo desta etapa leva `@NoCardNumber` (o teste de arquitetura da E21 acusa); `CardReport` chama `CardNumbers.looksLikeCardNumber` no `init` (defesa no domínio).
- **D2 — transação de cartão** (`payments.card_transaction`, *append-only*, `REVOKE UPDATE, DELETE, TRUNCATE`, em `AppendOnlyTables`): `id`; `intent_id` (FK); `mode` (`TEF`; a E18 acrescenta `SMART_POS`); `kind` (`SALE`; a E19 acrescenta os dela); `source` (`CLIENT_REPORT`; a E18 acrescenta a do provedor; a verificação é derivada pela E05, não coluna); `terminal_id` (`^[A-Za-z0-9_-]{1,32}$`); `acquirer` (anulável, `^[A-Z0-9_]{1,30}$`, H14 b); `nsu` (anulável só em `DECLINED`); `authorization_code`, `brand`, `last4` (anuláveis); `amount`; `result` (`APPROVED`, `DECLINED`); `outcome` (`RECORDED`, `DISCREPANCY`, `DECLINED`: o que o reporte fez; o `billing` registra o pagamento pela transação `RECORDED`, a única por intenção, por índice único parcial); `decline_code` (só em `DECLINED`, `^[0-9A-Z]{1,6}$`); `reported_by` (anulável: sistema na E18); `reported_at`. Índice único `(terminal_id, nsu, kind) WHERE nsu IS NOT NULL`. Uma intenção pode ter várias transações (SPEC §8.2.8): `cardTransactions(intentId): List`.
- **D3 — provedor TEF e reporte** (`payments`):
  - `PaymentProviderCode.TEF`, **não integrado** (como o `MANUAL`: sem linha de configuração nem credencial), ligado por `zeny.payments.tef.enabled` (padrão `false`; `true` no `local` e nos testes) e com a validade `zeny.payments.tef.intent-validity` (`PT15M`); um `TefPaymentProvider` que só deixa a intenção `PENDING` com `expiresAt`; a expiração pela validade é um job próprio `payments-tef-expiry` (ShedLock, `zeny.payments.tef.expiry.interval` `PT1M`, `batch-size` 50), que expira por `PaymentIntentService.expire` com a variante nova `ExpiryProof.ValidityPassed` (sem provedor a consultar: o TEF não tem), isolado por intenção, e entra na ARCHITECTURE §13. Uma intenção `PENDING` criada antes de o TEF ser desligado segue aceitando o reporte até vencer (RF-PAG-06: o que foi criado segue pelo provedor dele).
  - `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView` (finalidade, destino, valor, `mode = TEF`, validade opcional de 1 a 60 min); TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`.
  - `PaymentsApi.reportCardResult(intentId, report: CardReport): CardReportOutcome` (`@Transactional`, `@Audited payments.card.report`): `CardReport` confere formatos e chama `CardNumbers.looksLikeCardNumber` em cada texto no `init` (defesa no domínio); trava a intenção; normaliza NSU, autorização, bandeira; com `(terminal, nsu)` já gravado: mesma intenção e mesmos dados → o mesmo resultado (idempotente), dados diferentes ou outra intenção → `409 CARD_REPORT_CONFLICT` (o `23505` da corrida também vira esse `409`); valor diferente do da intenção → `422 CARD_AMOUNT_MISMATCH`, nada gravado; aprovado numa intenção `PENDING` → transação, intenção `SUCCEEDED` com **`providerReference` nulo** (o NSU só na `card_transaction`, por causa do `payment_intent_provider_reference_uk`), `PaymentSucceeded` pelo outbox, `outcome = RECORDED`; aprovado numa intenção já final (`EXPIRED`, `FAILED`, `SUCCEEDED` por outro NSU) → transação gravada, divergência `CARD_APPROVED_AFTER_FINAL` em `confirmation_discrepancy` (coluna nova `card_transaction_id`; `observed_end_to_end_id` passa a anulável só nesse tipo, por `CHECK`; deduplicada por transação; quem lê `observedEndToEndId` hoje, `PaymentConfirmations` e `PixChargeChecks`, passa a tratá-lo como anulável), nenhum evento, `outcome = DISCREPANCY`; recusado numa intenção `PENDING` → transação `DECLINED`, intenção `FAILED` com `TEF_DECLINED` e o evento de falha, `outcome = DECLINED` (nova tentativa = novo pedido); recusado repetido ou com a intenção já final → `DECLINED` sem linha nova nem mudança.
  - `PaymentsApi.cardTransactions(intentId): List<CardTransactionView>` para o `billing`.
  - A confirmação de cartão não passa pelo `ProviderObservations` do Pix (evita o falso `DIFFERENT_END_TO_END_ID` da nota da E01).
  - *Alternativas descartadas (H14):* aceitar sempre o aprovado; recusar e deixar à E05; o código do adquirente com `mode = TEF`.
- **D4 — no `billing`:**
  - O pedido de recebimento (E15) aceita `CREDIT_CARD` e `DEBIT_CARD` (`CHECK` de `method` alargado) com o subobjeto `card: { mode: TEF }` e `expiresInMinutes` de 1 a 60 (padrão a validade do TEF), sobre `PaymentsApi.startCardIntent`; o controller não chama o envio da cobrança Pix para o cartão.
  - `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result` (`billing.payments.receive`, `Idempotency-Key`, corpo `terminalId`, `acquirer?`, `nsu?`, `authorizationCode?`, `brand?`, `last4?`, `amount`, `approved`, `declineCode?`; todos `@NoCardNumber`) chama `reportCardResult` e devolve o `outcome`. O contrato de duas fases vai no OpenAPI **por `code`, exaustivo** (detalhamento da H14 a): `RECORDED` → confirmar no TEF; `DISCREPANCY` → desfazer se ainda puder (a divergência fica para a conciliação); `DECLINED` → nada a confirmar; `422 CARD_AMOUNT_MISMATCH` e os `400` (`VALIDATION_FAILED`, `CARD_NUMBER_NOT_ACCEPTED`) → desfazer; `409 CARD_REPORT_CONFLICT` → **não desfazer**, repetir o reporte original ou escalar (o par já está gravado); `409 CONCURRENT_UPDATE`, `5xx` e timeout → repetir o mesmo reporte; `403`/`404` → desfazer (o reporte não pertence a esta conta ou operador); `409 RECEIPT_REQUEST_NOT_CARD`/`RECEIPT_REQUEST_NOT_AWAITING` (pedido que não é de cartão ou já saiu de `AWAITING_PAYMENT`) → não confirmar e escalar; código desconhecido → não confirmar, repetir o mesmo reporte ou escalar. O `card-result` não depende da conta nem do turno (a regra H4 leva a "a alocar"): conta encerrada ou turno fechado não recusam o reporte. Cascata de validação: o subobjeto `card` do pedido entra no `FIELDS` do `StrictReceiptRequestBody` com `@Valid`, e o corpo do `card-result` tem `@Valid` e `@NoCardNumber` em todo texto (o teste de arquitetura da E21 acusa a falta). Qualquer um com `billing.payments.receive` reporta (custo aceito: o reporte não é amarrado a quem pediu; a trilha registra quem reportou).
  - O `PaymentSucceededListener` registra o pagamento pela regra H4 com as referências da transação aprovada (`ReceiptRequest.draft()` passa a levar NSU, autorização, bandeira e 4 últimos lidos de `cardTransactions`).
  - A leitura do pedido e do pagamento expõe `card: { mode, terminalId, acquirer, verification }` com `verification = UNVERIFIED` (`x-extensible-enum`, derivada: reportado pelo cliente e ainda não conciliado).
- **D5 — reembolso manual de recebimento integrado (H14 c):** `PaymentService.refund` de um recebimento cuja intenção não é `MANUAL`: só passa se o `payments` provar que não devolve por ele — `PaymentsApi.refundSupport(intentId): RefundSupport` (`SUPPORTED`, `NOT_SUPPORTED`, `PROVIDER_NOT_CONFIGURED`), nova, sem gravar nada — e sem pedido integrado `AWAITING_REFUND`/`UNALLOCATED` do mesmo recebimento; senão `422 REFUND_REQUIRES_PROVIDER` (aponta para `/refund-requests`). A conferência entra **antes do reembolsável** (a recusa pela forma vem antes do limite e da aprovação), depois de achar o original; a falta de pedido em andamento usa `RefundRequestStore.pendingAmountOf` (zero). O cartão TEF sai `NOT_SUPPORTED` até a E19. Testes da E17 que mudam de propósito: `RefundRequestsApiTest` (~231, do desenvolvedor: o manual de Pix integrado com pedido em andamento passa a `422`), troca do desenvolvedor da Task 3; `RefundRequestAttackTest` (~158, do testador: o manual sob limite finito passa a `422`) e o `'CASH'` do `ReceiptRequestMigrationAttackTest` (nota da E15: trocar por uma forma ainda recusada pelo `CHECK` alargado, para o teste seguir isolando o trigger), trocas de um testador despachado antes da Task 3.
- **D6 — documentação:** ARCHITECTURE §12.2, subseção nova "Cartão TEF (M7 E03)" (D2 a D5, o contrato de duas fases, alternativas e custos aceitos); a §12.2 da E17 passa a citar a regra D5; corrigir "na E03, o pedido ao terminal" para E18; `docs/payments/provider-port-matrix.md` (linha do TEF e a nota da variante de `Paid`); SPEC §8.3 se o evento de falha mudar.

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus). Obrigatória: a etapa muda o contrato público (`card-result`, subobjeto `card`, códigos novos, regra do `/refund` manual) e a persistência (`payments.card_transaction`, tipo novo em `confirmation_discrepancy`).
- **Rodada 0:** bloqueado, 11 Importantes, dois deles de system design levados ao usuário e decididos por ele (H14: contrato TEF de duas fases com divergência; provedor `TEF` próprio com o adquirente gravado; e, junto, o reembolso manual de recebimento integrado só quando o provedor não devolve). Os demais (regra do PAN, abrangência, precedência do erro, API pública do `shared`, máscara no ECS, `providerReference` contra o índice único, cifragem, teto da Task 3, dependência sem uso) corrigidos, com a tokenização para a E20 (H14 d).
- **Rodada 1:** bloqueado por 3 Importantes novos (job de expiração inexistente e Task 2 subcontada; contrato por status HTTP contra a §7; regra do reembolso manual quebrando testes da E17 e sem ordem). Recontada, a etapa passou de 3 fatias: a guarda de PAN saiu para a E21 (H15), já concluída; a E03 ficou só com o TEF.
- **Rodada 2:** aprovado com notas; 5 Menores incorporados (Global Constraints apontam para o contrato por `code` da D4; códigos restantes do `card-result` e o código desconhecido; cascata de validação do `card`; a troca do `'CASH'` de volta ao testador; referências textuais).
- **Notas:** sem ADRs. Não verificado pelo revisor: a semântica de confirmar e desfazer do SiTef e do PayGo (E10).

---

### Task 1: Cartão TEF no `payments`: intenção, reporte aprovado e recusado, idempotência

**Objetivo:** implementar D2 e o núcleo da D3 (início, reporte `RECORDED`/`DECLINED`, idempotência e conflitos, leitura).

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1000__create_card_transactions.sql`;
- novos `payments/domain/CardTransaction.kt` (com `CardReport`), `payments/application/CardPayments.kt`, `payments/infrastructure/CardTransactionPersistence.kt`, `payments/infrastructure/TefPaymentProvider.kt`;
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`, `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.tef.enabled`, `intent-validity`), a lista `AppendOnlyTables`;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração.

**Depende de:** nenhuma (usa `CardNumbers` da E21, já integrada na branch).

**Interfaces:**
- Consome: `PaymentIntentStore`, a trava da intenção, o outbox (`PaymentSucceeded`, `PaymentFailed`), `CardNumbers`.
- Produz: `PaymentProviderCode.TEF`; `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView`, `reportCardResult(intentId: PaymentIntentId, report: CardReport): CardReportOutcome`, `cardTransactions(intentId: PaymentIntentId): List<CardTransactionView>`; `CardTransactionView(id, intentId, mode, kind, source, terminalId, acquirer, nsu, authorizationCode, brand, last4, amount, result, outcome, declineCode, reportedAt)`; códigos `PAYMENT_TEF_NOT_ENABLED`, `CARD_AMOUNT_MISMATCH`, `CARD_REPORT_CONFLICT`; `CardPayments` com o ponto de extensão para o `DISCREPANCY` (Task 2).

**Critérios de aceite:**
- `startCardIntent` cria intenção `PENDING` do `TEF` com `expiresAt`; TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`. Teste: `CardPaymentsTest` (`@IntegrationTest`).
- Aprovado → `RECORDED`, intenção `SUCCEEDED` com `providerReference` nulo, uma transação `CLIENT_REPORT`, um `PaymentSucceeded`, trilha `payments.card.report` sem NSU nem autorização; recusado → `DECLINED`, intenção `FAILED` com `TEF_DECLINED`; recusado repetido → `DECLINED` sem linha nova. Teste no `CardPaymentsTest`.
- Idempotência e conflitos: mesmo NSU + terminal repetido → o mesmo resultado, sem segundo evento; simultâneo na mesma intenção e em duas intenções (barreira) → um evento e, na outra, `409 CARD_REPORT_CONFLICT`, nenhum `500`; mesmo NSU em dois terminais → duas transações; valor diferente → `422 CARD_AMOUNT_MISMATCH`, nada gravado; `CardReport` com PAN → recusado no domínio (Review Focus 3 e 4). Testes no `CardPaymentsTest` e `CardReportConcurrencyTest`.
- Migração: *append-only*, índices únicos parciais (`(terminal_id, nsu, kind)` e um `RECORDED` por intenção), `CHECK`s de formato e de coerência; nenhuma coluna `pan`/`card_number`/`cvv` em migração (inspeção do texto dos `.sql`). Teste: `CardTransactionMigrationTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Expiração do TEF, aprovado tardio como divergência e `refundSupport`

**Objetivo:** completar a D3 (expiração pela validade, `DISCREPANCY`) e a parte do `payments` da D5 (`refundSupport`).

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1100__add_card_discrepancies.sql` (tipo `CARD_APPROVED_AFTER_FINAL`, `card_transaction_id`, `observed_end_to_end_id` anulável só nele);
- `payments/application/CardPayments.kt` (o `DISCREPANCY`), novo `payments/infrastructure/TefExpiryJob.kt`, `payments/application/PaymentIntentService.kt` (`ExpiryProof.ValidityPassed`), `payments/domain/ConfirmationDiscrepancy.kt`, `payments/infrastructure/PaymentsPersistence.kt`, `payments/application/PaymentConfirmations.kt` e `PixChargeChecks.kt` (`observedEndToEndId` anulável), `payments/PaymentsApi.kt` e `payments/application/PaymentRefundOrders.kt` (`refundSupport`), `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.tef.expiry.*`);
- `docs/ARCHITECTURE.md` §13 (job novo);
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o documento.

**Depende de:** Task 1 (`CardPayments`, `card_transaction`, `TefPaymentProvider`).

**Interfaces:**
- Consome: `CardPayments`, `PaymentIntentService.expire`, `confirmation_discrepancy`.
- Produz: `ExpiryProof.ValidityPassed`; `TefExpiryJob.run()` com `LOCK_NAME = "payments-tef-expiry"`; `PaymentsApi.refundSupport(intentId: PaymentIntentId): RefundSupport` (`SUPPORTED`, `NOT_SUPPORTED`, `PROVIDER_NOT_CONFIGURED`).

**Critérios de aceite:**
- A intenção TEF vencida expira pelo job, sem consulta; a que não venceu segue `PENDING`; uma exceção numa não para as outras. Teste: `TefExpiryJobTest` (relógio controlado).
- Aprovado com a intenção já `EXPIRED`, `FAILED` ou `SUCCEEDED` por outro NSU → `DISCREPANCY`, transação e divergência `CARD_APPROVED_AFTER_FINAL` gravadas uma vez, nenhum evento; repetido → a mesma, sem outra linha (Review Focus 3). Teste: `CardDiscrepancyTest`.
- Migração sobre linhas existentes de `confirmation_discrepancy`: o tipo novo exige `card_transaction_id` e aceita `endToEndId` nulo; os antigos seguem como eram; a tabela segue *append-only*; as listas de tipos em Kotlin e SQL amarradas. Teste no `CardDiscrepancyTest` ou num teste de migração novo.
- `refundSupport`: Pix com conexão → `SUPPORTED`; Pix com o provedor desligado → `PROVIDER_NOT_CONFIGURED`; TEF e `MANUAL` → `NOT_SUPPORTED`. Teste: `RefundSupportTest`.
- ARCHITECTURE: `grep -n "payments-tef-expiry" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia: os mesmos comandos da Task 1.

### Task 3: TEF na conta e reembolso manual de recebimento integrado

**Objetivo:** implementar D4, a parte do `billing` da D5 e a D6.

**Áreas tocadas:**
- migração nova `billing/V2026_11_27_1200__allow_card_receipt_requests.sql`;
- `billing/application/ReceiptRequestService.kt` (forma de cartão, `reportCardResult`, referências na confirmação pela transação `RECORDED`), `billing/domain/ReceiptRequest.kt` (`draft()` com as referências), `billing/application/ReceiptRequestCharges.kt` (não envia cobrança Pix para cartão), `billing/web/ReceiptRequestsController.kt` e `ReceiptRequestDtos.kt` (subobjeto `card`, `card-result`, o contrato por `code`), `billing/web/PaymentDtos.kt` e `billing/application/PaymentService.kt` (`card` na leitura; a regra D5 antes do reembolsável), `billing/BillingErrorCodes.kt` (`REFUND_REQUIRES_PROVIDER`), `billing/Payments.kt` (espelhos `CardVerification`, `CardMode`, `CardReportOutcome`);
- `docs/ARCHITECTURE.md` §12.2, `docs/payments/provider-port-matrix.md`; `api/openapi.yaml` (regenerado);
- testes (inclusive a troca do `RefundRequestsApiTest` ~231, D5).

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração, o contrato e os documentos.

**Depende de:** Task 1 (`startCardIntent`, `reportCardResult`, `cardTransactions`) e Task 2 (`refundSupport`, `DISCREPANCY`).

**Interfaces:**
- Consome: a `PaymentsApi` de cartão das Tasks 1 e 2; o pedido de recebimento da E15; o `RefundRequestStore.pendingAmountOf` da E17.
- Produz: `POST /folios/{folioId}/receipt-requests` com `method` `CREDIT_CARD`/`DEBIT_CARD` e `card`; `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result`; o código `REFUND_REQUIRES_PROVIDER`.

**Critérios de aceite:**
- TEF na conta: o pedido por cartão cria a intenção TEF (sem envio de cobrança); o `card-result` aprovado devolve `outcome = RECORDED` e registra exatamente um pagamento na conta pela regra H4, com NSU, autorização, bandeira e 4 últimos; repetido não gera segundo pagamento; o pagamento e o pedido mostram `card.verification = UNVERIFIED`; recusado → `DECLINED`, nenhum pagamento; aprovado depois da validade → `DISCREPANCY`, nenhum pagamento; `409 CONCURRENT_UPDATE` no `card-result` é retentável. Teste: `CardReceiptRequestTest` (`@IntegrationTest`).
- Reembolso manual (Review Focus 5): Pix integrado sem pedido em andamento → `422 REFUND_REQUIRES_PROVIDER`; provedor desligado → passa; cartão TEF → passa; com pedido em andamento → `422`; `MANUAL` → como hoje. Teste: `IntegratedManualRefundTest`; `PaymentsApiTest` verde; `RefundRequestsApiTest` verde com a troca da D5; `RefundRequestAttackTest` verde com a troca do testador.
- Contrato: as descrições do `card-result` trazem as instruções por `code` (`grep -n "CARD_REPORT_CONFLICT" api/openapi.yaml` devolve linhas).
- ARCHITECTURE escrita (D6): `grep -n "Cartão TEF (M7 E03)" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E18:** `mode = SMART_POS` e a `source` do provedor na `card_transaction`; a confirmação pela consulta ao terminal; os primeiros dígitos da resposta do adquirente nunca são gravados.
- **E19:** `kind` cresce (o índice único já inclui o `kind`); o estorno de cartão faz o `refundSupport` do TEF/Smart POS virar `SUPPORTED`.
- **E05:** conciliar o `UNVERIFIED` pela fonte de transações do `acquirer` gravado (H14 b); as divergências `CARD_APPROVED_AFTER_FINAL`; o pedido `AWAITING_PAYMENT` de cartão cuja intenção expirou.
- **E20:** a tokenização (H14 d), com a §8.3 e a rotação de chaves.
- **E21:** a guarda de PAN (H15), da qual esta etapa depende.
