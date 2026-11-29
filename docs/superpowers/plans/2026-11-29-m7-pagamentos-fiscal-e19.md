# E19 do M7 — Pré-autorização e captura de cartão no TEF — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** pré-autorizar no terminal TEF, capturar total ou parcialmente (liberando a sobra) e liberar sem captura, no `payments`, com o contrato de duas fases do TEF, para a caução da E04 consumir pela `PaymentsApi`.

**Architecture:** a pré-autorização é um agregado próprio do `payments` (`payments.card_authorization`, situação mutável e versionada), com os reportes do terminal como fatos *append-only* (`payments.card_authorization_report`); ela **não é** uma intenção de pagamento e nunca publica `PaymentSucceeded`. A captura é uma intenção TEF comum, ligada à pré-autorização por uma coluna nova e imutável da intenção, reportada pelo caminho do `reportCardResult` da E03 (transação `CAPTURE`): o aprovado confirma o valor capturado (`PaymentSucceeded`) e encerra a pré-autorização com a sobra liberada. Nada muda no `billing`, no `frontdesk`, no `endofday` nem no contrato HTTP: a caução na conta é da E04.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Flyway 12, PostgreSQL 18, Testcontainers 2, Gradle 9.8 (`./gradlew`).

**Spec:** a seção "E19 — Pré-autorização e captura de cartão no TEF" de `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md` (no workspace, `etapa.md`), com a H13, a H14 e a H18 do mesmo roadmap; SPEC §5.11 (RF-PAG-02), §8.2.7 e §8.2.8; ARCHITECTURE §3.1, §7, §8.3, §12 (inclusive §12.2 "Cartão TEF (M7 E03)") e §13.

