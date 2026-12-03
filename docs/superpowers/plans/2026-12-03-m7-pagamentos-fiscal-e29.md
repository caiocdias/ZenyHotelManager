# M7 E29 — Resolução das intenções seguras de venda — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical, executada por uma soul `desenvolvedor` com TDD.

**Goal:** a intenção de venda segura (`PENDING`, fora da verificação automática e sem vencer) do Pix e do Smart POS ganha dois caminhos, confirmar com a prova da conciliação ou encerrar com a prova de que nenhuma transação do provedor a paga, com aprovação de superior, motivo, trilha e `Idempotency-Key`, sem alterar o registro original (RN-03), e deixa de segurar o pedido de recebimento, o acerto e o encerramento da conta.

**Architecture:** tudo no `payments` (a §3.1 proíbe `payments → billing`); o `billing` só reage pelo que já existe: o `PaymentSucceeded` (confirmação → recebimento no turno da H4 ou "a alocar") e a leitura da situação da intenção (encerrada → `FAILED`, que já não segura o acerto: `FolioDepositSettlementRules` só segura `AWAITING_PAYMENT` com a cobrança `PENDING`). Uma tabela nova *append-only* `payments.held_intent_resolution` guarda a decisão (uma por intenção) e a prova (o item ou a execução da conciliação da E05); a intenção só muda pela transição de estado já existente (`markSucceeded`/`markFailed`), e as marcas de "segura" (`confirmation_discrepancy`, `terminal_operation.held_reason`) ficam intactas: `held` passa a ser derivado também da resolução (D3). Nenhuma aresta nova de módulo.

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
- **D2, a tabela.** `payments.held_intent_resolution` (*append-only*, trigger que recusa `UPDATE`/`DELETE` como as demais do módulo): `id` (UUIDv7), `intent_id` (**único**: uma resolução por intenção; a corrida perde no índice → `409 PAYMENT_INTENT_ALREADY_RESOLVED`), `action` (`CONFIRMED` | `CLOSED`, `CHECK`), `hold_reason` (o motivo visto na hora, texto do enum, `CHECK` com os cinco), `reconciliation_run_id` (obrigatório), `reconciliation_item_id` (na confirmação, o item da prova; no encerramento, o item da **transação que carrega dinheiro sem dono**, quando houver — D5 —, senão nulo), `reason` (3 a 500, aparado), `resolved_by`, `approved_by` (anulável: quem aprovou pelo token), `resolved_at`. Privilégios como as tabelas da E05 (só `INSERT`/`SELECT` para o papel da aplicação).
- **D3, `held` derivado.** `PaymentPixCharges.held` e `IntentTerminalOrder.held`/`TerminalOperation.heldReason` (lidos pelo `billing`) passam a ser falsos **só** quando a resolução é `CONFIRMED` ou é `CLOSED` sem `reconciliation_item_id`. O `CLOSED` com a transação que carrega dinheiro continua `held = true`: com `FAILED`, é o aviso do contrato do `billing` (§12.2 E22 D4) "o dinheiro pode ter saído, um novo pedido só depois de conferir"; não segura o acerto, que só olha `AWAITING_PAYMENT` com a cobrança `PENDING` (`FolioDepositSettlement.kt`). A verificação automática continua não pegando a intenção segura.
- **D4, prova da confirmação.** Corpo `{reconciliationItemId, reason}`. O item existe (senão `400 HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM`, erro no campo, §7 H16), é de uma execução com **`source = PROVIDER`** (leitura pela porta `TransactionSource`; o extrato CSV `STATEMENT` nunca prova dinheiro: só serve à ciência da E05) e do provedor da intenção, e satisfaz o predicado único **`paysIntent(item, intent)`**: `providerOurReference` igual à referência da intenção no provedor (Pix: o `txid`; Smart POS: a `external_reference` da operação de terminal), `providerAmount == intent.amount` (igualdade de `Money`) e a `providerReference` não paga outra intenção (Pix: o `endToEndId` não é o de nenhuma outra intenção `SUCCEEDED`; Smart POS: o id do pagamento não está em `card_transaction` de outra intenção). O resultado do item pode ser qualquer um; na prática é `TRANSACTION_WITHOUT_PAYMENT`. Senão `422 HELD_INTENT_PROOF_MISMATCH`, sem gravar. A resolução da E29 não resolve o item da E05 (são decisões diferentes).
- **D5, prova do encerramento.** Corpo `{reconciliationRunId, reason}`. A execução existe (senão `400 HELD_INTENT_UNKNOWN_RECONCILIATION_RUN`), tem `source = PROVIDER`, é do provedor da intenção e a janela estrita `[windowStart, windowEnd)` cobre `[intent.createdAt, intent.expiresAt + max(zeny.payments.reconciliation.edge-tolerance, expiry-grace do modo)]` (`zeny.payments.pix.expiry-grace` ou `zeny.payments.smart-pos.expiry-grace`). O encerramento é o **complemento exato** da D4: recusado (`422 HELD_INTENT_PROOF_MISMATCH`) se, e só se, algum item da execução satisfaz `paysIntent`. A transação com a nossa referência e outro valor, cuja `providerReference` não paga outra intenção, é a **que carrega dinheiro sem dono**: não impede o encerramento, e o id do item dela vai a `reconciliation_item_id` (D2, D3); o dinheiro segue como item da conciliação até a devolução por fora, com a ciência da E05 (custo aceito, em "Decisões para o usuário"). A transação que paga outra intenção (o item `MATCHED` do `DUPLICATE_END_TO_END_ID`) não impede nem carrega dinheiro desta. **No Smart POS**, além da execução, o encerramento exige uma consulta nova ao adquirente (Task 3, D10): toda order achada final sem pagamento aprovado e não devolvido; senão `422 HELD_INTENT_ORDER_NOT_FINAL`.
- **D6, efeito.** Confirmar: `markSucceeded` com o valor da intenção, o instante `providerOccurredAt` do item limitado a `[intent.createdAt, agora]` (como a §12.2 E02) e (Pix) o `endToEndId` do item, `PaymentSucceeded` pelo outbox na mesma transação (o `billing` registra no turno da H4 ou "a alocar", E15/E22). Encerrar: `markFailed` com o código estável `HELD_INTENT_CLOSED`, `PaymentFailed` pelo outbox. Os dois gravam a resolução e a trilha na mesma transação, com a intenção relida `FOR UPDATE` (`409 CONCURRENT_UPDATE` se `40P01`/`55P03`; `409 PAYMENT_INTENT_ALREADY_RESOLVED` se outra resolução ganhou; `422 PAYMENT_INTENT_NOT_HELD` se a verificação já a levou a estado final). A violação dos índices únicos do `endToEndId` (`payment_intent_end_to_end_id_uk`) e de `card_transaction (provider_payment_id, kind)` na corrida vira `409 PAYMENT_INTENT_ALREADY_RESOLVED`, nunca `500`. A transição reusa `PaymentIntent.markSucceeded`/`markFailed` e a publicação do `PaymentIntentService` (o arquivo onde o caminho de confirmação já monta o evento); nada passa pela regra de divergência de `PaymentConfirmations.confirm`.
- **D7, autorização.** Permissão nova `payments.held-intents.resolve` (`PaymentsPermissions.HELD_INTENTS_RESOLVE`), **sensível**, escopo `ALL`, modelo `MANAGER` (`TemplateGrant(ALL)`). Ordem: `authorization.require(RECONCILIATION_MANAGE)` (senão `403 PERMISSION_DENIED`); sem `grantOrNull(HELD_INTENTS_RESOLVE)` e sem token → `403 APPROVAL_REQUIRED` **antes** de qualquer consulta externa ou leitura de prova; as recusas de regra (D1, D4, D5, D10) antes do consumo do token; por fim `authorization.requireOrApproval(SensitiveAction(<ação>, HELD_INTENTS_RESOLVE, "payments.payment-intent:$intentId"), approvalToken)` na transação de escrita, com `<ação>` = `payments.held-intent.confirm` ou `payments.held-intent.close`, iguais aos códigos dos dois `@Audited` (D9). Header `X-Approval-Token` (`APPROVAL_TOKEN_HEADER` do `shared`). Em produção, o modelo Gerente editado pelo administrador não recebe a sugestão (§8.2): nota no handoff.
- **D8, API** (`payments.web`, `HeldIntentsController`): `GET /api/v1/payments/held-intents` (cursor, da mais nova à mais antiga; `RECONCILIATION_MANAGE`) → `{intentId, provider, method (PIX|SMART_POS, x-extensible-enum), holdReason (x-extensible-enum), amount, createdAt, expiresAt}`, só as de D1; `POST /api/v1/payments/held-intents/{intentId}/confirmation` e `POST …/{intentId}/closure`, com `Idempotency-Key` (sem ela, `400 IDEMPOTENCY_KEY_REQUIRED`) e `X-Approval-Token` opcional → `200 {intentId, action, status, resolvedAt, approvedBy?}`. Erros novos em `PaymentsErrorCodes`: `PAYMENT_INTENT_NOT_FOUND` (404, só o `{intentId}` do caminho), `HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM` e `HELD_INTENT_UNKNOWN_RECONCILIATION_RUN` (400), `PAYMENT_INTENT_NOT_HELD` (422), `HELD_INTENT_PROOF_MISMATCH` (422), `HELD_INTENT_ORDER_NOT_FINAL` (422), `PAYMENT_INTENT_ALREADY_RESOLVED` (409), `HELD_INTENT_CONSULTATION_FAILED` (502). O `502` fica guardado 24 h pela `Idempotency-Key` (§7: só o `409 CONCURRENT_UPDATE` libera a chave): repetir exige chave nova, dito na descrição do contrato.
- **D9, trilha.** Dois `@Audited` (`payments.held-intent.confirm` e `payments.held-intent.close`) com a entrada `payments.held_intent_resolution` criada: intenção, ação, motivo da segura, id do item ou da execução e o motivo do operador; nunca a referência do provedor, o `endToEndId` nem o copia-e-cola. A aprovação vai pela marca padrão do `requireOrApproval`.
- **D10, consulta Smart POS** (Task 3; fora de transação, antes da escrita, depois do `403` da D7). Com a order gravada na operação, `TerminalProvider.operation(order)`; sem ela (`ORDER_NOT_RECORDED`), `TerminalProvider.operationsByReference(external_reference)`. Confirmar: exatamente uma order que casa (nosso terminal, nossa referência, valor da intenção) com um pagamento aprovado cujo id é a `providerReference` do item; duas, nenhuma ou uma que não casa → `422 HELD_INTENT_PROOF_MISMATCH`. Encerrar: toda order achada final (cancelada, expirada ou recusada) sem pagamento aprovado não devolvido; order pendente, aprovada ou resposta que não se entende → `422 HELD_INTENT_ORDER_NOT_FINAL`. Falha de transporte → `502 HELD_INTENT_CONSULTATION_FAILED`. Campo com cara de PAN ou fora do formato na resposta → `422` sem eco no log. O encerramento não grava `CANCEL_TERMINAL_OPERATION`: quem cancela a order pendente é o operador, no terminal, e tenta de novo. *Custo aceito:* a intenção Smart POS não se encerra enquanto o adquirente mantiver a order não final, e a `MISMATCH` com pagamento aprovado de outro valor fica sem caminho até a E31 (estorno pela order).

