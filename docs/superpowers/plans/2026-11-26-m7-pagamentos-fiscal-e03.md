# E03 do M7 — Cartão TEF, guarda de PAN e tokenização: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** receber cartão integrado no modo TEF (o servidor cria a intenção de cartão, o cliente executa o TEF e reporta o resultado, idempotente por NSU + terminal, com o pagamento "não verificado" até a conciliação), recusar e mascarar qualquer sequência que pareça número de cartão nos DTOs de pagamento e no log, e guardar o token de cartão para garantia sem PAN.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E03", H4, H13, "Restrições e invariantes" e os handoffs da E01 (porta por capacidades, variante de `Paid` com NSU e terminal), da E14 (pedidos ao provedor), da E15 (pedido de recebimento neutro, regra do turno, "a alocar") e da E17. SPEC §5.11 (RF-PAG-02, RF-PAG-04, RF-PAG-05), §8.2.8 (`CardTransaction`, `CardToken`), §8.3, RNF-10 (PCI-DSS), RN-03. ARCHITECTURE §3.1, §7, §8 (PCI), §11, §12 (tabela de integrações: "Cartão — TEF"; "a conciliação cobre o TEF reportado"), §12.1, §12.2 ("Recebimento integrado na conta (M7 E15)"). `docs/payments/provider-port-matrix.md`. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (regras de cartão do pagamento manual: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos, bandeira e 4 últimos), `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Segurança, autenticação e autorização`, `ZenyHotelManager - Docker, observabilidade e CI` (logs), as capturas pendentes `… m7-pagamentos-fiscal E01`, `E14`, `E15`, `E16`, `E17`. Código-modelo: `payments/application/PaymentIntentService.kt` e `PaymentProviders.kt` (porta, `ManualPaymentProvider`), `payments/application/PaymentPixCharges.kt`, `payments/domain/PaymentIntent.kt`, `payments/PaymentsApi.kt`, `PaymentsEvents.kt`; `billing/application/ReceiptRequestService.kt` (pedido neutro, `confirm` pela regra H4), `billing/domain/Payment.kt` (`PaymentReferences`), `billing/web/ReceiptRequestDtos.kt` (`StrictReceiptRequestBody`); `shared/infrastructure/scheduling/ShedLockLogFilterInstaller.kt` (instalação programática de filtro no Logback).

**Architecture:** o `payments` ganha o cartão reportado pelo cliente; o `billing` o recebe pelo pedido de recebimento neutro da E15; a guarda de PAN vive no `shared` (validação e máscara de log). Nenhuma aresta nova (a tokenização guarda o dono opaco, como `PaymentTarget`).

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Jakarta Validation, Logback, Hibernate 7.4, Flyway 12, Testcontainers.