**Riscos:** cálculo de valor monetário (o capturado e a sobra liberada); concorrência (duas capturas, captura × liberação, reporte × expiração); dado pessoal ou segredo (NSU, autorização e 4 últimos gravados; guarda de PAN no reporte); parsing de entrada externa não confiável (o `CardReport` da pré-autorização, da captura e da liberação); migração (o `CHECK` de `card_transaction`, *append-only* e com linhas, alargado; `payments.check_payment_intent_fixed_columns()` por `CREATE OR REPLACE`; FK nova em `payment_intent`).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; só terminal, adquirente, NSU, autorização, bandeira, 4 últimos dígitos, valor e resultado. Todo reporte passa pelo `CardReport` (guarda de PAN da E21, `400 CARD_NUMBER_NOT_ACCEPTED`). `toString` e retrato da trilha nunca mostram NSU nem autorização.
- Imutabilidade (RN-03): reportes e transações de cartão são *append-only* (trigger que recusa `UPDATE`/`DELETE`, como `payments.card_transaction`); correção é linha nova.
- Grafo de módulos (ARCHITECTURE §3.1): `payments` não chama `billing`, `frontdesk` nem `pos`; nenhuma aresta nova nesta etapa (`ModularityTest` igual).
- Idempotência: o reporte do terminal é idempotente por terminal e NSU normalizados **e pelo tipo** (pré-autorização, liberação, captura); o mesmo reporte devolve o mesmo resultado, sem segunda trilha nem evento; qualquer diferença é `409 CARD_REPORT_CONFLICT`.
- Contrato TEF de duas fases (H14 a): `2xx` = confirmar no terminal; `409`/`422` definitivos = desfazer; o aprovado que chega com o agregado já final vira divergência registrada, nunca some sem rastro.
- Arredondamento: só a função única de `Money`; o capturado e a sobra são subtrações de `Money`, sem arredondar.
- Migrações só aditivas (produção desde 2026-12-03), com versão acima de `V2026_11_29_1100` (a maior da branch e da `main` hoje): `payments/V2026_11_29_1200__create_card_authorizations.sql` (Task 1) e `payments/V2026_11_29_1300__add_card_capture.sql` (Task 2). A versão anterior da `api` continua subindo com elas aplicadas.
- Contrato: `api/openapi.yaml` sem diff (nada de web nesta etapa); `./gradlew checkOpenApi` verde.
- Comandos com limite de tempo e sem laço de espera: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon …`, um Gradle por vez.
- Commits em pt-BR, com o trailer `Soul: desenvolvedor` (ou `Soul: testador`).

## Review Focus

1. Captura aprovada depois de a intenção de captura vencer (o terminal capturou, o servidor não registrou): divergência `CARD_APPROVED_AFTER_FINAL` na intenção, pré-autorização intacta e nova captura possível; o custo fica escrito na §12.2. Teste em `CardCaptureTest`.
2. Duas capturas da mesma pré-autorização ao mesmo tempo: uma só intenção de captura pendente; a outra recebe `409 CARD_CAPTURE_IN_PROGRESS`. Teste em `CardCaptureConcurrencyTest`.
3. Liberação aprovada reportada enquanto uma captura está pendente (ou com a pré-autorização fora de `AUTHORIZED`): o terminal já liberou, então o reporte `RELEASE` fica gravado como `DISCREPANCY` (H14 a: nunca some sem rastro), a pré-autorização não muda e a resposta é `DISCREPANCY`, nunca `409`. Teste em `CardAuthorizationReleaseTest`.
4. Reporte de pré-autorização que chega depois de o job vencê-la: reporte `DISCREPANCY` gravado, pré-autorização continua `EXPIRED`, nenhuma captura possível. Teste em `CardAuthorizationExpiryTest`.
5. Pré-autorização aprovada cuja validade passou: lida como `EXPIRED` sem escrita; captura recusada com `422 CARD_AUTHORIZATION_EXPIRED`; liberação ainda aceita. Testes em `CardCaptureTest` e `CardAuthorizationReleaseTest`.

## Revisão de arquitetura

- **Veredito:** corrigido sem re-revisão (rodada 0 bloqueada por 1 Crítico; correção mecânica aplicada pelo orquestrador). Modelo: `revisor-arquitetura` em `opus` (agente `adf23d47e6d428c5e`), 2026-11-29.
- **Julgamento dos pontos pedidos:** o agregado próprio da pré-autorização e a captura como intenção TEF ligada são sólidos (`PaymentSucceeded` segue significando dinheiro recebido; a captura reaproveita reporte, `payments-tef-expiry` e `CARD_APPROVED_AFTER_FINAL` da E03); a E04 monta início, reporte, leitura, captura e liberação com estas interfaces; o contrato de duas fases estava certo na pré-autorização e na captura e quebrado na liberação (C1).
- **Correções feitas:** C1 (liberação aprovada fora de `AUTHORIZED` ou com captura pendente vira reporte `DISCREPANCY`, nunca `409`; o `409` da liberação fica só para `CARD_REPORT_CONFLICT`); I1 (`Riscos:` com dado pessoal, entrada externa e migração); I2 (critério de documentação com comando; trilha no `CardAuthorizationReportTest`); I3 (`CardTransaction.kt` e `application.yaml` nas áreas; recontagem 11 e 12 arquivos); I4 (alternativas descartadas e a §13 na documentação); I5 (renovação no TEF = pré-autorização nova + liberação da antiga, registrada na §12.2 e na matriz; vai a "Decisões para o usuário"); M1 (`captureIntentId` derivado, sem coluna); M2 (imutabilidade pelo `CREATE OR REPLACE` da função de `V2026_11_21_1000`); M3 (`CAPTURED`/`RELEASED` como `DISCREPANCY`; janela até a rodada do job); M4 (nota da matriz para a E24); M5 (rollback com `CAPTURE` como custo); M7 (teto de 1.000.000,00).
- **Notas que ficam para o handoff:** M6 (uma captura só na pré-autorização integrada × várias na caução manual do `billing`, aviso à E04; a E23 vai precisar de evento para as transições assíncronas, que a E19 não tem).

## Interfaces

Tudo na raiz do `payments` (`PaymentsApi.kt`), implementado pelo `PaymentIntentService` por delegação, como os métodos de cartão da E03.

```kotlin
@JvmInline value class CardAuthorizationId(override val value: UUID) : TypedId  // new() = UuidV7