---

## Revisão de arquitetura

- **Veredito:** corrigido sem re-revisão (rodada 0: bloqueado por 2 Críticos), `revisor-arquitetura` em `opus` (`a6e2d1c428e74b88c`).
- **Correções aplicadas no plano:**
  - C1: o encerramento Smart POS exige consulta nova ao adquirente (D10) e só aceita toda order final sem pagamento aprovado; pendente ou aprovada → `422 HELD_INTENT_ORDER_NOT_FINAL`; o `CANCEL_TERMINAL_OPERATION` saiu.
  - C2: a prova (D4 e D5) só aceita execução com `source = PROVIDER`; o extrato CSV nunca prova dinheiro.
  - I1: a D5 é o complemento exato da D4 pelo predicado único `paysIntent`, com a consulta `itemsByOurReference` na Task 1 e o caso do `DUPLICATE` com o item `MATCHED` de outra intenção.
  - I2: `held` continua verdadeiro no encerramento com a transação que carrega dinheiro sem dono (D3), com o item gravado na resolução (D2); a decisão de política vai a "Decisões para o usuário" (já tomada pela opção do plano, revisável) e a E31 deve excluir as intenções com resolução.
  - I3: referência inexistente no corpo → `400 HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM`/`…_RUN`.
  - I4: `ORDER_NOT_RECORDED` consulta por `operationsByReference`, exatamente uma order que casa.
  - I5: a subseção da ARCHITECTURE passou para a Task 2; a Task 3 ficou em ~60 min e 4 arquivos, sem o pedido de cancelamento.
  - Menores aplicados: M1 (`resourceRef` `payments.payment-intent:<id>`, ação = `@Audited`), M2 (instante limitado), M3 (índices → `409`), M4 (`502` guardado, documentado), M5 (nota da permissão no handoff), M6 (`max(edge-tolerance, expiry-grace)`), M7 (arquivo da Task 2, `IDEMPOTENCY_KEY_REQUIRED`, critério da ARCHITECTURE; sem cancel), M8 (`403` antes da consulta externa).
