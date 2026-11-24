# E16 do M7 — Devolução Pix no provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** pedir pela `PaymentsApi` a devolução de um Pix confirmado, enviá-la ao provedor da intenção, acompanhar a situação dela pela consulta (job com cadência) e publicar o resultado, confirmada ou recusada, pelo outbox; uma observação contrária a uma devolução já em estado final vira divergência. O reembolso na conta é da E17 (H12).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E16", H11, H12, "Restrições e invariantes" e os handoffs da E01 (devoluções), da E14 (pedidos ao provedor) e da E02 (verificação pela consulta). SPEC §5.11 (RF-PAG-01, devolução; RF-PAG-06), §8.2.8, §8.3; RN-03. ARCHITECTURE §3.1, §11, §12 (resultado incerto), §12.1 (D8, porta por capacidades), §12.2 (pedidos de escrita; "Cobrança Pix: confirmação, polling e expiração") e §13. `docs/payments/provider-port-matrix.md`. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (parte `payments`), `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Schemas, migrações e views de relatório`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Testes de integração` e as capturas pendentes `… m7-pagamentos-fiscal E01`, `… E14`, `… E02` e `… E15`. Código-modelo, todo no `payments`: `application/PaymentRefunds.kt` (`request`, `confirm`, `fail`), `domain/PaymentRefund.kt`, `application/PaymentRequests.kt` (`enqueueRefund`), `application/ProviderRequestHandlers.kt` (`RefundRequestHandler`), `application/PaymentRequestSender.kt`, `application/PaymentPixCharges.kt` (`start`/`send`/leitura da cobrança), `application/PixChargeChecks.kt` e `infrastructure/PixChargePersistence.kt` (verificação pela consulta, cadência, isolamento por item), `infrastructure/PixChecksJob.kt`, `domain/ConfirmationDiscrepancy.kt` e `application/PaymentConfirmations.kt` (divergências deduplicadas), `infrastructure/fake/` (`FAKE_PSP`: `PUT`/`GET /pix/{e2eid}/devolucao/{id}`), a migração `payments/V2026_11_21_1000__add_payment_lifecycle_refunds_and_discrepancies.sql` (tabela `payments.refund` e os triggers dela) e os testes `PaymentPixChargesTest`, `PixChecksJobTest`, `PixConfirmationConcurrencyTest`, `PaymentRequestSendGapsTest`.

**Architecture:** tudo no `payments`; nenhuma aresta nova (`shared`, `notifications`); nenhum endpoint HTTP novo (quem expõe o reembolso é o `billing`, na E17).
- `PaymentRefundOrders` (novo, `application`): `request` cria a devolução (`PaymentRefunds.request`), a linha de cadência e o pedido `REFUND` (`PaymentRequests.enqueueRefund`) na transação de quem chama; `send` (fora de transação) envia e relê. O `PaymentIntentService` (implementação da `PaymentsApi`) delega, como na cobrança Pix.
- Verificação: uma função única `RefundChecks.check(refundId)`, fora de transação, consulta `refunds(provedor da intenção).refundStatus` e aplica o resultado por `PaymentRefunds.apply`. O job `payments-refund-checks` (ShedLock) a dispara pela cadência.
- A recusa publica `PaymentRefundFailed` pelo outbox, como o `PaymentRefunded` da confirmação.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, WireMock e Testcontainers nos testes.