enum class CardAuthorizationStatus { PENDING, AUTHORIZED, DECLINED, EXPIRED, CAPTURED, RELEASED }

data class CardAuthorizationRequest(
    val purpose: PaymentPurpose,      // opaco, como em CardIntentRequest
    val target: PaymentTarget,        // opaco; é também o destino da captura
    val amount: Money,                // de 0,01 a 1.000.000,00 (o teto da caução do billing)
    val mode: CardMode = CardMode.TEF,
    val expiresIn: Duration? = null,  // janela do reporte, 1 a 60 min; nula = zeny.payments.tef.intent-validity
)

data class CardAuthorizationView(
    val id: CardAuthorizationId,
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,                 // o pré-autorizado
    val mode: CardMode,
    val status: CardAuthorizationStatus, // a situação em "agora" (AUTHORIZED vencida sai EXPIRED)
    val reportExpiresAt: Instant,
    val validUntil: Instant?,          // só depois de AUTHORIZED
    val terminalId: String?, val acquirer: String?, val nsu: String?, val authorizationCode: String?,
    val brand: String?, val last4: String?,   // do reporte aprovado (o cliente precisa do NSU para capturar)
    val capturedAmount: Money,         // zero até CAPTURED
    val releasedAmount: Money,         // a sobra: amount − capturedAmount no CAPTURED; amount no RELEASED; zero antes
    val captureIntentId: PaymentIntentId?, // a última intenção de captura, derivada de payment_intent.card_authorization_id (sem coluna própria)
)  // toString sem NSU nem autorização

interface PaymentsApi {
    fun startCardAuthorization(request: CardAuthorizationRequest): CardAuthorizationView            // Task 1
    fun reportCardAuthorizationResult(authorizationId: CardAuthorizationId, report: CardReport): CardReportOutcome // Task 1
    fun cardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationView?               // Task 1
    fun startCardCapture(authorizationId: CardAuthorizationId, amount: Money, purpose: PaymentPurpose): CardIntentView // Task 2
    fun reportCardAuthorizationRelease(authorizationId: CardAuthorizationId, report: CardReport): CardReportOutcome // Task 2
    // reportCardResult(intentId, report) da E03: na intenção de captura, Task 2
}