- **Notas:** M9 (sem ADRs no repositório; julgado contra a ARCHITECTURE). Relatório: `.superpowers/sdd/2026-12-03-m7-pagamentos-fiscal-e29/plan-review.md`.

---

### Task 1: Núcleo, listagem e encerramento da intenção segura Pix

**Objetivo:** a tabela, a permissão, a listagem e o encerramento (D1 a D3, D5 a D9) funcionando ponta a ponta para o Pix, com o efeito na conta.

**Files (previstos):**
- Create: `src/main/resources/db/migration/payments/V2026_12_03_1200__create_held_intent_resolutions.sql`
- Create: `src/main/kotlin/com/zeny/hotel/payments/application/HeldIntentResolutions.kt` (serviço, tipos `HeldIntentView`, `HeldIntentResolutionView`, `HeldIntentAction`, `HeldReason`, porta `HeldIntentResolutionStore`, predicado `paysIntent`)
- Create: `src/main/kotlin/com/zeny/hotel/payments/infrastructure/HeldIntentResolutionPersistence.kt`
- Create: `src/main/kotlin/com/zeny/hotel/payments/web/HeldIntentsController.kt`
- Modify: `payments/PaymentsPermissions.kt`, `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`, `payments/application/Reconciliation.kt` + `payments/infrastructure/ReconciliationPersistence.kt` (consulta nova `itemsByOurReference`), `payments/infrastructure/PixChargePersistence.kt` (`held` pela D3), `api/openapi.yaml` (regenerado)
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentPixClosureTest.kt`, `HeldIntentResolutionMigrationTest.kt`, `HeldIntentResolutionAuthorizationTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldPixReceiptClosureTest.kt`

**Interfaces:**
- Produces: `HeldIntentResolutions.list(page: PageParams): CursorPage<HeldIntentView>`; `HeldIntentResolutions.close(intentId: PaymentIntentId, runId: UUID, reason: String, approvalToken: String?): HeldIntentResolutionView`; `HeldIntentResolutionStore.add(...)` e `HeldIntentResolutionStore.of(intentId): HeldIntentResolutionView?`; `ReconciliationStore.itemsByOurReference(runId: UUID, ourReference: String): List<ReconciliationItemView>` (todos os resultados, sem paginação: a referência é única por intenção); `paysIntent(item: ReconciliationItemView, intent, reference: String): Boolean` (D4, uma função só, usada pela D4 e pela D5); enum `HeldIntentAction { CONFIRMED, CLOSED }`; enum `HeldReason { AMOUNT_MISMATCH, DUPLICATE_END_TO_END_ID, MISMATCH, UNKNOWN_STATE, ORDER_NOT_RECORDED }`; função interna `heldReasonOf(intentId): HeldReason?` com um ramo por modo, que a Task 3 completa para o Smart POS.

**Critérios de aceite (cada um com o teste que o confere):**
1. Pix `AMOUNT_MISMATCH` e `DUPLICATE_END_TO_END_ID` aparecem em `GET /held-intents`; a não segura, a `SUCCEEDED` com divergência e a já resolvida não — `HeldIntentPixClosureTest.listShowsOnlyPendingHeldWithoutResolution`.
2. `AMOUNT_MISMATCH`: encerrar com a execução `PROVIDER` que cobre a validade e traz a transação do nosso `txid` com outro valor → `200`, intenção `FAILED` com `HELD_INTENT_CLOSED`, `PaymentFailed` no outbox, `reconciliation_item_id` = o item dessa transação, divergências intactas (mesma contagem e conteúdo antes e depois) — `closesAmountMismatchKeepingMoneyItem`.
3. `DUPLICATE_END_TO_END_ID` com o item `MATCHED` de outra intenção com o nosso `txid` e o mesmo valor → encerra (`200`, `reconciliation_item_id` nulo) — `closesDuplicateWhenTransactionPaysAnotherIntent`.
4. Encerrar com execução que não cobre a validade, de outro provedor, de extrato (`STATEMENT`), ou com item que satisfaz `paysIntent` → `422 HELD_INTENT_PROOF_MISMATCH`, nada gravado; execução inexistente → `400 HELD_INTENT_UNKNOWN_RECONCILIATION_RUN`; intenção inexistente → `404 PAYMENT_INTENT_NOT_FOUND` — `refusesClosureWithoutProof` (seis casos).
5. Intenção não segura ou já final → `422 PAYMENT_INTENT_NOT_HELD`; segunda resolução → `409 PAYMENT_INTENT_ALREADY_RESOLVED`; duas em paralelo → uma `200`, outra `409`, um só evento — `refusesNotHeldAndSecondResolution`, `concurrentClosuresOnlyOneWins`.
6. Financeiro (só `RECONCILIATION_MANAGE`) sem token → `403 APPROVAL_REQUIRED`; com token de Gerente → `200`, `approved_by` gravado e a aprovação na trilha `payments.held-intent.close`; sem `RECONCILIATION_MANAGE` → `403 PERMISSION_DENIED`; recusa por regra não consome o token (o mesmo token vale depois) — `HeldIntentResolutionAuthorizationTest`.
7. Motivo vazio/espaços, 501 caracteres ou com PAN → `400` sem eco; sem `Idempotency-Key` → `400 IDEMPOTENCY_KEY_REQUIRED`; repetição com a mesma chave → mesma resposta, sem segunda resolução — `HeldIntentPixClosureTest.reasonAndIdempotency`.
8. Migração: `UPDATE`/`DELETE` recusados; `intent_id` único; `CHECK` de `action` e `hold_reason` — `HeldIntentResolutionMigrationTest`.
9. Conta: o pedido de recebimento Pix com a intenção segura segura o acerto (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS`) e mostra `held = true`; depois do encerramento do `AMOUNT_MISMATCH`, `chargeStatus = FAILED`, `held = true` (D3, o aviso do dinheiro) e o acerto segue; depois do encerramento do `DUPLICATE` do critério 3, `held = false` — `HeldPixReceiptClosureTest`.
10. `./gradlew checkOpenApi` verde com o contrato regenerado; `ModularityTest` e `CardNumberGuardArchitectureTest` verdes.

