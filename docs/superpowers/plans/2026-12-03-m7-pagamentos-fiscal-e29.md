# M7 E29 — Resolução das intenções seguras de venda — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical, executada por uma soul `desenvolvedor` com TDD.

**Goal:** a intenção de venda segura (`PENDING`, fora da verificação automática e sem vencer) do Pix e do Smart POS ganha dois caminhos, confirmar com a prova da conciliação ou encerrar com a prova de que nenhuma transação do provedor a paga, com aprovação de superior, motivo, trilha e `Idempotency-Key`, sem alterar o registro original (RN-03), e deixa de segurar o pedido de recebimento, o acerto e o encerramento da conta.

**Architecture:** tudo no `payments` (a §3.1 proíbe `payments → billing`); o `billing` só reage pelo que já existe: o `PaymentSucceeded` (confirmação → recebimento no turno da H4 ou "a alocar") e a leitura da situação da intenção (encerrada → `FAILED`, que já não segura o acerto: `FolioDepositSettlementRules` só segura `AWAITING_PAYMENT` com a cobrança `PENDING`). Uma tabela nova *append-only* `payments.held_intent_resolution` guarda a decisão (uma por intenção) e a prova (o item ou a execução da conciliação da E05); a intenção só muda pela transição de estado já existente (`markSucceeded`/`markFailed`), e as marcas de "segura" (`confirmation_discrepancy`, `terminal_operation.held_reason`) ficam intactas: `held` passa a ser derivado também da ausência de resolução. Nenhuma aresta nova de módulo.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Spring Security 7, JDBC (`JdbcClient`), Flyway 12, Testcontainers 2 (PostgreSQL 18), WireMock (`FakePspTestServer`), springdoc 3.1.

**Spec:** seção "E29 — Resolução das intenções seguras de venda" de `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md` (cópia em `etapa.md` do workspace), com ARCHITECTURE §12.2 ("Intenção segurada por divergência" do Pix, "Cartão Smart POS (M7 E18)" D5, "Conciliação (M7 E05)" D1 a D11), §7 (idempotência, aprovação), §8 (permissões sensíveis) e a SPEC RN-03, RN-12.

**Riscos:** autenticação ou autorização (permissão sensível nova com aprovação de superior); migração (tabela nova, aditiva, em produção desde 2026-12-03); concorrência (resolução × verificação automática × webhook × outra resolução); parsing de entrada externa não confiável (consulta da order ao adquirente na confirmação Smart POS).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV; DTOs novos com texto livre levam `@NoCardNumber` (a guarda da E21 e o `CardNumberGuardArchitectureTest` cobrem `@RequestBody`); log e trilha sem PAN.
- Imutabilidade (RN-03): intenção, divergência, venda, item e resolução da conciliação nunca são editados nem excluídos; a resolução é linha nova; a única mudança na intenção é a transição `PENDING → SUCCEEDED | FAILED` do domínio.
- Grafo de módulos (§3.1): `payments` não chama `billing`, `frontdesk` nem `pos`; quem reage escuta `PaymentSucceeded`; `notifications` não escuta `payments`. `ModularityTest` sem aresta nova.
- Idempotência (§7): os dois `POST` de resolução exigem `Idempotency-Key` (efeito financeiro); a repetição com a mesma chave devolve a resposta guardada.
- Resultado incerto (§12): dinheiro nunca é confirmado às cegas; confirmar só com a prova da conciliação (transação casada pela nossa referência e pelo valor), encerrar só com a prova de que nenhuma transação a paga.
- Contrato: enum de resposta que cresce sai como `x-extensible-enum`; `pattern` válido em ECMA-262; sem `DELETE`; `api/openapi.yaml` regenerado por `./gradlew updateOpenApi` e versionado; sem *breaking change* (`.github/scripts/check-api-breaking.sh main`).
- Entrada estrita (M6 E20/E21): `required` em todo campo exigido; UUID, datas e inteiros estritos; `40P01`/`55P03` → `409 CONCURRENT_UPDATE`.
- Produção desde 2026-12-03: migração só aditiva, com versão acima da maior da `main` (`payments/V2026_12_03_1000`); use `payments/V2026_12_03_1200__create_held_intent_resolutions.sql`; a `api` anterior sobe com ela aplicada.
- Arredondamento: só `Money`; nenhuma conta de valor além da igualdade.
- Comandos oficiais: `./gradlew build`; teste isolado `./gradlew test --tests '<classe>'`, sempre com `timeout` no comando (até 20 min por execução de teste isolado, `timeout 3600` no build), `--no-daemon` e `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"` no ambiente do processo; um Gradle por vez; nunca laço de espera.

