# E16 do M7 — Devolução Pix no provedor: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** pedir pela `PaymentsApi` a devolução de um Pix confirmado, enviá-la ao provedor da intenção, acompanhar a situação dela pela consulta (job com cadência) e publicar o resultado, confirmada ou recusada, pelo outbox; uma observação contrária a uma devolução já em estado final vira divergência. O reembolso na conta é da E17 (H12).

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E16", H11, H12, "Restrições e invariantes" e os handoffs da E01 (devoluções), da E14 (pedidos ao provedor) e da E02 (verificação pela consulta). SPEC §5.11 (RF-PAG-01, devolução; RF-PAG-06), §8.2.8, §8.3; RN-03. ARCHITECTURE §3.1, §11, §12 (resultado incerto), §12.1 (D8, porta por capacidades), §12.2 (pedidos de escrita; "Cobrança Pix: confirmação, polling e expiração") e §13. `docs/payments/provider-port-matrix.md`. Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (parte `payments`), `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Schemas, migrações e views de relatório`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Testes de integração` e as capturas pendentes `… m7-pagamentos-fiscal E01`, `… E14`, `… E02` e `… E15`. Código-modelo, todo no `payments`: `application/PaymentRefunds.kt` (`request`, `confirm`, `fail`), `domain/PaymentRefund.kt`, `application/PaymentRequests.kt` (`enqueueRefund`), `application/ProviderRequestHandlers.kt` (`RefundRequestHandler`), `application/PaymentRequestSender.kt`, `application/PaymentPixCharges.kt` (`start`/`send`/leitura da cobrança), `application/PixChargeChecks.kt` e `infrastructure/PixChargePersistence.kt` (verificação pela consulta, cadência, isolamento por item, expiração de pedido nunca enviado), `infrastructure/PixChecksJob.kt`, `domain/ConfirmationDiscrepancy.kt` e `application/PaymentConfirmations.kt` (divergências deduplicadas), `infrastructure/fake/` (`FAKE_PSP`: `PUT`/`GET /pix/{e2eid}/devolucao/{id}`), a migração `payments/V2026_11_21_1000__add_payment_lifecycle_refunds_and_discrepancies.sql` (tabela `payments.refund` e os triggers dela) e os testes `PaymentPixChargesTest`, `PixChecksJobTest`, `PixConfirmationConcurrencyTest`, `PaymentRequestSendGapsTest`, `PaymentRefundsTest`.

**Architecture:** tudo no `payments`; nenhuma aresta nova (`shared`, `notifications`); nenhum endpoint HTTP novo (quem expõe o reembolso é o `billing`, na E17).
- `PaymentRefundOrders` (novo, `application`): `request` cria a devolução (`PaymentRefunds.request`), a linha de cadência e o pedido `REFUND` (`PaymentRequests.enqueueRefund`) na transação de quem chama; `send` (fora de transação) envia e relê. O `PaymentIntentService` (implementação da `PaymentsApi`) delega, como na cobrança Pix.
- Verificação: uma função única `RefundChecks.check(refundId)`, fora de transação, consulta `refunds(provedor da intenção).refundStatus` e aplica o resultado por `PaymentRefunds.apply`. O job `payments-refund-checks` (ShedLock) a dispara pela cadência.
- A recusa publica `PaymentRefundFailed` pelo outbox, como o `PaymentRefunded` da confirmação.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, WireMock e Testcontainers nos testes.

**Riscos:**
- **cálculo de valor monetário:** valor da devolução contra o disponível (confirmado menos pedidas e confirmadas); valor observado no provedor contra o da devolução (Tasks 1 e 2).
- **concorrência:** duas devoluções simultâneas da mesma intenção; duas verificações simultâneas da mesma devolução; verificação × envio do pedido (job da E14) × encerramento manual do pedido; recusa de devolução nunca enviada × envio (Tasks 1 e 2).
- **migração ou escrita destrutiva de dados:** tabela nova `payments.refund_check`; coluna e índices novos em `payments.confirmation_discrepancy`, que é *append-only* e já tem linhas (Task 1).
- **parsing de entrada externa não confiável:** resposta da consulta da devolução no provedor (situação desconhecida, id ou valor que não casam, `rtrId` fora do padrão) (Task 2).
- **dado pessoal ou segredo:** nenhum dado novo; a regra de não levar texto do provedor a log, trilha nem evento vale para o motivo da recusa (Tasks 1 e 2).