enum class CardTransactionKind { SALE, CAPTURE }  // Task 2
```

Códigos novos em `PaymentsErrorCodes` (estáveis): `CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` (422, Task 1), `CARD_AUTHORIZATION_NOT_ACTIVE` (409), `CARD_AUTHORIZATION_EXPIRED` (422), `CARD_CAPTURE_IN_PROGRESS` (409), `CARD_CAPTURE_EXCEEDS_AUTHORIZED` (422) (os quatro na Task 2). Reaproveitados: `PAYMENT_TEF_NOT_ENABLED`, `PAYMENT_INTENT_INVALID`, `CARD_AMOUNT_MISMATCH`, `CARD_REPORT_CONFLICT`, `CARD_NUMBER_NOT_ACCEPTED`.

Configuração nova: `zeny.payments.tef.pre-authorization-validity` (`Duration`, padrão `P7D`, de `P1D` a `P30D`; fora disso o boot falha), em `PaymentsProperties.Tef`, revista na E10.

Ordem das travas (vale nas duas tasks): intenção → pré-autorização. Quem só mexe na pré-autorização (início de captura, liberação, reporte da pré-autorização, expiração) trava só ela (`FOR UPDATE`).

---

### Task 1: Pré-autorização TEF: início, reporte em duas fases, leitura e expiração

**Objetivo:** criar a pré-autorização TEF `PENDING`, aplicar o reporte do terminal (aprovada, recusada, repetida, conflitante, tardia) e vencer a não reportada pelo job do TEF.

**Critérios de aceite:**
- `startCardAuthorization` grava a pré-autorização `PENDING` com `reportExpiresAt = agora + expiresIn` (padrão `zeny.payments.tef.intent-validity`); `mode = SMART_POS` → `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`; TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`; valor fora de 0,01 a 1.000.000,00 ou `expiresIn` fora de 1 a 60 min → `400 PAYMENT_INTENT_INVALID`; nos recusados nada é gravado. — `CardAuthorizationStartTest`.
- Reporte aprovado numa `PENDING` (o valor igual ao pré-autorizado): reporte `RECORDED`, pré-autorização `AUTHORIZED` com os dados do terminal e `validUntil = agora + pre-authorization-validity`, **nenhum** `PaymentSucceeded` nem intenção criada. Recusado numa `PENDING`: reporte `DECLINED`, pré-autorização `DECLINED`. Valor diferente sem par já gravado → `422 CARD_AMOUNT_MISMATCH`, nada gravado. O mesmo reporte de novo → o mesmo resultado, sem trilha nova; o par (terminal, NSU, pré-autorização) já gravado com outros dados ou de outra pré-autorização, inclusive na corrida de dois reportes → `409 CARD_REPORT_CONFLICT`. Aprovado com a pré-autorização já final ou já aprovada (`EXPIRED`, `DECLINED`, `CAPTURED`, `RELEASED`, ou `AUTHORIZED` por outro NSU) → reporte `DISCREPANCY` gravado, pré-autorização sem mudança. O aprovado entre `reportExpiresAt` e a rodada do job ainda acha a `PENDING` e fica `AUTHORIZED` (o mesmo custo (a) do TEF da E03). Recusa com ela já final → `DECLINED`, nada gravado. PAN em qualquer campo → `400 CARD_NUMBER_NOT_ACCEPTED`, nada gravado nem logado. Cada escrita deixa trilha pelo `PaymentsAudit`, com o retrato sem NSU nem autorização. — `CardAuthorizationReportTest`.
- O job `payments-tef-expiry` (o `TefExpiryJob` da E03, mesma trava e mesmo lote) vence também a pré-autorização `PENDING` com `reportExpiresAt` passado, travando-a e conferindo de novo; uma aprovada entre a seleção e a expiração não vence; o aprovado que chega depois cai em `DISCREPANCY`. — `CardAuthorizationExpiryTest`.
- `cardAuthorization` devolve a vista (`null` se não existe); uma `AUTHORIZED` com `validUntil` passado sai `EXPIRED`, sem escrita. — `CardAuthorizationStartTest`.
- Migração `payments/V2026_11_29_1200__create_card_authorizations.sql`: `payments.card_authorization` (situação com `CHECK`, `version`, valores positivos, `captured_amount`/`released_amount` com padrão zero e `CHECK` de coerência com a situação) e `payments.card_authorization_report` (*append-only* por trigger; mesmos `CHECK` de formato de `payments.card_transaction`; `kind` em `('PRE_AUTHORIZATION', 'RELEASE')`; índice único `(terminal_id, nsu, kind)`), com os `GRANT` ao papel da aplicação no padrão das migrações de `payments`. — `CardAuthorizationMigrationTest` (recusa de `UPDATE`/`DELETE` no reporte, `CHECK` de formato e de situação).
- A chave `zeny.payments.tef.pre-authorization-validity` declarada no `application.yaml` junto das outras `zeny.payments.tef.*`. — `CardAuthorizationStartTest` (a validade padrão `P7D` aplicada) e o teste das propriedades do `payments` (fora de `P1D`..`P30D`, falha).

**Áreas tocadas:** `payments` (`PaymentsApi.kt`, `PaymentsErrorCodes.kt`, `domain/CardAuthorization.kt` novo, `application/CardAuthorizations.kt` novo, `application/PaymentIntentService.kt`, `application/PaymentsAudit.kt`, `infrastructure/CardAuthorizationPersistence.kt` novo, `infrastructure/PaymentsProperties.kt`, `infrastructure/TefExpiryJob.kt`), `src/main/resources/application.yaml`, `src/main/resources/db/migration/payments/`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~55 min; 11 arquivos de produção (9 Kotlin + `application.yaml` + 1 migração).

**Depende de:** nenhuma.