**Riscos:**
- **cálculo de valor monetário:** valor da devolução contra o disponível (confirmado menos pedidas e confirmadas); valor observado no provedor contra o da devolução (Tasks 1 e 2).
- **concorrência:** duas devoluções simultâneas da mesma intenção; duas verificações simultâneas da mesma devolução; verificação × envio do pedido (job da E14) × encerramento manual do pedido (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.refund_check`; coluna e índices novos em `payments.confirmation_discrepancy`, que é *append-only* e já tem linhas (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** resposta da consulta da devolução no provedor (situação desconhecida, id ou valor que não casam, `rtrId` fora do padrão) (Task 2).
- **dado pessoal ou segredo:** nenhum dado novo; a regra de não levar texto do provedor a log, trilha nem evento vale para o motivo da recusa (Task 2).

## Global Constraints

- Resultado incerto (§12): dinheiro nunca é reenviado às cegas; a devolução usa a referência idempotente do servidor (`payments.refund.reference`, `[a-z]{32}`) em toda tentativa; o envio e a conciliação seguem a E14 sem mudança.
- Toda chamada ao provedor fora de transação do banco: `PaymentRefundOrders.send` e `RefundChecks.check` recusam transação ativa; quem chama `request` numa transação chama `send` depois que ela retorna (nunca num `afterCommit`).
- A devolução vai sempre pelo provedor **da intenção** (`PaymentProviders.refunds(intent.provider)`), nunca pela seleção vigente (RF-PAG-06).
- Travas: intenção antes da devolução, em todo caminho (`PaymentRefunds.locked`); confirmação e recusa idempotentes; um evento por transição.
- RN-03: devolução e divergência nunca são apagadas; `confirmation_discrepancy` segue *append-only*; a intenção não muda com a devolução.
- Nenhum texto do provedor em log, trilha, exceção, evento nem tabela: o motivo da recusa é um código estável do servidor (`[A-Z][A-Z0-9_]{0,39}`).
- `payments` não chama `billing`; `notifications` não escuta `payments`.
- Eventos pelo outbox, na transação da transição; sem dado de cartão nem de pessoa.
- Auditoria: escrita `@Transactional` pública com `@Audited` (inclusive ação de sistema); retrato sem referência do provedor.
- Migrações na pasta `payments`, versões posteriores a `V2026_11_24_1100`; tabela *append-only* tem `REVOKE UPDATE, DELETE, TRUNCATE` e consta em `AppendOnlyTables`.
- A readiness não depende do provedor; sem `HealthIndicator` novo.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Duas verificações da mesma devolução ao mesmo tempo:** um `PaymentRefunded` (ou um `PaymentRefundFailed`), nenhum `500`. Teste concorrente na Task 2.
2. **Devolução cujo pedido nunca saiu:** provedor sem conexão, pedido `FAILED` ou encerrado à mão; o valor não fica preso para sempre sem ninguém ver, e nada é recusado sem prova de que não saiu. Task 2.
3. **Resposta do provedor que não casa:** outro id, outro valor, situação desconhecida, `404`; nada é confirmado nem recusado, e a cadência segue. Task 2.
4. **Devolução parcial repetida até o total e além:** soma das pedidas e confirmadas nunca passa do confirmado; a recusada devolve o valor ao disponível. Task 1.
5. **Intenção que não pode ser devolvida:** `MANUAL` (sem capacidade de devolução), `PENDING`, `FAILED`, `EXPIRED`, inexistente; cada caso com o `code` certo e nada gravado. Task 1.

## Decisões do plano

- **D1 — pedir e enviar** (`payments/application/PaymentRefundOrders.kt`):
  - `request(intentId, amount): RefundView` — `@Transactional`: intenção inexistente → `IllegalArgumentException` (erro de programação, como hoje); provedor da intenção sem `RefundProvider` (`MANUAL`) → `422 PAYMENT_REFUND_NOT_SUPPORTED`; intenção que não está `SUCCEEDED` → `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; acima do disponível → `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`. As duas primeiras recusas ficam no `PaymentRefundOrders`, antes de chamar `PaymentRefunds.request`: `SUCCEEDED` é estado final, então a leitura sem trava é estável; o `PaymentRefunds.request`, o domínio e o banco não mudam e continuam recusando por dentro (defesa), e pela `PaymentsApi` o `EXCEEDS` deixa de aparecer para "intenção não confirmada" (nota da E01). Cria a devolução (`PaymentRefunds.request`, já auditado), a linha de cadência (D4) e o pedido `REFUND` (`PaymentRequests.enqueueRefund`). Provedor sem conexão **não** recusa: o pedido fica na fila, como a E14 define.
  - `send(refundId): RefundView` — fora de transação: `PaymentRequestSender.send(requestId)` e relê.
  - `PaymentsApi` ganha `requestRefund(intentId: PaymentIntentId, amount: Money): RefundView`, `sendRefund(refundId: UUID): RefundView` e `refund(refundId: UUID): RefundView?` (sem conferir permissão, como o resto da `PaymentsApi`; o `billing` confere na E17).
  - `RefundView`: `refundId`, `intentId`, `amount`, `status` (`REQUESTED`, `SUCCEEDED`, `FAILED`), `requestStatus` (situação do envio, o mesmo tipo da cobrança), `failureCode?`, `requestedAt`, `settledAt?`.
- **D2 — evento de recusa** (`payments/PaymentsEvents.kt`): `PaymentRefundFailed(intentId, refundId, purpose, targetType, targetId, amount, code)`, publicado por `PaymentRefunds.fail` na transação em que a devolução passa a `FAILED` (uma vez). Exigido pela E17: o `billing` precisa saber que o pedido de reembolso terminou sem linha na conta. O `PaymentRefunded` não muda.
- **D3 — aplicar a observação do provedor** (`PaymentRefunds.apply(refundId, observed: RefundObservation, now): RefundOutcome`, `@Transactional`, `@Audited payments.refund.apply`): trava intenção e devolução; `Refunded` numa `REQUESTED` → confirma (como `confirm`); `NotDone` numa `REQUESTED` → recusa com o código `PROVIDER_NOT_DONE`; a mesma observação numa devolução já nesse estado → `Unchanged`, sem evento nem trilha nova; observação **contrária** ao estado final (`Refunded` numa `FAILED`; `NotDone` numa `SUCCEEDED`) → grava divergência e devolve `Discrepancy`, sem exceção, sem evento e sem mudar a devolução. `confirm` e `fail` continuam para os chamadores atuais.
  - Divergência na tabela existente `payments.confirmation_discrepancy`, com dois tipos novos (`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`) e a coluna nova `refund_id` (nula nas linhas da cobrança, obrigatória nos dois tipos novos, por `CHECK`); o valor observado é o da devolução e o `endToEndId`, o da intenção. Deduplicada por devolução e tipo (índice único parcial em `(refund_id, kind)`); o índice único existente (`confirmation_discrepancy_observation_uk`) passa a valer só para as linhas sem `refund_id`, para duas devoluções da mesma intenção não se chocarem. Os tipos novos **não** entram em `HOLDING_PENDING`. *Alternativa descartada:* tabela nova `refund_discrepancy`, que daria à conciliação (E05) duas fontes para o mesmo conceito.
- **D4 — verificação pela consulta** (`payments/application/RefundChecks.kt`, cadência em `payments.refund_check`: `refund_id` PK/FK, `next_check_at`, `checks`; mutável, sem dado do provedor):
  - `check(refundId): RefundCheckOutcome` (`Confirmed`, `Failed`, `StillProcessing`, `Unchanged`, `Discrepancy`, `QueryFailed`, `NotApplicable`) — fora de transação. Só consulta devolução `REQUESTED`:
    - pedido `SENT`: `refunds(provedor da intenção).refundStatus(endToEndId, reference)`; só aceita resposta com o nosso id e o valor da devolução (senão `QueryFailed`, nada aplicado); `REFUNDED`/`NOT_DONE` → `apply`; `PROCESSING` → `StillProcessing`;
    - pedido `PENDING` ou `FAILED` (ainda na fila, ou parado à espera de `retry`/`dismiss`): nada a consultar; a cadência anda (o alerta e a visibilidade são os da E14);
    - pedido `DISMISSED` **sem** marca de escrita em curso (prova de que nada saiu): recusa a devolução com o código `REQUEST_DISMISSED`, sem consultar, numa transação que trava antes a linha do pedido e confere que ele continua sem marca;
    - pedido `DISMISSED` **com** marca: consulta; `404` do recurso (com o ambiente da marca igual ao da conexão vigente, como na expiração da E02) prova que não existe → recusa com `REQUEST_DISMISSED`; achada → aplica; outra falha → espera.
  - Falha da consulta → log só com a falha estável; nada gravado na devolução; a cadência segue.
  - Cadência: criada no `request` com `next_check_at = now + 30 s`; depois de cada verificação, `checks + 1` e `next_check_at = now + max(30 s, min(idade/10, 30 min))`, a mesma fórmula da cobrança; devolução em estado final sai da seleção.
- **D5 — job** (`payments/infrastructure/RefundChecksJob.kt`): `payments-refund-checks`, `@SchedulerLock(lockAtMostFor = "PT30M")`, `zeny.payments.refunds.checks.interval` (`PT1M`), `initial-delay` (`PT1M`), `batch-size` (50); as devidas por `next_check_at`, as mais atrasadas primeiro; isolado por devolução (uma exceção vai ao log só com as classes e adia a dela pelo prazo máximo).
- **D6 — documentação:** ARCHITECTURE §12.2, subseção nova "Devolução Pix: pedido, verificação e divergências (M7 E16)" (D1 a D5, com a alternativa da D3 e o custo aceito: devolução com pedido `FAILED` fica `REQUESTED`, segurando o valor, até `retry` ou `dismiss`); §13 (job novo); `docs/payments/provider-port-matrix.md` se a linha da devolução mudar.

---

### Task 1: Devolução pela `PaymentsApi`: pedir, enviar, ler, códigos de erro e evento de recusa

**Objetivo:** implementar D1 e D2, e criar a tabela de cadência (a linha é gravada aqui; quem a usa é a Task 2).

**Áreas tocadas:**
- novo `payments/application/PaymentRefundOrders.kt` (`request`, `send`, `refund`, `RefundView`);
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsEvents.kt` (`PaymentRefundFailed`), `payments/PaymentsErrorCodes.kt`;
- `payments/application/PaymentRefunds.kt` (`fail` publica o evento);
- novo `payments/infrastructure/RefundCheckPersistence.kt` (a linha de cadência: `RefundCheckStore.add`);
- migração nova `payments/V2026_11_24_1200__create_refund_checks.sql`;
- testes.

**Tamanho:** ~50 min; 7 arquivos de produção, mais a migração.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentRefunds.request`, `PaymentRequests.enqueueRefund`, `PaymentRequestSender.send`, `PaymentProviders.refunds(code)`, `PaymentIntentStore`, `PaymentRefundStore`.
- Produz: `PaymentsApi.requestRefund(intentId: PaymentIntentId, amount: Money): RefundView`, `sendRefund(refundId: UUID): RefundView`, `refund(refundId: UUID): RefundView?`; `PaymentRefundFailed`; `RefundCheckStore` (`add`, e na Task 2 `due`, `record`); `PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED` e `PAYMENT_REFUND_INTENT_NOT_CONFIRMED`.

**Critérios de aceite:**
- `requestRefund` + `sendRefund` de uma intenção Pix confirmada pelo `FAKE_PSP` (WireMock) fazem um único `PUT /pix/{e2eid}/devolucao/{id}` com a referência da devolução e o valor; a devolução fica `REQUESTED` com o pedido `SENT`; a linha de cadência nasce com `next_check_at = now + 30 s`; repetir o `sendRefund` não faz outro `PUT`. Teste: `PaymentRefundOrdersTest` (`@IntegrationTest`).
- Devoluções parciais até o total passam; a que passa do disponível → `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`; duas simultâneas que juntas passam → uma passa e a outra recebe o `422` (Review Focus 4). Teste no `PaymentRefundOrdersTest`.
- Intenção `MANUAL` → `422 PAYMENT_REFUND_NOT_SUPPORTED`; `PENDING`, `FAILED` e `EXPIRED` → `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; em todos, nenhuma devolução, pedido nem linha de cadência gravados e nenhuma chamada ao provedor (Review Focus 5). Teste no `PaymentRefundOrdersTest`.
- Provedor sem conexão: `requestRefund` grava e `sendRefund` devolve a devolução `REQUESTED` com o pedido `PENDING`, sem exceção; `sendRefund` dentro de transação → `IllegalStateException`. Teste no `PaymentRefundOrdersTest`.
- `PaymentRefunds.fail` publica um `PaymentRefundFailed` com o código, uma vez (repetido, nenhum evento); a devolução recusada devolve o valor ao disponível. Teste no teste existente das devoluções ou no `PaymentRefundOrdersTest`.
- `payments.refund_check`: FK para a devolução, privilégios do papel da aplicação. Teste de migração do `payments`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Verificação da devolução pela consulta, job com cadência, divergências e documentação

**Objetivo:** implementar D3, D4, D5 e D6.

**Áreas tocadas:**
- novos `payments/application/RefundChecks.kt` (`check`, `checkDue`), `payments/infrastructure/RefundChecksJob.kt`;
- `payments/application/PaymentRefunds.kt` (`apply`), `payments/domain/ConfirmationDiscrepancy.kt` (tipos novos e `refundId`), `payments/application/PaymentConfirmations.kt` e `payments/infrastructure/PaymentsPersistence.kt` (gravação e leitura da divergência com `refund_id`);
- `payments/infrastructure/RefundCheckPersistence.kt` (`due`, `record`), `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.refunds.checks.*`), `payments/application/PaymentsAudit.kt`;
- migração nova `payments/V2026_11_24_1300__add_refund_discrepancies.sql`;
- `docs/ARCHITECTURE.md` §12.2 e §13; `docs/payments/provider-port-matrix.md` se preciso;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração e os documentos.

**Depende de:** Task 1 (`RefundCheckStore`, a linha de cadência gravada no `request`, `PaymentRefundFailed`).

**Interfaces:**
- Consome: `PaymentProviders.refunds(code).refundStatus`, `PaymentRefundStore`, `PaymentProviderRequestStore`, `RefundCheckStore`, `PaymentProviderConnectionSource`.
- Produz: `PaymentRefunds.apply(refundId: UUID, observed: RefundObservation, now: Instant): RefundOutcome`; `RefundChecks.check(refundId: UUID): RefundCheckOutcome`; `RefundChecks.checkDue(): RefundCheckRun`; `RefundChecksJob.run()` com `LOCK_NAME = "payments-refund-checks"`.

**Critérios de aceite:**
- Devolução `DEVOLVIDO` no `FAKE_PSP` → o job a confirma, com um `PaymentRefunded` (com o total devolvido da intenção); `NAO_REALIZADO` → `FAILED` com o código `PROVIDER_NOT_DONE`, um `PaymentRefundFailed` e o valor de volta ao disponível; `EM_PROCESSAMENTO` → segue `REQUESTED` e a cadência anda (`checks + 1`, próxima pela fórmula). Teste: `RefundChecksJobTest` (`@IntegrationTest`, relógio controlado).
- Duas verificações simultâneas da mesma devolução `DEVOLVIDO` (barreira) → um `PaymentRefunded`, nenhum erro (Review Focus 1). Teste: `RefundCheckConcurrencyTest`.
- Observação contrária ao estado final (`Refunded` numa `FAILED`; `NotDone` numa `SUCCEEDED`) → divergência `REFUNDED_AFTER_FAILURE` ou `NOT_DONE_AFTER_SUCCESS` com `refund_id`, sem exceção, sem evento e sem mudar a devolução; repetida, não grava outra; duas devoluções da mesma intenção têm cada uma a sua. Teste: `PaymentRefundApplyTest`.
- Pedido nunca enviado (Review Focus 2): `PENDING` e `FAILED` → nada consultado, devolução segue `REQUESTED`; `DISMISSED` sem marca → `FAILED` com `REQUEST_DISMISSED` e evento, sem consulta; `DISMISSED` com marca → consulta: `404` recusa, achada aplica, outra falha espera; com a marca de outro ambiente, nada é consultado nem recusado. Teste: `RefundChecksTest`.
- Resposta que não casa (Review Focus 3): outro id, outro valor, situação desconhecida, `rtrId` fora do padrão → `QueryFailed`, nada aplicado, nada do corpo no log. Teste no `RefundChecksTest`.
- Mais devoluções devidas que o lote → as mais atrasadas primeiro e nenhuma fica sem vez; uma exceção numa não para as outras. Teste no `RefundChecksJobTest`.
- Migração: os tipos novos aceitos pelo `CHECK` de `kind`; `refund_id` obrigatório neles e nulo nos antigos; os dois índices únicos como na D3, aplicados sobre as linhas existentes; a tabela segue *append-only*; as listas de tipos em Kotlin e em SQL continuam amarradas pelo teste existente. Teste no `PaymentsMigrationTest`.
- ARCHITECTURE §12.2 e §13 escritas (D6).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E17:** o `billing` chama `requestRefund` na transação dele e `sendRefund` depois que ela retorna; escuta `PaymentRefunded` (registra a linha de reembolso) e `PaymentRefundFailed` (encerra o pedido de reembolso); a devolução com pedido `FAILED` ao provedor fica `REQUESTED` até `retry` ou `dismiss` (mostrar ao operador).
- **E05:** as divergências de devolução (`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`) ficam na mesma tabela das de cobrança, com `refund_id`.
- **E09:** confirmar no PSP real o que a consulta devolve para devolução inexistente (`404` do recurso como prova) e o prazo do `EM_PROCESSAMENTO`.
- **E12:** métricas das verificações de devolução (§16), junto com as de cobrança adiadas na E02.