## Global Constraints

- Resultado incerto (§12): dinheiro nunca é reenviado às cegas; a devolução usa a referência idempotente do servidor (`payments.refund.reference`, `[a-z]{32}`) em toda tentativa; o envio e a conciliação seguem a E14 sem mudança.
- Toda chamada ao provedor fora de transação do banco: `PaymentRefundOrders.send` e `RefundChecks.check` recusam transação ativa; quem chama `request` numa transação chama `send` depois que ela retorna (nunca num `afterCommit`).
- A devolução vai sempre pelo provedor **da intenção** (`PaymentProviders.refunds(intent.provider)`), nunca pela seleção vigente (RF-PAG-06).
- Travas: intenção antes da devolução, em todo caminho (`PaymentRefunds.locked`); quando o pedido ao provedor entra, ele é travado **antes** da intenção (a ordem do envio da E14, que grava o pedido e depois toca a devolução); confirmação e recusa idempotentes; um evento por transição.
- Nada é recusado sem prova de que não saiu: a devolução só é recusada localmente com o pedido sem marca de escrita em curso, conferido sob a trava dele, ou com o `404` do recurso na consulta.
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
2. **Devolução cujo pedido nunca saiu:** provedor sem conexão no pedido (recusado na hora), provedor desligado depois (recusada depois do prazo, com prova de que nada saiu), pedido `FAILED` (espera `retry` ou `dismiss`, visível) ou encerrado à mão; nada é recusado sem prova de que não saiu. Tasks 1 e 2.
3. **Resposta do provedor que não casa:** outro id, outro valor, situação desconhecida, `404`; nada é confirmado nem recusado, e a cadência segue. Task 2.
4. **Devolução parcial repetida até o total e além:** soma das pedidas e confirmadas nunca passa do confirmado; a recusada devolve o valor ao disponível. Task 1.
5. **Intenção que não pode ser devolvida:** `MANUAL` ou sem `endToEndId` (sem devolução de Pix), `PENDING`, `FAILED`, `EXPIRED`, provedor sem conexão; cada caso com o `code` certo e nada gravado. Task 1.

## Decisões do plano