**Interfaces:** produz `CardAuthorizationId`, `CardAuthorizationStatus`, `CardAuthorizationRequest`, `CardAuthorizationView`, `startCardAuthorization`, `reportCardAuthorizationResult`, `cardAuthorization`, o domínio `CardAuthorization` (com `statusAt(now)`) e o repositório da pré-autorização com leitura `FOR UPDATE`, consumidos pela Task 2.

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*CardAuthorization*' --tests 'com.zeny.hotel.payments.*Tef*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' lint` → BUILD SUCCESSFUL.

**Fatia crítica:** não.

### Task 2: Captura total ou parcial com liberação da sobra, e liberação sem captura

**Objetivo:** capturar a pré-autorização por uma intenção TEF ligada a ela (o aprovado confirma o capturado e libera a sobra), recusar a captura fora das regras e aplicar a liberação reportada pelo terminal.

**Critérios de aceite:**
- `startCardCapture(id, amount, purpose)` trava a pré-autorização e, nesta ordem, recusa sem gravar nada: inexistente → `IllegalArgumentException`; TEF desligado → `422 PAYMENT_TEF_NOT_ENABLED`; valor não positivo → `400 PAYMENT_INTENT_INVALID`; situação em "agora" `EXPIRED` → `422 CARD_AUTHORIZATION_EXPIRED`; outra que não `AUTHORIZED` → `409 CARD_AUTHORIZATION_NOT_ACTIVE`; intenção de captura `PENDING` dela → `409 CARD_CAPTURE_IN_PROGRESS`; valor acima do pré-autorizado → `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED`. Senão cria a intenção TEF `PENDING` (provedor `TEF`, o `purpose` dado, o `target` da pré-autorização, o `amount`, validade `zeny.payments.tef.intent-validity`), ligada à pré-autorização por `payment_intent.card_authorization_id`; o `captureIntentId` da vista é a intenção de captura mais recente dela. — `CardCaptureTest`.
- `reportCardResult` numa intenção de captura grava a transação `CAPTURE` (idempotência e conflitos da E03 pelo par terminal, NSU e `CAPTURE`). Aprovado com a intenção `PENDING`: intenção `SUCCEEDED` com `PaymentSucceeded` do valor capturado, e a pré-autorização `CAPTURED` com `capturedAmount` = o capturado e `releasedAmount` = pré-autorizado − capturado (captura de R$ 300,00 sobre R$ 500,00 → capturado 300,00, liberado 200,00; captura total → liberado 0,00). Recusado: intenção `FAILED`, pré-autorização `AUTHORIZED` e nova captura possível. Aprovado com a intenção já final: `DISCREPANCY` e `CARD_APPROVED_AFTER_FINAL` da E03, pré-autorização intacta. — `CardCaptureTest`.
- Duas `startCardCapture` concorrentes na mesma pré-autorização → uma intenção; a outra `409 CARD_CAPTURE_IN_PROGRESS`. Reporte da captura × liberação concorrentes → nunca `CAPTURED` e `RELEASED` ao mesmo tempo, sem *deadlock* (ordem intenção → pré-autorização). — `CardCaptureConcurrencyTest`.
- `reportCardAuthorizationRelease(id, report)`: o valor do reporte igual ao pré-autorizado sem par já gravado (senão `422 CARD_AMOUNT_MISMATCH`); idempotente pelo par (terminal, NSU, `RELEASE`), com o par já gravado com outros dados ou de outra pré-autorização → `409 CARD_REPORT_CONFLICT` (o único `409` da liberação); aprovado numa `AUTHORIZED` (também a vencida pela validade) sem captura pendente → reporte `RECORDED`, pré-autorização `RELEASED` com `releasedAmount` = pré-autorizado; aprovado com captura pendente ou com a pré-autorização fora de `AUTHORIZED` → reporte `RELEASE` gravado como `DISCREPANCY`, pré-autorização sem mudança, resposta `DISCREPANCY` (H14 a: o terminal já liberou; nunca `409`); recusado → `DECLINED` gravado, pré-autorização sem mudança. — `CardAuthorizationReleaseTest`.
- `refundSupport` de uma intenção de captura → `NOT_SUPPORTED` (como o TEF hoje; a E24 muda). — `CardCaptureTest`.
- Migração `payments/V2026_11_29_1300__add_card_capture.sql`: `payments.payment_intent.card_authorization_id` (anulável, FK para `card_authorization`, com índice; imutável pelo `CREATE OR REPLACE` da `payments.check_payment_intent_fixed_columns()`, criada em `V2026_11_21_1000`, acrescentando a coluna às fixas) e o `CHECK` de `card_transaction.kind` com `CAPTURE`; só aditiva, sem reescrever linha. — `CardCaptureMigrationTest` (linhas existentes intactas).
- Documentação: ARCHITECTURE §12.2, subseção "Pré-autorização TEF (M7 E19)", com o contrato por `code` (o mesmo padrão da subseção do TEF da E03), as alternativas descartadas (a `PaymentIntent` com um tipo de operação, que faria `SUCCEEDED` significar "autorizado" e exigiria filtrar o `PaymentSucceeded`; a `card_transaction` com `intent_id` anulável, que mexeria no tipo e nos índices de uma tabela *append-only* com linhas), a **renovação no TEF** (o servidor não renova um TEF reportado pelo cliente: renovar é uma pré-autorização nova reportada pelo cliente mais a liberação da antiga; a etapa 600 da E04 lista e alerta) e os custos aceitos (captura aprovada depois do vencimento da intenção de captura fica só como divergência até a E05; uma captura por pré-autorização, enquanto a caução manual do `billing` aceita várias; liberação aprovada fora de `AUTHORIZED` fica como divergência até a E05; no rollback da `api` para a versão anterior, a leitura de uma transação `CAPTURE` falha no `valueOf` do enum). A §13, na linha do `payments-tef-expiry`, cita também a pré-autorização. Na matriz `docs/payments/provider-port-matrix.md`, a linha "Captura, cancelamento e renovação de pré-autorização" passa a TEF na E19 (renovação como pré-autorização nova), Smart POS na E23 e cancelamento na E24, e a nota "Cancelar a order … entra na E19" passa à E24. — `grep -q 'Pré-autorização TEF (M7 E19)' docs/ARCHITECTURE.md && grep -q 'E24' docs/payments/provider-port-matrix.md`.