## Review Focus

1. Duas resoluções concorrentes da mesma intenção (ou a resolução correndo com a verificação/webhook que acabou de confirmá-la): uma só vence; a outra sai `409` sem gravar nada e sem segundo `PaymentSucceeded`.
2. A prova de outra intenção, de outro provedor ou com o valor diferente por um centavo é recusada (`422`), sem gravar e sem consumir o token de aprovação.
3. A intenção segura depois de final (`SUCCEEDED`/`EXPIRED`/`FAILED` com `held`) e a intenção não segura recusam as duas ações (`422 PAYMENT_INTENT_NOT_HELD`); a lista só traz `PENDING` seguras sem resolução.
4. O operador sem a permissão sensível recebe `403 APPROVAL_REQUIRED` e, com o token de um Gerente, a ação passa, com a aprovação na trilha; o token não é consumido quando a ação é recusada por regra.
5. Motivo só de espaços, com mais de 500 caracteres ou com cara de número de cartão é recusado (`400`) sem eco do conteúdo.

---

## Decisões do plano (contrato comum das três fatias)

- **D1, o que é "segura de venda".** Intenção `PENDING` de venda, reconhecida pela fonte da marca (a pré-autorização e a intenção de captura da E23/E26 guardam a marca em `terminal_authorization`, fora daqui, E30), com (a) Pix: alguma `confirmation_discrepancy` de `ConfirmationDiscrepancyKind.HOLDING_PENDING` (`AMOUNT_MISMATCH`, `DUPLICATE_END_TO_END_ID`); ou (b) Smart POS: `terminal_operation.held_reason` em `MISMATCH`, `UNKNOWN_STATE` ou `ORDER_NOT_RECORDED`; e (c) sem linha em `payments.held_intent_resolution`. Fora disso, as duas ações dão `422 PAYMENT_INTENT_NOT_HELD`.
- **D2, a tabela.** `payments.held_intent_resolution` (*append-only*, trigger que recusa `UPDATE`/`DELETE` como as demais do módulo): `id` (UUIDv7), `intent_id` (**único**: uma resolução por intenção; a corrida perde no índice → `409 PAYMENT_INTENT_ALREADY_RESOLVED`), `action` (`CONFIRMED` | `CLOSED`, `CHECK`), `hold_reason` (o motivo visto na hora, texto do enum, `CHECK` com os cinco), `reconciliation_item_id` (anulável; obrigatório na confirmação), `reconciliation_run_id` (obrigatório), `reason` (3 a 500, aparado), `resolved_by`, `approved_by` (anulável: quem aprovou pelo token), `resolved_at`. Privilégios como as tabelas da E05 (só `INSERT`/`SELECT` para o papel da aplicação).
- **D3, `held` derivado.** `PaymentPixCharges.held` e `IntentTerminalOrder.held`/`TerminalOperation.heldReason` lidos pelo `billing` passam a ser falsos quando há resolução para a intenção; a verificação automática continua não pegando a intenção segura (a resolução a leva a estado final, que a verificação já trata como da E02/E18).
- **D4, prova da confirmação.** Corpo `{reconciliationItemId, reason}`. O item existe, é da execução de um provedor igual ao da intenção, tem `result = TRANSACTION_WITHOUT_PAYMENT`, `providerOurReference` igual à referência da intenção no provedor (Pix: o `txid`; Smart POS: a `external_reference` da operação de terminal), `providerAmount == intent.amount` (igualdade de `Money`) e a `providerReference` não paga outra intenção (Pix: o `endToEndId` não é o de nenhuma intenção `SUCCEEDED`; Smart POS: o id do pagamento não está em `card_transaction` de outra intenção). Senão `422 HELD_INTENT_PROOF_MISMATCH`, sem gravar. O item **não** precisa estar resolvido; a resolução da E29 não resolve o item da E05 (são decisões diferentes).
- **D5, prova do encerramento.** Corpo `{reconciliationRunId, reason}`. A execução é do provedor da intenção, tem a janela estrita `[windowStart, windowEnd)` cobrindo `[intent.createdAt, intent.expiresAt + zeny.payments.reconciliation.edge-tolerance]` (a validade da intenção; Pix e Smart POS sempre têm `expiresAt`), e **nenhum** item dela tem `providerOurReference` igual à referência da intenção com `providerAmount == intent.amount` (a transação que pagaria a intenção é prova de confirmação, não de encerramento). A transação com a nossa referência e outro valor (o `AMOUNT_MISMATCH`), ou a que já paga outra intenção (o `DUPLICATE_END_TO_END_ID`), não impede o encerramento: o dinheiro dela continua como item da conciliação, resolvido por ciência na E05 depois da devolução por fora (custo aceito, vai a "Decisões para o usuário"). Senão `422 HELD_INTENT_PROOF_MISMATCH`.
- **D6, efeito.** Confirmar: `markSucceeded` com o valor da intenção, o instante `providerOccurredAt` do item e (Pix) o `endToEndId` do item, `PaymentSucceeded` pelo outbox na mesma transação (o `billing` registra no turno da H4 ou "a alocar", E15/E22). Encerrar: `markFailed` com o código estável `HELD_INTENT_CLOSED`, `PaymentFailed` pelo outbox. Os dois gravam a resolução e a trilha na mesma transação, com a intenção relida `FOR UPDATE` (`409 CONCURRENT_UPDATE` se `40P01`/`55P03`; `409 PAYMENT_INTENT_ALREADY_RESOLVED` se outra resolução ganhou; `422 PAYMENT_INTENT_NOT_HELD` se a verificação já a levou a estado final).
- **D7, autorização.** Permissão nova `payments.held-intents.resolve` (`PaymentsPermissions.HELD_INTENTS_RESOLVE`), **sensível**, escopo `ALL`, modelo `MANAGER` (`TemplateGrant(ALL)`); a ação chama `authorization.require(RECONCILIATION_MANAGE)` e depois `authorization.requireOrApproval(SensitiveAction("payments.held-intent.confirm" | "payments.held-intent.close", HELD_INTENTS_RESOLVE, intentId.toString()), approvalToken)` (header `X-Approval-Token`, mesma constante `APPROVAL_TOKEN_HEADER` dos controllers do `billing`); sem a permissão de conciliação, `403 PERMISSION_DENIED`. As recusas de regra (D4, D5, D1) vêm **antes** do `requireOrApproval`, para não consumir o token.
- **D8, API** (`payments.web`, `HeldIntentsController`): `GET /api/v1/payments/held-intents` (cursor, da mais nova à mais antiga; `RECONCILIATION_MANAGE`) → `{intentId, provider, method (PIX|SMART_POS, x-extensible-enum), holdReason (x-extensible-enum), amount, createdAt, expiresAt}`, só as de D1; `POST /api/v1/payments/held-intents/{intentId}/confirmation` e `POST …/{intentId}/closure`, com `Idempotency-Key` e `X-Approval-Token` opcional → `200 {intentId, action, status, resolvedAt, approvedBy?}`. Erros novos em `PaymentsErrorCodes`: `PAYMENT_INTENT_NOT_HELD` (422), `HELD_INTENT_PROOF_MISMATCH` (422), `PAYMENT_INTENT_ALREADY_RESOLVED` (409); intenção inexistente `404 PAYMENT_INTENT_NOT_FOUND` (novo); item ou execução inexistente `404 RECONCILIATION_NOT_FOUND` (da E05, reusar); falha da consulta ao adquirente na confirmação Smart POS `502 HELD_INTENT_CONSULTATION_FAILED` (novo).
- **D9, trilha.** `@Audited(PaymentsAudit.RESOLVE_HELD_INTENT)` com a entrada `payments.held_intent_resolution` criada: intenção, ação, motivo da segura, id do item ou da execução e o motivo do operador; nunca a referência do provedor, o `endToEndId` nem o copia-e-cola. A aprovação vai pela marca padrão do `requireOrApproval`.