- **D1 — pedir e enviar** (`payments/application/PaymentRefundOrders.kt`). A devolução desta API é a de **um Pix recebido** (o `RefundProvider` devolve pelo `endToEndId`); o estorno de cartão é outro contrato (E03 e E04).
  - `request(intentId, amount): RefundView` — `@Transactional`, `@Audited payments.refund.order`. Recusas, nesta ordem, todas antes de gravar: intenção inexistente → `IllegalArgumentException` (erro de programação, como hoje); provedor da intenção sem `RefundProvider` (`MANUAL`) → `422 PAYMENT_REFUND_NOT_SUPPORTED`; intenção que não está `SUCCEEDED` → `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; intenção `SUCCEEDED` sem `endToEndId` (só a confirmação o grava; uma confirmada sem ele não é um Pix recebido) → `422 PAYMENT_REFUND_NOT_SUPPORTED`; provedor da intenção sem conexão (`PaymentProviderConnectionSource.current` nulo: desligado ou sem credencial) → `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`, como o `startPixCharge` faz com `PAYMENT_PIX_NOT_CONFIGURED`; acima do disponível → `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`. As recusas novas ficam no `PaymentRefundOrders`, antes de chamar `PaymentRefunds.request`: `SUCCEEDED` é estado final, então a leitura sem trava é estável; o `PaymentRefunds.request`, o domínio e o banco não mudam e continuam recusando por dentro (defesa), e pela `PaymentsApi` o `EXCEEDS` deixa de aparecer para "intenção não confirmada" (nota da E01). Depois cria a devolução (`PaymentRefunds.request`), a linha de cadência (D4) e o pedido `REFUND` (`PaymentRequests.enqueueRefund`).
  - `send(refundId): RefundView` — fora de transação: acha o pedido da devolução (leitura nova com join `RefundCheckStore.find(refundId): RefundRecord?`, que traz a devolução, a cadência e o pedido ao provedor com a situação e a marca, como o `PixChargeStore.find` faz para a cobrança), `PaymentRequestSender.send(requestId)` e relê.
  - `PaymentsApi` ganha `requestRefund(intentId: PaymentIntentId, amount: Money): RefundView`, `sendRefund(refundId: UUID): RefundView` e `refund(refundId: UUID): RefundView?` (sem conferir permissão, como o resto da `PaymentsApi`; o `billing` confere na E17).
  - `RefundView`: `refundId`, `intentId`, `amount`, `status` (`REQUESTED`, `SUCCEEDED`, `FAILED`), `requestStatus` (tipo próprio `RefundRequestStatus`: `PENDING`, `SENT`, `FAILED`, `DISMISSED`; não o `PixChargeRequestStatus`, que é nome de cobrança), `failureCode?`, `requestedAt`, `settledAt?` (o instante da confirmação ou da recusa).
- **D2 — eventos** (`payments/PaymentsEvents.kt`): `PaymentRefundFailed(intentId, refundId, purpose, targetType, targetId, amount, code, failedAt)`, publicado por `PaymentRefunds.fail` e pelo `apply` na transação em que a devolução passa a `FAILED` (uma vez). Exigido pela E17: o `billing` precisa saber que o pedido de reembolso terminou sem linha na conta. O `PaymentRefunded` ganha `refundedAt` (o `succeededAt` da devolução), como o `PaymentSucceeded` tem `succeededAt`: nenhum ouvinte existe ainda, então não há publicação guardada no outbox com o formato antigo, e acrescentar o campo depois do ouvinte da E17 quebraria a republicação. A SPEC §8.3 ganha o evento novo, ao lado dos da E01. Teste existente que muda de propósito: o `PaymentRefundsTest` (E01, do desenvolvedor) monta o `PaymentRefunded` esperado e compara por igualdade; o desenvolvedor acrescenta o `refundedAt` (o instante do `confirm`) ao esperado, sem enfraquecer a igualdade.
- **D3 — aplicar a observação do provedor** (`PaymentRefunds.apply(refundId, observed: RefundObservation, now): RefundOutcome`, `@Transactional`, `@Audited payments.refund.apply`): trava intenção e devolução; `Refunded` numa `REQUESTED` → confirma (como `confirm`); `NotDone(code)` numa `REQUESTED` → recusa com o código (o da consulta é `PROVIDER_NOT_DONE`); a mesma observação numa devolução já nesse estado → `Unchanged`, sem evento nem trilha nova; observação **contrária** ao estado final (`Refunded` numa `FAILED`; `NotDone` numa `SUCCEEDED`) → grava divergência e devolve `Discrepancy`, sem exceção, sem evento e sem mudar a devolução. `confirm` e `fail` continuam para os chamadores atuais.
  - Divergência na tabela existente `payments.confirmation_discrepancy`, com dois tipos novos (`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`) e a coluna nova `refund_id` (nula nas linhas da cobrança, obrigatória nos dois tipos novos, por `CHECK`; FK composta `(refund_id, intent_id) → payments.refund (id, intent_id)`, como no `provider_request`); o valor observado é o da devolução e o `endToEndId`, o da intenção. Deduplicada por devolução e tipo (índice único parcial em `(refund_id, kind)`); o índice único existente (`confirmation_discrepancy_observation_uk`) passa a valer só para as linhas sem `refund_id`, para duas devoluções da mesma intenção não se chocarem. Os tipos novos **não** entram em `HOLDING_PENDING`. *Alternativa descartada:* tabela nova `refund_discrepancy`, que daria à conciliação (E05) duas fontes para o mesmo conceito.
  - Teste existente que muda de propósito: o `PixChargeHeldTest` (E15) grava uma divergência de cada `ConfirmationDiscrepancyKind` sem `refund_id`; com o `CHECK` novo, os dois tipos novos precisam de uma devolução. O desenvolvedor ajusta esse teste (é da soul dele) sem enfraquecer a afirmação: `held` é verdadeiro se, e só se, o tipo está em `HOLDING_PENDING`.
- **D4 — verificação pela consulta** (`payments/application/RefundChecks.kt`, cadência em `payments.refund_check`: `refund_id` PK/FK, `next_check_at`, `checks`; mutável, sem dado do provedor):
  - `check(refundId): RefundCheckOutcome` (`Confirmed`, `Failed`, `StillProcessing`, `Unchanged`, `Discrepancy`, `QueryFailed`, `NotApplicable`) — fora de transação. Só age sobre devolução `REQUESTED`:
    - pedido `SENT`: `refunds(provedor da intenção).refundStatus(endToEndId, reference)`; só aceita resposta com o nosso id e o valor da devolução (senão `QueryFailed`, nada aplicado); `REFUNDED`/`NOT_DONE` → `apply`; `PROCESSING` → `StillProcessing`;
    - pedido `FAILED` (parado à espera de `retry` ou `dismiss`, com o alerta da E14): nada a consultar; a cadência anda;
    - pedido `PENDING` com o provedor **com** conexão (na fila do envio da E14): nada a fazer; a cadência anda;
    - pedido `PENDING`, **sem marca** de escrita em curso, com o provedor **sem** conexão e a devolução pedida há mais de `zeny.payments.refunds.unsent-timeout` (padrão `PT24H`): recusa a devolução com o código `REQUEST_NOT_SENT`, sem consultar, numa transação que trava antes a linha do pedido e confere que ele continua sem marca e sem tomada vigente (a expiração de pedido nunca enviado da E02). O envio que tomar o pedido depois cai no `REQUEST_INVALID` do `RefundRequestHandler`, porque a devolução já não está `REQUESTED`. É a saída do provedor desligado depois do pedido (RF-PAG-06: o hotel troca de PSP), em que o `dismiss` não aceita `PENDING` e o envio nunca o pega;
    - pedido `PENDING` **com** marca e provedor sem conexão: espera (pode ter saído; só a consulta prova);
    - pedido `DISMISSED` **sem** marca (prova de que nada saiu): recusa com `REQUEST_DISMISSED`, sem consultar, na mesma forma de transação;
    - pedido `DISMISSED` **com** marca: consulta; `404` do recurso (com o ambiente da marca igual ao da conexão vigente, como na expiração da E02) prova que não existe → recusa com `REQUEST_DISMISSED`; achada → aplica; outra falha → espera; com a marca de outro ambiente, nada é consultado nem recusado.
  - As recusas sem consulta e a recusa pelo `404` passam por `PaymentRefunds.failUnsent(refundId, code, proof)`, com a prova explícita no molde do `ExpiryProof` da E02 (`UnsentProof.NoMark`, ou `UnsentProof.NotFound(environment)` com o ambiente em que a consulta saiu, conferido contra o da marca sob a trava do pedido) (`@Transactional`, `@Audited payments.refund.fail-unsent`), método público de outro bean (o `RefundChecks` roda fora de transação, e uma chamada interna não passaria pelo proxy): trava o pedido, confere a situação e a falta de marca (ou recebe a prova do `404`), trava intenção e devolução e recusa, publicando o evento.
  - Falha da consulta → log só com a falha estável; nada gravado na devolução; a cadência segue.
  - Cadência: criada no `request` com `next_check_at = now + 30 s`; depois de cada verificação, `checks + 1` e `next_check_at = now + max(30 s, min(idade/10, 30 min))`, a mesma fórmula da cobrança; devolução em estado final sai da seleção.
- **D5 — job** (`payments/infrastructure/RefundChecksJob.kt`): `payments-refund-checks`, `@SchedulerLock(lockAtMostFor = "PT30M")`, `zeny.payments.refunds.checks.interval` (`PT1M`), `initial-delay` (`PT1M`), `batch-size` (50); as devidas por `next_check_at`, as mais atrasadas primeiro; isolado por devolução (uma exceção vai ao log só com as classes e adia a dela pelo prazo máximo).
- **D6 — documentação:** ARCHITECTURE §12.2, subseção nova "Devolução Pix: pedido, verificação e divergências (M7 E16)" (D1 a D5, com as alternativas) e §13 (job novo); SPEC §8.3 (`PaymentRefundFailed`); `docs/payments/provider-port-matrix.md` se a linha da devolução mudar. Custos aceitos a registrar: a devolução com pedido `FAILED` fica `REQUESTED`, segurando o valor, até `retry` ou `dismiss`; a devolução com pedido `DISMISSED` e marca de outro ambiente só sai se o ambiente voltar; a recusa `REQUEST_DISMISSED` espera a cadência (até 30 min); a recusa `REQUEST_NOT_SENT` espera o `unsent-timeout`, e um desligamento temporário do provedor mais longo que ele (uma manutenção, por exemplo) também recusa a devolução, que o operador pede de novo (o prazo é configurável); depois do `REQUEST_NOT_SENT` o pedido ao provedor segue `PENDING` e, quando a conexão volta, o envio o toma, cai em `REQUEST_INVALID` e termina `FAILED` com alerta para uma devolução já encerrada (o mesmo resíduo da cobrança vencida nunca enviada da E02; nota para a E12). *Alternativas descartadas para o provedor desligado depois do pedido:* aceitar o custo com a saída "religar o provedor" (prende o valor e, na E17, o reembolso manual dele); aceitar `dismiss` de `PENDING` (a E14 o recusa de propósito, porque um `PENDING` pode ter escrita em curso).

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus). Obrigatória: a etapa muda o contrato público do módulo (`PaymentsApi`, eventos) e a persistência (tabela nova, coluna e índices em tabela *append-only*).
- **Rodada 0:** bloqueado, 2 Importantes: a devolução pedida com o provedor sem conexão ficava presa para sempre, sem saída (o `dismiss` não aceita `PENDING` e o envio nunca a pega); um critério de aceite sem comando. Mais 10 Menores. Corrigidos: recusa no pedido sem conexão e recusa da devolução nunca enviada depois do prazo, com prova; `grep` nos critérios de documentação; instante nos eventos; devolução só de Pix recebido; leitura do pedido pela devolução; FK composta; custos na D6; SPEC §8.3; tipo próprio da situação do envio; D3 na Task 1.
- **Rodada 1:** bloqueado por 3 Importantes novos, contradições internas criadas pela correção (ordem das recusas contra o critério; `PaymentRefundsTest` "sem edição" contra o `refundedAt`; Task 1 com 13 arquivos); corrigidos.
- **Rodada 2:** aprovado com notas; 2 Menores incorporados (prova explícita no `failUnsent`; redação do critério do `endToEndId`).
- **Notas:** sem ADRs no projeto. Não verificado pelo revisor: se o `@Audited` grava trilha quando a observação repetida não muda nada; o que acontece quando `PaymentProviderConnectionSource.current` lança dentro do `request` (a Task 1 confere e trata como "sem conexão" só se o código existente já o fizer, senão relata); o comportamento do PSP real (E09).

---

### Task 1: Devolução pela `PaymentsApi`: pedir, enviar, ler, eventos e aplicação da observação com divergência

**Objetivo:** implementar D1, D2 e D3, e criar a tabela de cadência (a linha é gravada aqui; quem a usa é a Task 2).

**Áreas tocadas:**
- novo `payments/application/PaymentRefundOrders.kt` (`request`, `send`, `refund`, `RefundView`);
- `payments/PaymentsApi.kt`, `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsEvents.kt`, `payments/PaymentsErrorCodes.kt`, `payments/application/PaymentsAudit.kt`;
- `payments/application/PaymentRefunds.kt` (`apply`; `fail` e `confirm` publicam os eventos com o instante), `payments/domain/ConfirmationDiscrepancy.kt` (tipos novos e `refundId`), `payments/application/PaymentConfirmations.kt` e `payments/infrastructure/PaymentsPersistence.kt` (gravação e leitura da divergência com `refund_id`);
- novo `payments/infrastructure/RefundCheckPersistence.kt` (a linha de cadência e a leitura com join: `RefundCheckStore.add` e `find`; a interface fica no `PaymentRefundOrders.kt`);
- migração nova `payments/V2026_11_24_1200__create_refund_checks_and_refund_discrepancies.sql`;
- `docs/SPEC.md` §8.3;
- testes (inclusive os ajustes intencionais do `PixChargeHeldTest`, D3, e do `PaymentRefundsTest`, D2).

**Tamanho:** ~60 min; 11 arquivos de produção, mais a migração e o documento.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PaymentRefunds.request`, `PaymentRequests.enqueueRefund`, `PaymentRequestSender.send`, `PaymentProviders.refunds(code)`, `PaymentProviderConnectionSource.current`, `PaymentIntentStore`, `PaymentRefundStore`.
- Produz: `PaymentsApi.requestRefund(intentId: PaymentIntentId, amount: Money): RefundView`, `sendRefund(refundId: UUID): RefundView`, `refund(refundId: UUID): RefundView?`; `RefundRequestStatus`; `PaymentRefundFailed`; `PaymentRefunded.refundedAt`; `PaymentRefunds.apply(refundId: UUID, observed: RefundObservation, now: Instant): RefundOutcome` com `RefundObservation.Refunded` e `RefundObservation.NotDone(code: String)`; `RefundCheckStore` (`add`, `find(refundId: UUID): RefundRecord?`; na Task 2, `due` e `record`); os códigos `PAYMENT_REFUND_NOT_SUPPORTED`, `PAYMENT_REFUND_INTENT_NOT_CONFIRMED` e `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`.