**Áreas tocadas:** `payments` (application, infrastructure, web), migração `payments`, `api/openapi.yaml`, testes de `payments` e `billing`.
**Tamanho:** ~60 min; 10 arquivos de produção (+ `openapi.yaml`).
**Depende de:** nenhuma.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.billing.HeldPixReceiptClosureTest' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.architecture.*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.

---

### Task 2: Confirmação da intenção segura Pix pela prova da conciliação, e a ARCHITECTURE

**Objetivo:** confirmar (D4, D6, D7) a intenção segura Pix com o item da conciliação, o recebimento entrar na conta pelo `PaymentSucceeded`, e a subseção da ARCHITECTURE com o contrato inteiro (D1 a D10, os dois modos).

**Files (previstos):**
- Modify: `payments/application/HeldIntentResolutions.kt` (`confirm`), `payments/web/HeldIntentsController.kt` (`POST …/confirmation`), `payments/application/PaymentIntentService.kt` (operação interna de confirmar por prova: `markSucceeded` e o `PaymentSucceeded`, sem a regra de divergência de `PaymentConfirmations.confirm`), `docs/ARCHITECTURE.md`, `api/openapi.yaml`
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentPixConfirmationTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldPixReceiptConfirmationTest.kt`

**Interfaces:**
- Consumes: `HeldIntentResolutions`, `HeldIntentResolutionStore`, `HeldReason`, `paysIntent` (Task 1); `ReconciliationStore.item(itemId)` e `run(runId)` (E05).
- Produces: `HeldIntentResolutions.confirm(intentId: PaymentIntentId, itemId: UUID, reason: String, approvalToken: String?): HeldIntentResolutionView`, com um ramo por modo que a Task 3 completa para o Smart POS.

**Critérios de aceite:**
1. `DUPLICATE_END_TO_END_ID` com o item `TRANSACTION_WITHOUT_PAYMENT` de execução `PROVIDER`, `txid` igual, valor igual e `endToEndId` que não paga outra intenção → `200`, intenção `SUCCEEDED` com esse `endToEndId` e `succeededAt = providerOccurredAt` limitado a `[createdAt, agora]` (um caso com `providerOccurredAt` antes da criação), `PaymentSucceeded` no outbox, trilha `payments.held-intent.confirm` sem o `endToEndId` — `HeldIntentPixConfirmationTest.confirmsWithMatchingItem`.
2. Item de outra intenção (`txid` diferente), valor diferente por R$ 0,01, `endToEndId` de outra intenção `SUCCEEDED`, item de outro provedor, item de execução `STATEMENT` → `422 HELD_INTENT_PROOF_MISMATCH`, nada gravado, token não consumido; item inexistente → `400 HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM` — `refusesConfirmationWithoutProof` (seis casos).
3. Confirmação × encerramento em paralelo na mesma intenção: um vence, o outro `409`; um só evento; a corrida no índice do `endToEndId` com outra intenção → `409`, nunca `500` — `confirmationRacesClosure`, `endToEndIdRaceIsConflict`.
4. Conta: com turno aberto do operador da cobrança, o pedido passa a `RECORDED` e o pagamento entra no turno (H4); sem turno, `UNALLOCATED`; `held = false`; o acerto deixa de ser segurado — `HeldPixReceiptConfirmationTest`.
5. ARCHITECTURE §12.2: subseção "Intenção segura de venda (M7 E29)" com D1 a D10 e os custos aceitos (o dinheiro do Pix encerrado fica como item da conciliação até a devolução por fora; o `502` guardado pela `Idempotency-Key`; o Smart POS não se encerra com a order não final; a `MISMATCH` com pagamento aprovado de outro valor fica para a E31; o modelo Gerente editado não recebe a permissão); nos "Custos aceitos" da E18 (a) e no "Intenção segurada por divergência" do Pix, "até a conciliação (E05)" passa a apontar para a resolução da E29 — conferido por `grep -n 'Intenção segura de venda (M7 E29)' docs/ARCHITECTURE.md` e pela revisão final.

**Áreas tocadas:** `payments` (application, web), `docs/ARCHITECTURE.md`, `api/openapi.yaml`, testes de `payments` e `billing`.
**Tamanho:** ~45 min; 4 arquivos de produção (+ ARCHITECTURE).
**Depende de:** Task 1.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.billing.HeldPix*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.

---

### Task 3: Intenção segura Smart POS: confirmar e encerrar com a consulta nova

**Objetivo:** as duas ações para o Smart POS (`MISMATCH`, `UNKNOWN_STATE`, `ORDER_NOT_RECORDED`) com a consulta nova ao adquirente da D10: a venda gravada pelos dados da consulta na confirmação, e o encerramento só com toda order final sem pagamento aprovado.

**Decisões próprias:**
- **Confirmar (D4 + D10):** a consulta (fora de transação) precede a escrita; grava a `card_transaction` pelo mesmo caminho do aprovado da `TerminalOperationChecks` (bandeira, 4 últimos, autorização e NSU vindos da consulta, nunca do item) e a confirmação por prova da Task 2; a transação relê a intenção e a resolução (D6). A corrida no índice `card_transaction (provider_payment_id, kind)` → `409`.
- **Encerrar (D5 + D10):** com a prova da execução e a consulta que acha toda order final sem pagamento aprovado não devolvido, `markFailed(HELD_INTENT_CLOSED)`; nenhum pedido ao provedor é gravado.

**Files (previstos):**
- Modify: `payments/application/HeldIntentResolutions.kt`, `payments/application/TerminalOperationChecks.kt` (expor o registro do aprovado para reuso, sem mudar o comportamento da verificação), `payments/infrastructure/TerminalOperationPersistence.kt` e `payments/infrastructure/PaymentsPersistence.kt` (`held` pela D3), `api/openapi.yaml` (se mudar)
- Test: `src/test/kotlin/com/zeny/hotel/payments/HeldIntentSmartPosTest.kt`; `src/test/kotlin/com/zeny/hotel/billing/HeldSmartPosReceiptTest.kt`

**Interfaces:**
- Consumes: `HeldIntentResolutions.confirm`/`close`, `HeldReason`, `paysIntent` (Tasks 1 e 2); `TerminalProvider.operation` e `TerminalProvider.operationsByReference` (`PaymentProviders.kt`); `FakePspTestServer` para as orders.
- Produces: nenhuma interface nova para outra fatia.

**Critérios de aceite:**
1. Cada um dos três motivos aparece na listagem; `UNKNOWN_STATE` (com a order gravada, por `operation`) e `ORDER_NOT_RECORDED` (sem a order gravada, por `operationsByReference`, exatamente uma order que casa) com a order aprovada no `FAKE_PSP` e o item que casa → confirmação `200`, `card_transaction` `RECORDED` com os dados da consulta, intenção `SUCCEEDED`, `PaymentSucceeded` — `HeldIntentSmartPosTest.confirmsUnknownStateAndOrderNotRecorded`.
2. `MISMATCH` (order de outro valor) com item que casa pela referência mas consulta que não casa, e `ORDER_NOT_RECORDED` com duas orders ou nenhuma → `422 HELD_INTENT_PROOF_MISMATCH`, nada gravado; falha de consulta (WireMock 500 ou timeout) → `502 HELD_INTENT_CONSULTATION_FAILED`, nada gravado — `refusesConfirmationWhenOrderDoesNotMatch`, `consultationFailureWritesNothing`.
3. Encerramento com toda order cancelada ou expirada → `200`, intenção `FAILED`, nenhum pedido ao provedor gravado; com a order pendente ou com a order aprovada que casa → `422 HELD_INTENT_ORDER_NOT_FINAL`, nada gravado — `closesOnlyWithFinalOrders`.
4. Resposta da consulta com cara de PAN no id, ou campo fora do formato → `422` sem gravar e sem eco no log — `consultationWithPanLikeIdIsRefused`.
5. Quem tem só `RECONCILIATION_MANAGE`, sem token → `403 APPROVAL_REQUIRED` sem nenhuma chamada ao WireMock (D7) — `noProviderCallBeforeApproval`.
6. Conta: o pedido de recebimento Smart POS com a intenção segura segura o acerto e mostra `card.held = true`; confirmada → `RECORDED` (ou `UNALLOCATED`) e `held = false`; encerrada → `held = false`, `chargeStatus = FAILED`, acerto liberado — `HeldSmartPosReceiptTest`.

**Áreas tocadas:** `payments` (application, infrastructure), testes de `payments` e `billing`.
**Tamanho:** ~60 min; 4 arquivos de produção.
**Depende de:** Task 1, Task 2.
**Verificação da tarefa:** `timeout 1200 ./gradlew test --no-daemon --tests 'com.zeny.hotel.payments.HeldIntent*' --tests 'com.zeny.hotel.payments.Terminal*' --tests 'com.zeny.hotel.billing.Held*'` e `timeout 1200 ./gradlew checkOpenApi lint --no-daemon`.