---

### Task 1: Núcleo, listagem e encerramento da intenção segura Pix

**Objetivo:** a tabela, a permissão, a listagem e o encerramento (D1 a D3, D5 a D9) funcionando ponta a ponta para o Pix, com o efeito na conta.

**Files (previstos):**
- Create: `src/main/resources/db/migration/payments/V2026_12_03_1200__create_held_intent_resolutions.sql`
- Create: `src/main/kotlin/com/zeny/hotel/payments/application/HeldIntentResolutions.kt` (serviço, tipos `HeldIntentView`, `HeldIntentResolutionView`, `HeldIntentAction`, `HeldReason`, porta `HeldIntentResolutionStore`)
- Create: `src/main/kotlin/com/zeny/hotel/payments/infrastructure/HeldIntentResolutionPersistence.kt`
- Create: `src/main/kotlin/com/zeny/hotel/payments/web/HeldIntentsController.kt`
- Modify: `payments/PaymentsPermissions.kt`, `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`, `payments/infrastructure/PixChargePersistence.kt` (`held` sem resolução), `api/openapi.yaml` (regenerado)
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentPixClosureTest.kt`, `HeldIntentResolutionMigrationTest.kt`, `HeldIntentResolutionAuthorizationTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldPixReceiptClosureTest.kt`

**Interfaces:**
- Produces: `HeldIntentResolutions.list(page: PageParams): CursorPage<HeldIntentView>`; `HeldIntentResolutions.close(intentId: PaymentIntentId, runId: UUID, reason: String, approvalToken: String?): HeldIntentResolutionView`; `HeldIntentResolutionStore.add(...)`, `HeldIntentResolutionStore.resolved(intentId): Boolean`; enum `HeldIntentAction { CONFIRMED, CLOSED }`; enum `HeldReason { AMOUNT_MISMATCH, DUPLICATE_END_TO_END_ID, MISMATCH, UNKNOWN_STATE, ORDER_NOT_RECORDED }`; uma função interna `heldReasonOf(intentId): HeldReason?` com um ramo por modo, que a Task 3 completa para o Smart POS.

**Critérios de aceite (cada um com o teste que o confere):**
1. Pix `AMOUNT_MISMATCH` e `DUPLICATE_END_TO_END_ID` aparecem em `GET /held-intents`; a não segura, a `SUCCEEDED` com divergência e a já resolvida não — `HeldIntentPixClosureTest.listShowsOnlyPendingHeldWithoutResolution`.
2. Encerrar com a execução que cobre a validade e só traz a transação de outro valor → `200`, intenção `FAILED` com `HELD_INTENT_CLOSED`, `PaymentFailed` no outbox, divergências intactas (mesma contagem e conteúdo antes e depois), resolução gravada — `closesWithRunWithoutPayingTransaction`.
3. Encerrar com execução que não cobre a validade, de outro provedor, ou que traz transação com a nossa referência e o valor exato → `422 HELD_INTENT_PROOF_MISMATCH`, nada gravado — `refusesClosureWithoutProof` (três casos).
4. Intenção não segura ou já final → `422 PAYMENT_INTENT_NOT_HELD`; segunda resolução → `409 PAYMENT_INTENT_ALREADY_RESOLVED`; duas em paralelo → uma `200`, outra `409`, um só evento — `refusesNotHeldAndSecondResolution`, `concurrentClosuresOnlyOneWins`.
5. Financeiro (só `RECONCILIATION_MANAGE`) → `403 APPROVAL_REQUIRED`; com token de Gerente → `200` e `approved_by` gravado; sem `RECONCILIATION_MANAGE` → `403 PERMISSION_DENIED`; recusa por regra não consome o token — `HeldIntentResolutionAuthorizationTest`.
6. Motivo vazio/espaços, 501 caracteres ou com PAN → `400` sem eco; sem `Idempotency-Key` → o erro padrão do projeto; repetição com a mesma chave → mesma resposta, sem segunda resolução — `HeldIntentPixClosureTest.reasonAndIdempotency`.
7. Migração: `UPDATE`/`DELETE` recusados; `intent_id` único; `CHECK` de `action` e `hold_reason` — `HeldIntentResolutionMigrationTest`.
8. Conta: o pedido de recebimento Pix com a intenção segura segura o acerto (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS`) e mostra `held = true`; depois do encerramento, `held = false`, `chargeStatus = FAILED` e o acerto segue — `HeldPixReceiptClosureTest`.
9. `./gradlew checkOpenApi` verde com o contrato regenerado; `ModularityTest` e `CardNumberGuardArchitectureTest` verdes.