**Áreas tocadas:** `payments` (`PaymentsApi.kt`, `PaymentsErrorCodes.kt`, `domain/CardAuthorization.kt`, `domain/CardTransaction.kt` (o `CardTransaction.of` deixa de fixar `SALE`), `domain/PaymentIntent.kt`, `application/CardAuthorizations.kt`, `application/CardPayments.kt` (a busca do par pelo tipo da intenção), `application/PaymentIntentService.kt`, `infrastructure/CardAuthorizationPersistence.kt`, `infrastructure/PaymentsPersistence.kt`, `infrastructure/CardTransactionPersistence.kt`), `src/main/resources/db/migration/payments/`, `docs/ARCHITECTURE.md`, `docs/payments/provider-port-matrix.md`, testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 12 arquivos de produção (11 Kotlin + 1 migração), no teto.

**Depende de:** Task 1 (`CardAuthorization`, o repositório com `FOR UPDATE`, `CardAuthorizationId`, `CardAuthorizationView`).

**Interfaces:** consome as da Task 1; produz `startCardCapture`, `reportCardAuthorizationRelease`, `CardTransactionKind.CAPTURE` e os quatro códigos, consumidos pela E04 e pela E23.

**Verificação da tarefa:** `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew --no-daemon test --tests 'com.zeny.hotel.payments.*CardAuthorization*' --tests 'com.zeny.hotel.payments.*CardCapture*' --tests 'com.zeny.hotel.payments.*Card*' --tests 'com.zeny.hotel.payments.*Tef*' --tests 'com.zeny.hotel.billing.PaymentsApiTest' --tests 'com.zeny.hotel.ModularityTest' lint` → BUILD SUCCESSFUL.

**Fatia crítica:** sim (cálculo de valor monetário).