**Riscos:**
- **dado pessoal ou segredo:** número de cartão (PAN) e CVV nunca entram (RNF-10): recusa nos DTOs e máscara no log; titular do token é nome de pessoa (Tasks 1 e 3).
- **parsing de entrada externa não confiável:** o reporte do cliente TEF (NSU, autorização, bandeira, 4 últimos, terminal, resultado) e o corpo da tokenização (Tasks 1, 2 e 3).
- **cálculo de valor monetário:** valor reportado contra o da intenção (Task 2).
- **concorrência:** dois reportes simultâneos do mesmo NSU + terminal; reporte × expiração/abandono da intenção (Task 2).
- **migração ou escrita destrutiva de dados:** tabelas novas `payments.card_transaction` e `payments.card_token`; `CHECK` de `method` do `billing.receipt_request` alargado (Tasks 1, 2 e 3).
- **autenticação ou autorização:** quem reporta o resultado e quem registra token (permissões existentes de recebimento; leitura do token) (Tasks 1 e 3).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só token, bandeira, 4 últimos, NSU, autorização e terminal. Nenhuma coluna `pan`, `card_number` ou `cvv` em migração.
- Guarda de PAN: sequência de 13 a 19 dígitos (com ou sem espaços ou hífens entre grupos) que passe no Luhn, em qualquer campo de texto de um DTO de pagamento → `400 CARD_NUMBER_NOT_ACCEPTED`, sem gravar nada e sem ecoar o valor no problema; no log, a mesma sequência sai mascarada (só os 4 últimos).
- Coerência com o M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$` — a guarda não afrouxa essas regras.
- RN-03: transação de cartão e pagamento nunca editados nem apagados; correção é linha nova.
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key`; o reporte TEF é idempotente por NSU + terminal (o mesmo par com o mesmo resultado devolve o mesmo, sem segundo pagamento; o mesmo par com dados diferentes → `409`).
- Toda chamada a provedor fora de transação; o TEF não chama provedor (o cliente executa).
- `payments` não chama `billing`; o `billing` registra o pagamento pelo `PaymentSucceeded`, no turno da H4.
- Nenhum texto livre do provedor ou do cliente em log, trilha, evento ou tabela append-only; o motivo da recusa TEF é código estável `[A-Z][A-Z0-9_]{0,39}`.
- Auditoria: escrita `@Transactional` pública com `@Audited`; retrato sem NSU, autorização, titular nem token (só se existem).
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Migrações nas pastas `payments` e `billing`, versões posteriores a `V2026_11_26_1100`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN escondido em campo que não é de cartão:** motivo, referência, nome do titular, `externalReference` com 16 dígitos válidos no Luhn → `400`, nada gravado, nada no log; 16 dígitos que falham no Luhn (um código de reserva) passam. Task 1.
2. **Reporte TEF repetido, concorrente ou contraditório:** mesmo NSU + terminal duas vezes (sequencial e simultâneo) → um pagamento; mesmo par com valor ou autorização diferentes → `409`; NSU de outra intenção → `409`. Task 2.
3. **Reporte de recusa e de intenção não pendente:** TEF recusado → intenção `FAILED` com código estável, nenhum pagamento; reporte para intenção já `SUCCEEDED`, `FAILED` ou `EXPIRED` → `409` com `code` estável. Task 2.
4. **Valor reportado diferente do da intenção:** recusado (`422`), nada gravado. Task 2.
5. **Pagamento "não verificado" visível:** a conta e o pagamento mostram que o TEF não foi conferido pelo servidor até a conciliação (E05). Task 3.

## Decisões do plano