**Áreas tocadas:** `payments` (application, infrastructure, web), migração `payments`, `api/openapi.yaml`, testes de `payments` e `billing`.
**Tamanho:** ~55 min; 8 arquivos de produção (+ `openapi.yaml`).
**Depende de:** nenhuma.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.billing.HeldPixReceiptClosureTest' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.architecture.*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.

---

### Task 2: Confirmação da intenção segura Pix pela prova da conciliação

**Objetivo:** confirmar (D4, D6, D7) a intenção segura Pix com o item da conciliação, e o recebimento entrar na conta pelo `PaymentSucceeded`.

**Files (previstos):**
- Modify: `payments/application/HeldIntentResolutions.kt` (`confirm`), `payments/web/HeldIntentsController.kt` (`POST …/confirmation`), `payments/application/PaymentConfirmations.kt` ou `PaymentIntentService.kt` (a transição `markSucceeded` reusada para a confirmação por prova, sem passar pela regra de divergência que a segurou), `api/openapi.yaml`
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentPixConfirmationTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldPixReceiptConfirmationTest.kt`

**Interfaces:**
- Consumes: `HeldIntentResolutions`, `HeldIntentResolutionStore`, `HeldReason` (Task 1); `ReconciliationStore.item(itemId)` e `run(runId)` (E05).
- Produces: `HeldIntentResolutions.confirm(intentId: PaymentIntentId, itemId: UUID, reason: String, approvalToken: String?): HeldIntentResolutionView`, com um ramo por modo que a Task 3 completa para o Smart POS.

**Critérios de aceite:**
1. `DUPLICATE_END_TO_END_ID` com o item `TRANSACTION_WITHOUT_PAYMENT` de `txid` igual, valor igual e `endToEndId` que não paga outra intenção → `200`, intenção `SUCCEEDED` com esse `endToEndId` e `succeededAt = providerOccurredAt`, `PaymentSucceeded` no outbox — `HeldIntentPixConfirmationTest.confirmsWithMatchingItem`.
2. Item de outra intenção (`txid` diferente), valor diferente por R$ 0,01, `endToEndId` de outra intenção `SUCCEEDED`, item `MATCHED`, item de outro provedor → `422 HELD_INTENT_PROOF_MISMATCH`, nada gravado, token não consumido — `refusesConfirmationWithoutProof` (cinco casos).
3. Confirmação × encerramento em paralelo na mesma intenção: um vence, o outro `409`; um só evento — `confirmationRacesClosure`.
4. Conta: com turno aberto do operador da cobrança, o pedido passa a `RECORDED` e o pagamento entra no turno (H4); sem turno, `UNALLOCATED`; o acerto deixa de ser segurado — `HeldPixReceiptConfirmationTest`.
5. Trilha `payments.held_intent_resolution` com a ação `CONFIRMED` e sem o `endToEndId` — no mesmo teste do critério 1.

**Áreas tocadas:** `payments` (application, web), `api/openapi.yaml`, testes de `payments` e `billing`.
**Tamanho:** ~40 min; 4 arquivos de produção.
**Depende de:** Task 1.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.billing.HeldPix*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.

---

### Task 3: Intenção segura Smart POS: confirmar e encerrar

**Objetivo:** as duas ações para o Smart POS (`MISMATCH`, `UNKNOWN_STATE`, `ORDER_NOT_RECORDED`), com a venda gravada pela consulta da order e a order pendente cancelada no terminal no encerramento, e a seção da ARCHITECTURE atualizada.

**Decisões próprias:**
- **Confirmar (D4 + consulta):** além da prova do item, o serviço consulta a order da intenção pela porta (`TerminalProvider.operation`, fora de transação, como a verificação da E18) e só grava se a resposta trouxer um pagamento aprovado com o id igual à `providerReference` do item, o valor da intenção e o nosso terminal; grava a `card_transaction` pelo mesmo caminho do aprovado da `TerminalOperationChecks` (bandeira, 4 últimos, autorização e NSU vindos da consulta, nunca do item) e `markSucceeded`. Resposta que não casa ou falha de consulta → `422 HELD_INTENT_PROOF_MISMATCH` (casa não) ou `502 HELD_INTENT_CONSULTATION_FAILED` (falha), nada gravado. A consulta antecede a transação; a transação relê a intenção e a resolução (D6).
- **Encerrar (D5 + order):** com a prova da execução, `markFailed(HELD_INTENT_CLOSED)` e, se a última situação vista da order é pendente (não final), grava na mesma transação o pedido `CANCEL_TERMINAL_OPERATION` da E24 (um por intenção, idempotente) para cancelar a order no terminal; a order já final não gera pedido.
- **ARCHITECTURE §12.2:** subseção "Intenção segura de venda (M7 E29)" com D1 a D9 e os custos aceitos (o dinheiro do Pix `AMOUNT_MISMATCH` encerrado fica como item da conciliação até a devolução por fora; a consulta da confirmação Smart POS pode falhar e pede repetição); nos "Custos aceitos" da E18 (a) e do Pix ("Intenção segurada por divergência"), a frase "até a conciliação (E05)" passa a apontar para a resolução da E29.

**Files (previstos):**
- Modify: `payments/application/HeldIntentResolutions.kt`, `payments/application/TerminalOperationChecks.kt` (expor o registro do aprovado para reuso, sem mudar o comportamento da verificação), `payments/infrastructure/TerminalOperationPersistence.kt` e `payments/infrastructure/PaymentsPersistence.kt` (`held` sem resolução), `docs/ARCHITECTURE.md`, `api/openapi.yaml` (se mudar)
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentSmartPosTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldSmartPosReceiptTest.kt`