**Critérios de aceite:**
- `requestRefund` + `sendRefund` de uma intenção Pix confirmada pelo `FAKE_PSP` (WireMock) fazem um único `PUT /pix/{e2eid}/devolucao/{id}` com a referência da devolução e o valor; a devolução fica `REQUESTED` com o pedido `SENT`; a linha de cadência nasce com `next_check_at = now + 30 s`; repetir o `sendRefund` não faz outro `PUT`; trilha `payments.refund.order` sem referência do provedor. Teste: `PaymentRefundOrdersTest` (`@IntegrationTest`).
- Devoluções parciais até o total passam; a que passa do disponível → `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`; duas simultâneas que juntas passam → uma passa e a outra recebe o `422` (Review Focus 4). Teste no `PaymentRefundOrdersTest`.
- Intenção `MANUAL`, ou `SUCCEEDED` sem `endToEndId` → `422 PAYMENT_REFUND_NOT_SUPPORTED`; `PENDING`, `FAILED` e `EXPIRED` → `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; provedor da intenção desligado ou sem credencial → `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; em todos, nenhuma devolução, pedido nem linha de cadência gravados e nenhuma chamada ao provedor (Review Focus 5). Teste no `PaymentRefundOrdersTest`.
- Provedor fora do ar no envio (conexão recusada): `sendRefund` devolve a devolução `REQUESTED` com o pedido `PENDING`, sem exceção; `sendRefund` dentro de transação → `IllegalStateException`. Teste no `PaymentRefundOrdersTest`.
- `apply`: `Refunded` numa `REQUESTED` → `SUCCEEDED` e um `PaymentRefunded` com `refundedAt` e o total devolvido; `NotDone` → `FAILED` com o código, um `PaymentRefundFailed` com `failedAt` e o valor de volta ao disponível; a mesma observação repetida → `Unchanged`, nenhum evento; observação contrária ao estado final → divergência `REFUNDED_AFTER_FAILURE` ou `NOT_DONE_AFTER_SUCCESS` com `refund_id`, sem exceção, sem evento e sem mudar a devolução; repetida, não grava outra; duas devoluções da mesma intenção têm cada uma a sua. `fail` publica o evento uma vez. Teste: `PaymentRefundApplyTest`; o `PaymentRefundsTest` segue verde só com o `refundedAt` acrescentado ao evento esperado (D2), sem outra edição.
- Migração: `payments.refund_check` com FK e privilégios do papel da aplicação; os tipos novos aceitos pelo `CHECK` de `kind`; `refund_id` obrigatório neles e nulo nos antigos, com a FK composta; os dois índices únicos como na D3, aplicados sobre as linhas existentes; a tabela segue *append-only*; as listas de tipos em Kotlin e em SQL continuam amarradas pelo teste existente. Teste no `PaymentsMigrationTest`.
- SPEC §8.3 com o evento novo: `grep -n "PaymentRefundFailed" docs/SPEC.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Verificação da devolução pela consulta, job com cadência, devolução nunca enviada e documentação

**Objetivo:** implementar D4, D5 e D6.

**Áreas tocadas:**
- novos `payments/application/RefundChecks.kt` (`check`, `checkDue`), `payments/infrastructure/RefundChecksJob.kt`;
- `payments/application/PaymentRefunds.kt` (`failUnsent`), `payments/infrastructure/RefundCheckPersistence.kt` (`due`, `record`), `payments/infrastructure/PaymentsProperties.kt` e `application.yaml` (`zeny.payments.refunds.*`), `payments/application/PaymentsAudit.kt`;
- `docs/ARCHITECTURE.md` §12.2 e §13; `docs/payments/provider-port-matrix.md` se preciso;
- testes.

**Tamanho:** ~55 min; 7 arquivos de produção, mais os documentos.

**Depende de:** Task 1 (`RefundCheckStore` com a linha de cadência gravada no `request` e a leitura `find`, `PaymentRefunds.apply`).

**Interfaces:**
- Consome: `PaymentProviders.refunds(code).refundStatus`, `PaymentRefunds.apply`, `PaymentRefundStore`, `PaymentProviderRequestStore.findForUpdate`, `RefundCheckStore` (`find`), `PaymentProviderConnectionSource`.
- Produz: `PaymentRefunds.failUnsent(refundId: UUID, code: String, proof: UnsentProof): RefundOutcome`; `RefundChecks.check(refundId: UUID): RefundCheckOutcome`; `RefundChecks.checkDue(): RefundCheckRun`; `RefundChecksJob.run()` com `LOCK_NAME = "payments-refund-checks"`.

**Critérios de aceite:**
- Devolução `DEVOLVIDO` no `FAKE_PSP` → o job a confirma, com um `PaymentRefunded`; `NAO_REALIZADO` → `FAILED` com o código `PROVIDER_NOT_DONE`, um `PaymentRefundFailed` e o valor de volta ao disponível; `EM_PROCESSAMENTO` → segue `REQUESTED` e a cadência anda (`checks + 1`, próxima pela fórmula). Teste: `RefundChecksJobTest` (`@IntegrationTest`, relógio controlado).
- Duas verificações simultâneas da mesma devolução `DEVOLVIDO` (barreira) → um `PaymentRefunded`, nenhum erro (Review Focus 1). Teste: `RefundCheckConcurrencyTest`.
- Pedido nunca enviado (Review Focus 2): `FAILED` e `PENDING` com conexão → nada consultado, devolução segue `REQUESTED`; `PENDING` sem marca, provedor sem conexão e além do `unsent-timeout` → `FAILED` com `REQUEST_NOT_SENT` e evento, sem consulta, e o envio posterior do pedido cai em `REQUEST_INVALID` sem `PUT`; antes do prazo, ou com marca → segue `REQUESTED`; `DISMISSED` sem marca → `FAILED` com `REQUEST_DISMISSED` e evento, sem consulta; `DISMISSED` com marca → consulta: `404` recusa, achada aplica, outra falha espera; com a marca de outro ambiente, nada é consultado nem recusado. Teste: `RefundChecksTest`.
- Recusa de devolução nunca enviada simultânea ao envio do pedido (barreira): ou o pedido sai e a devolução segue `REQUESTED`, ou a devolução é recusada e nenhum `PUT` sai; nunca os dois. Teste no `RefundCheckConcurrencyTest`.
- Resposta que não casa (Review Focus 3): outro id, outro valor, situação desconhecida, `rtrId` fora do padrão → `QueryFailed`, nada aplicado, nada do corpo no log. Teste no `RefundChecksTest`.
- Mais devoluções devidas que o lote → as mais atrasadas primeiro e nenhuma fica sem vez; uma exceção numa não para as outras. Teste no `RefundChecksJobTest`.
- ARCHITECTURE escrita (D6): `grep -n "Devolução Pix: pedido, verificação e divergências (M7 E16)" docs/ARCHITECTURE.md` e `grep -n "payments-refund-checks" docs/ARCHITECTURE.md` devolvem as linhas (§12.2 e §13).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E17:** o `billing` chama `requestRefund` na transação dele e `sendRefund` depois que ela retorna; escuta `PaymentRefunded` (registra a linha de reembolso; `refundedAt` é o instante) e `PaymentRefundFailed` (encerra o pedido de reembolso), casando pelo `refundId`; a devolução com pedido `FAILED` ao provedor fica `REQUESTED` até `retry` ou `dismiss` (mostrar ao operador pelo `requestStatus`); `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` sobe ao operador.
- **E04:** esta API devolve só Pix recebido (`endToEndId`); o estorno de cartão é outro contrato.
- **E05:** as divergências de devolução (`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`) ficam na mesma tabela das de cobrança, com `refund_id`; o `rtrId` observado não é gravado na divergência (está no pedido `SENT` como id remoto): decidir se a conciliação precisa dele na linha.
- **E09:** confirmar no PSP real o que a consulta devolve para devolução inexistente (`404` do recurso como prova), o prazo do `EM_PROCESSAMENTO` e o prazo regulamentar para pedir a devolução de um Pix (a conferir; hoje uma devolução fora do prazo vai ao PSP e termina recusada ou em pedido `FAILED`).
- **E12:** métricas das verificações de devolução (§16), junto com as de cobrança adiadas na E02; adiantar o `next_check_at` quando o pedido `REFUND` é encerrado à mão.