- **D1 — guarda de PAN** (`shared`): `CardNumbers.looksLikeCardNumber(text): Boolean` (13–19 dígitos, separadores espaço/hífen entre grupos, Luhn) e `CardNumbers.mask(text): String`; anotação de validação `@NoCardNumber` (Jakarta) aplicada **em todo campo `String` dos DTOs de pagamento** (`billing/web/PaymentDtos.kt`, `ReceiptRequestDtos.kt`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt`, e os DTOs novos desta etapa), com o erro `400 CARD_NUMBER_NOT_ACCEPTED` sem o valor no problema; máscara no log por um `TurboFilter`/conversor instalado programaticamente (molde do `ShedLockLogFilterInstaller`) que reescreve a mensagem formatada. *Alternativa descartada:* só validar campos de cartão (o PAN entra justamente por campo livre).
- **D2 — transação de cartão** (`payments`, tabela `payments.card_transaction`, append-only): `id`, `intent_id` (FK), `mode` (`TEF`; a E18 acrescenta `SMART_POS`), `kind` (`SALE`; a E19 acrescenta `PRE_AUTHORIZATION`, `CAPTURE`, `CANCELLATION`), `terminal_id` (`^[A-Za-z0-9_-]{1,32}$`), `nsu`, `authorization_code`, `brand`, `last4`, `amount`, `result` (`APPROVED`, `DECLINED`), `failure_code` (só em `DECLINED`), `verification` (`UNVERIFIED`; a E05 acrescenta a conferida em linha nova ou tabela própria), `reported_by`, `reported_at`. Índice único `(terminal_id, nsu)`. `REVOKE UPDATE, DELETE, TRUNCATE` e entrada em `AppendOnlyTables`.
- **D3 — provedor TEF:** `PaymentProviderCode.TEF` com um `PaymentProvider` que só deixa a intenção `PENDING` (o cliente executa); `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView` (finalidade, destino, valor, `mode = TEF`) e `PaymentsApi.reportCardResult(intentId, report: CardReport): CardTransactionView` (`@Transactional`, `@Audited payments.card.report`): trava a intenção; idempotência por `(terminal_id, nsu)`; aprovado → intenção `SUCCEEDED` com `providerReference = nsu` e `PaymentSucceeded` pelo outbox; recusado → `FAILED` com o código estável e `PaymentFailed`; `PaymentsApi.cardTransaction(intentId): CardTransactionView?` para o `billing` ler bandeira, 4 últimos, NSU, autorização e `verification`. Erros: `422 CARD_AMOUNT_MISMATCH`, `409 CARD_REPORT_CONFLICT` (mesmo par com dados diferentes ou de outra intenção), `409 PAYMENT_INTENT_NOT_PENDING`. A confirmação de cartão não passa por `ProviderObservations` do Pix (evita o falso `DIFFERENT_END_TO_END_ID` da nota da E01).
- **D4 — no `billing`:** o pedido de recebimento (E15) aceita `CREDIT_CARD` e `DEBIT_CARD` (`CHECK` de `method` alargado), com o subobjeto `card: { mode: TEF, terminalId }`, sobre `PaymentsApi.startCardIntent`; `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result` (`billing.payments.receive`, `Idempotency-Key`, corpo `terminalId`, `nsu`, `authorizationCode`, `brand`, `last4`, `amount`, `approved`, `declineCode?`) chama `reportCardResult`; o `PaymentSucceededListener` registra o pagamento pela regra H4 com as referências de cartão lidas da `PaymentsApi.cardTransaction`; a leitura do pedido e do pagamento expõe `card.verification` (`UNVERIFIED`, `x-extensible-enum`). O `'CASH'` do `ReceiptRequestMigrationAttackTest` (nota da E15) segue recusado pelo `CHECK` alargado; a troca por uma forma permitida, para o teste isolar o trigger, é do testador de etapa (o teste é dele).
- **D5 — token de cartão** (`payments`, tabela `payments.card_token`): `id`, `provider` (o código do provedor emissor), `provider_token` (opaco, `^[A-Za-z0-9_-]{8,128}$`, cifrado em campo, ARCHITECTURE §8.3), `brand`, `last4`, `holder_name` (cifrado em campo, dado pessoal), `expiry` (`MM/YY`), `owner_type` e `owner_id` (opacos, como `PaymentTarget`; hoje `reservations.reservation`), `registered_by`, `registered_at`. `PaymentsApi.registerCardToken(...)`, `cardTokensOf(owner)`; `POST /api/v1/card-tokens` e `GET /api/v1/card-tokens?ownerType=&ownerId=` em `payments/web` com permissões novas `payments.card-tokens.register` e `payments.card-tokens.read` (nos modelos de role de recepção e gerência). A resposta mostra bandeira, 4 últimos, titular mascarado e validade; nunca o token do provedor. *Alternativa descartada:* endpoint no `reservations` com a aresta nova `reservations → payments` (fica para a E04 ou o M8 ligar a garantia da reserva ao token, quando houver cobrança sobre o token).
- **D6 — documentação:** ARCHITECTURE §12.2, subseção nova "Cartão TEF, guarda de PAN e tokenização (M7 E03)" (D1 a D5, alternativas e custos aceitos: o TEF reportado é "não verificado" até a E05; o token não é validado contra a reserva nesta etapa); `docs/payments/provider-port-matrix.md` (linha do TEF); SPEC §8.3 se o evento de recusa de cartão for novo.

## Revisão de arquitetura

(a preencher pelo orquestrador depois do `revisor-arquitetura`)

---

### Task 1: Guarda de PAN nos DTOs de pagamento e no log

**Objetivo:** implementar D1.

**Áreas tocadas:**
- novos `shared/CardNumbers.kt` (`looksLikeCardNumber`, `mask`), `shared/web/NoCardNumber.kt` (anotação e validador) e `shared/infrastructure/logging/CardNumberLogMaskInstaller.kt` (máscara no Logback);
- `shared` (o tratamento de erro do `400 CARD_NUMBER_NOT_ACCEPTED`, sem o valor, onde o `ApiExceptionHandler` monta os erros de validação);
- `billing/web/PaymentDtos.kt`, `ReceiptRequestDtos.kt`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt` (anotação nos campos `String`);
- `api/openapi.yaml` (regenerado, se a anotação publicar algo);
- testes.

**Tamanho:** ~50 min; 8 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces:**
- Produz: `CardNumbers.looksLikeCardNumber(text: String): Boolean`, `CardNumbers.mask(text: String): String`, `@NoCardNumber`, o código `CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- `CardNumbers`: números de teste de bandeiras conhecidas (13, 15, 16 e 19 dígitos, com espaços e hífens) → verdadeiro; 16 dígitos que falham no Luhn, 12 dígitos, 20 dígitos → falso; `mask` deixa só os 4 últimos. Teste: `CardNumbersTest` (unitário).
- `POST` de recebimento manual, pedido de recebimento, pedido de reembolso e pré-autorização manual com PAN válido no motivo, na referência ou no NSU → `400 CARD_NUMBER_NOT_ACCEPTED`, sem o valor no problema, nada gravado (Review Focus 1). Teste: `CardNumberGuardApiTest` (`@IntegrationTest`).
- Uma linha de log com PAN válido sai com só os 4 últimos (captura de saída). Teste: `CardNumberLogMaskTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

### Task 2: Transação de cartão TEF no `payments`: intenção, reporte idempotente e eventos

**Objetivo:** implementar D2 e D3.

**Áreas tocadas:**
- migração nova `payments/V2026_11_27_1000__create_card_transactions.sql`;
- novos `payments/domain/CardTransaction.kt`, `payments/application/CardPayments.kt` (`start`, `report`, leitura), `payments/infrastructure/CardTransactionPersistence.kt`, `payments/infrastructure/TefPaymentProvider.kt`;
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`, `payments/PaymentsEvents.kt` (se a recusa precisar de evento próprio), a lista `AppendOnlyTables`;
- `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o documento.

**Depende de:** Task 1 (`@NoCardNumber` nos tipos de entrada do reporte).

**Interfaces:**
- Consome: `PaymentIntentStore`, a trava da intenção, o outbox (`PaymentSucceeded`, `PaymentFailed`), `@NoCardNumber`.
- Produz: `PaymentProviderCode.TEF`; `PaymentsApi.startCardIntent(request: CardIntentRequest): CardIntentView`, `reportCardResult(intentId: PaymentIntentId, report: CardReport): CardTransactionView`, `cardTransaction(intentId: PaymentIntentId): CardTransactionView?`; `CardReport(terminalId, nsu, authorizationCode?, brand?, last4?, amount, approved, declineCode?)`; `CardTransactionView(id, intentId, mode, kind, terminalId, nsu, authorizationCode, brand, last4, amount, result, failureCode, verification, reportedAt)`; códigos `CARD_AMOUNT_MISMATCH`, `CARD_REPORT_CONFLICT`, `PAYMENT_INTENT_NOT_PENDING`.

**Critérios de aceite:**
- `startCardIntent` cria intenção `PENDING` do provedor `TEF`; `reportCardResult` aprovado → `SUCCEEDED`, uma `card_transaction` `UNVERIFIED`, um `PaymentSucceeded` com `providerReference = nsu`, trilha `payments.card.report` sem NSU nem autorização; recusado → `FAILED` com o código estável e o evento de falha, nenhuma confirmação. Teste: `CardPaymentsTest` (`@IntegrationTest`).
- Mesmo NSU + terminal repetido → o mesmo resultado, sem segundo evento; simultâneo (barreira) → um evento; mesmo par com valor ou autorização diferentes, ou de outra intenção → `409 CARD_REPORT_CONFLICT`; valor diferente do da intenção → `422 CARD_AMOUNT_MISMATCH`; intenção já final → `409 PAYMENT_INTENT_NOT_PENDING` (Review Focus 2, 3 e 4). Teste no `CardPaymentsTest`.
- Migração: append-only (`UPDATE`/`DELETE` recusados), índice único `(terminal_id, nsu)`, `CHECK`s de formato e de coerência `result`/`failure_code`, nenhuma coluna `pan`/`card_number`/`cvv` (busca no texto das migrações). Teste: `CardTransactionMigrationTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 3: TEF na conta e token de cartão para garantia

**Objetivo:** implementar D4, D5 e D6.

**Áreas tocadas:**
- migrações novas `billing/V2026_11_27_1100__allow_card_receipt_requests.sql` e `payments/V2026_11_27_1200__create_card_tokens.sql`;
- `billing/application/ReceiptRequestService.kt` (forma de cartão, `reportCardResult`, referências de cartão na confirmação), `billing/web/ReceiptRequestsController.kt` e `ReceiptRequestDtos.kt` (subobjeto `card`, `card-result`), `billing/application/PaymentService.kt` (a `verification` na leitura do pagamento, se não couber na `PaymentRow`), `billing/Payments.kt` (espelho `CardVerification`);
- novos `payments/domain/CardToken.kt`, `payments/application/CardTokens.kt`, `payments/infrastructure/CardTokenPersistence.kt`, `payments/web/CardTokensController.kt` (com os DTOs); `payments/PaymentsPermissions.kt` e `PaymentsPermissionsConfiguration.kt` (permissões e modelos de role);
- `docs/ARCHITECTURE.md` §12.2; `api/openapi.yaml` (regenerado);
- testes novos (o `ReceiptRequestMigrationAttackTest` é do testador: a troca do `'CASH'` da nota da E15 vai ao testador de etapa, não ao desenvolvedor).

**Tamanho:** ~60 min; 12 arquivos de produção, mais as migrações, o contrato e o documento.

**Depende de:** Task 2 (`startCardIntent`, `reportCardResult`, `cardTransaction`), Task 1 (`@NoCardNumber`).

**Interfaces:**
- Consome: a `PaymentsApi` de cartão da Task 2; o pedido de recebimento da E15; a cifragem de campo do kernel (`shared`).
- Produz: `POST /folios/{folioId}/receipt-requests` com `method` `CREDIT_CARD`/`DEBIT_CARD` e `card`; `POST /folios/{folioId}/receipt-requests/{receiptRequestId}/card-result`; `POST /api/v1/card-tokens`, `GET /api/v1/card-tokens`; `PaymentsApi.registerCardToken`, `cardTokensOf(owner: PaymentTarget)`; permissões `payments.card-tokens.register` e `payments.card-tokens.read`.

**Critérios de aceite:**
- TEF na conta: o pedido de recebimento por cartão cria a intenção TEF; o `card-result` aprovado registra exatamente um pagamento na conta pela regra H4, com NSU, autorização, bandeira e 4 últimos; o reporte repetido com o mesmo NSU + terminal não gera segundo pagamento; o pagamento e o pedido mostram `card.verification = UNVERIFIED` (Review Focus 5); recusado → nenhum pagamento, o pedido mostra a cobrança recusada. Teste: `CardReceiptRequestTest` (`@IntegrationTest`).
- Tokenização grava só token (cifrado), bandeira, 4 últimos, titular (cifrado) e validade; a resposta nunca traz o token do provedor; sem permissão → `403`; corpo com PAN → `400 CARD_NUMBER_NOT_ACCEPTED`; validade fora de `MM/YY` → `400`. Teste: `CardTokensApiTest`.
- Inspeção das migrações sem `pan`, `card_number` nem `cvv`: teste `CardDataMigrationInspectionTest` (lê os `.sql` de `db/migration`).
- ARCHITECTURE escrita (D6): `grep -n "Cartão TEF, guarda de PAN e tokenização (M7 E03)" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E18:** `mode = SMART_POS` na `card_transaction` e no subobjeto `card`; a confirmação pela consulta ao terminal reusa `CardTransactionView`; os primeiros dígitos da resposta do adquirente nunca são gravados.
- **E19:** `kind` cresce com `PRE_AUTHORIZATION`, `CAPTURE` e `CANCELLATION`; a ligação com o `CardPreAuthorization` do `billing`.
- **E05:** a conferência do `UNVERIFIED` contra as transações do adquirente.
- **E04 ou M8:** ligar a garantia por cartão da reserva ao token (`cardTokensOf(owner)`), com a aresta `reservations → payments` se for o caso.