**Interfaces:**
- Consumes: `HeldIntentResolutions.confirm`/`close`, `HeldReason` (Tasks 1 e 2); `TerminalProvider.operation`, o pedido `CANCEL_TERMINAL_OPERATION` (E24); `FakePspTestServer` para as orders.
- Produces: nenhuma interface nova para outra fatia.

**Critérios de aceite:**
1. Cada um dos três motivos aparece na listagem; `UNKNOWN_STATE` e `ORDER_NOT_RECORDED` com a order aprovada no `FAKE_PSP` e o item que casa → confirmação `200`, `card_transaction` `RECORDED` com os dados da consulta, intenção `SUCCEEDED`, `PaymentSucceeded` — `HeldIntentSmartPosTest.confirmsUnknownStateAndOrderNotRecorded`.
2. `MISMATCH` (order de outro valor) com item que casa pela referência mas consulta que não casa → `422`, nada gravado; falha de consulta (WireMock 500 ou timeout) → `502`, nada gravado — `refusesConfirmationWhenOrderDoesNotMatch`, `consultationFailureWritesNothing`.
3. Encerramento com a order pendente → intenção `FAILED`, pedido `CANCEL_TERMINAL_OPERATION` gravado uma vez; com a order já cancelada → sem pedido — `closesAndCancelsPendingOrder`.
4. Resposta da consulta com cara de PAN no id, ou campo fora do formato → `422` sem gravar e sem eco no log — `consultationWithPanLikeIdIsRefused`.
5. Conta: o pedido de recebimento Smart POS com a intenção segura segura o acerto e mostra `card.held = true`; confirmada → `RECORDED` (ou `UNALLOCATED`); encerrada → `held = false`, `chargeStatus = FAILED`, acerto liberado — `HeldSmartPosReceiptTest`.

**Áreas tocadas:** `payments` (application, infrastructure), `docs/ARCHITECTURE.md`, testes de `payments` e `billing`.
**Tamanho:** ~55 min; 5 arquivos de produção (+ ARCHITECTURE).
**Depende de:** Task 1, Task 2.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.payments.Terminal*' --tests 'com.zeny.hotel.billing.Held*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.
