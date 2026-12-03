# M7 E28 — Renovação da caução no fechamento do dia — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical; o passo a passo fica com o implementador (TDD).

**Goal:** a etapa 600 do fechamento (`card-pre-authorizations`) passa a fazer o controle de validade da caução da RF-CTA-08: aponta, como pendência da execução com aviso pelo `notifications`, cada caução (manual do M3 ou integrada da E04/E27) que ainda segura valor e vence antes do próximo fechamento, de forma idempotente pela data.

**Architecture:** o servidor não renova pré-autorização de cartão: no TEF, renovar é uma pré-autorização nova reportada pelo cliente mais a liberação da antiga (ARCHITECTURE §12.2, "Renovação no TEF"); no Smart POS, também exige o cartão no terminal; a caução manual é registrada pelo operador. Por isso a etapa 600 **lista e alerta**, como a §12.2 já decide, e não renova (ajuste do critério 1, previsto nas notas da etapa). O `endofday` lê só pela `BillingApi` (aresta que já existe); o `billing` lê a situação e a validade das integradas pelo `payments` (aresta que já existe). Nenhuma aresta nova, nenhuma migração, nenhum endpoint novo.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, PostgreSQL 18 (Testcontainers 2), `@EndOfDayIntegrationTest` para a etapa com o motor real; WireMock (`FakePspTestServer`) só se o teste precisar de pré-autorização Smart POS aprovada.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`, seção "E28 — Renovação da caução no fechamento do dia" (cópia em `etapa.md` do workspace), H21 e os handoffs da E04 e da E27 no mesmo arquivo; SPEC RF-CTA-08 ("controle de validade, com renovação no fechamento do dia"), RF-NOT-01, RF-FEC-02, RN-13; ARCHITECTURE §3.1, §12.2 ("Pré-autorização TEF (M7 E19)", "Pré-autorização Smart POS (M7 E23)", "Caução integrada na conta (M7 E04)"), §13 (tabela de jobs: "Renovação de pré-autorizações perto do vencimento — No fechamento").

## Global Constraints

- **Grafo de módulos (ARCHITECTURE §3.1):** `endofday` → `billing` → `payments`, arestas que já existem; **nenhuma aresta nova** (`EndOfDayModule` e `ModularityTest` sem mudança). O `endofday` nunca importa tipo do `payments`: a `BillingApi` devolve só tipos do `billing` (`CardMode` e `CardAuthorizationRequestStatus` de `billing/Payments.kt`).
- **Contrato de etapa (`EndOfDayStepHandler`, `endofday/application/EndOfDaySteps.kt`):** nome `card-pre-authorizations` e posição `600` não mudam; idempotente pela **data**, nunca pelo `runId`; pendência levantada por `context.issues.raise` na transação da etapa (desfeita com ela na falha); a etapa não captura exceção de bean `@Transactional` que participa da transação dela.
- **Dados pessoais (RN-13, RNF-10):** o `kind`, a referência e a mensagem da pendência (que vão ao aviso e à API) levam só ids opacos, códigos, situação e instantes: nunca nome de hóspede, NSU, código de autorização, bandeira, 4 últimos dígitos, terminal nem valor de cartão.
- **Imutabilidade (RN-03):** a etapa só lê o domínio; não muda caução, pré-autorização nem conta.
- **Saúde:** sem `HealthIndicator` novo; a readiness não depende de provedor. A etapa não chama provedor nenhum.
- **Produção desde 2026-12-03:** nenhuma migração nesta etapa (se uma se mostrar necessária, só aditiva e com versão acima de `V2026_12_01_1600`).
- **Contrato HTTP:** nada muda em `api/openapi.yaml` (`./gradlew checkOpenApi` sem diff).
- **Comandos:** `./gradlew build` (gate, só o orquestrador), `./gradlew test --tests '<classe>'` (verificação da tarefa), `./gradlew ktlintFormat`/`./gradlew lint`. Todo Gradle com `timeout 1200`, `--no-daemon` e `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"` no processo, um Gradle por vez, sem laço de espera. A verificação da tarefa substitui a suíte inteira.
- **Brain:** antes de mexer, leia as notas `ZenyHotelManager - Módulo endofday` e `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` e as capturas pendentes da E04, E19, E23, E26 e E27 do M7 que o hook lista.

**Riscos:** dado pessoal ou segredo (a pendência e o aviso do fechamento são lidos por quem tem `endofday.runs.read` e vão ao push: a caução integrada carrega NSU, autorização, bandeira e 4 últimos dígitos, que não podem vazar para a mensagem).

## Revisão de arquitetura

**Dispensada** (orquestrador, 2026-12-02). Conferido para dispensar: (1) nenhuma decisão de ADR ou da ARCHITECTURE é criada ou contrariada — a §12.2 ("Renovação no TEF") já decide que a etapa 600 lista as pré-autorizações perto do vencimento e alerta, sem renovar; o plano estende isso ao Smart POS (que também exige o cartão no terminal) e à manual, e só detalha a linha da §13; (2) nenhum contrato público muda (nenhum endpoint, DTO, formato persistido; `api/openapi.yaml` sem diff); as operações novas da `PaymentsApi` e da `BillingApi` são acréscimos internos; (3) nenhuma migração; (4) nenhuma fronteira de módulo muda e nenhuma aresta nova (`endofday → billing → payments` já existem); (5) nenhuma peça nova de runtime. A `revisor-seguranca` confere a dispensa contra o diff na revisão final.

## Decisões do plano

- **D1 — A etapa aponta, não renova (ajuste do critério 1).** Nenhum dos três tipos de caução é renovável pelo servidor (TEF e manual: reporte do cliente ou do operador; Smart POS: order nova com o cartão no terminal). A etapa levanta uma pendência por caução que precisa de ação antes do próximo fechamento, e o `EndOfDayIssues` já avisa as pendências da etapa agrupadas por `kind` (`notifications.end-of-day-pending` a quem tem `endofday.runs.read`) ao concluí-la: é o alerta da RF-NOT-01. Critério 1 ajustado: "A etapa 600 aponta cada caução que vence antes do próximo fechamento e, retomada após falha, não aponta de novo as já apontadas". Critério 2 ajustado: "A caução que não pode ser renovada pelo servidor e a falha da etapa geram aviso pelo `notifications` (RF-NOT-01)". *Descartadas:* renovar a manual estendendo a validade (a validade é a do adquirente, o servidor não sabe se ele estendeu); notificação `notifications.integration-failure` por caução (não há integração que falhou; o tipo do fechamento já leva o aviso a quem acompanha o fechamento).
- **D2 — Janela.** `from` = o instante atual (`Clock`); `to` = o maior entre o vencimento do próximo fechamento (`EndOfDaySchedule.dueAt(businessDate + 1, horário do fechamento do hotel, fuso do hotel)`) e o instante atual, mais o horizonte (na execução, correção do C1 da revisão final: a versão anterior, o início do dia `businessDate + 1` mais o horizonte, deixava de fora as que vencem entre 00:00 e o horário do fechamento) `zeny.endofday.card-pre-authorizations.warning-horizon` (`Duration`, padrão `P1D`, de `PT0S` a `P30D`, validado no boot com `IllegalStateException`/`require`, como `EndOfDayTriggerProperties`). Com o padrão, aponta o que vence até um dia depois do próximo fechamento; o fechamento atrasado não fica com janela vazia. A leitura que atinge o corte de 1000 levanta a pendência `CARD_AUTHORIZATIONS_TRUNCATED` (M1 da revisão final). `from` inclusive, `to` exclusive, como a `cardPreAuthorizationsExpiring` do M3. O horizonte configurável cobre o risco "validade varia por adquirente" (revisto na E10).
- **D3 — O que é apontado.** (a) **Manual** (M3): `BillingApi.cardPreAuthorizationsExpiring(from, to)`, que já existe; só as que não estão `EXPIRED` (a vencida o emissor já liberou, regra do M3). `kind` `CARD_PRE_AUTHORIZATION_EXPIRING`, referência = id da caução. (b) **Integrada `AUTHORIZED`** com `validUntil` em `[from, to)` e **sem liberação pedida** no terminal (a que está sendo liberada não precisa de renovação): `kind` `CARD_AUTHORIZATION_EXPIRING`, referência = id do pedido de caução (`CardAuthorizationRequestId`). (c) **Integrada Smart POS vencida que ainda segura valor** (lida `EXPIRED`, `validUntil` antes de `from`, sem liberação pedida: a order reserva o valor até ser cancelada, E26 D6; a mesma regra do `ActiveCardAuthorizationRequests.holdsValue`): `kind` `CARD_AUTHORIZATION_EXPIRED_HOLDING`, referência = id do pedido. A TEF vencida não é apontada (o emissor já liberou). `PENDING`, `DECLINED`, `CAPTURED` e `RELEASED` nunca são apontadas. Mensagem: `"<kind>: conta <folioId>, <MANUAL|TEF|SMART_POS>, <situação>, validade <instante ISO-8601 UTC>"`.
- **D4 — Leitura das integradas.** `PaymentsApi.cardAuthorizationsToReview(from: Instant, to: Instant, limit: Int): List<CardAuthorizationView>` (na execução, ruling do orquestrador: era `cardAuthorizationsValidUntilBefore(to, limit)`, sem limite inferior, e a TEF vencida, gravada `AUTHORIZED` para sempre, empurraria as vivas para fora do corte): as pré-autorizações **gravadas** `AUTHORIZED` com `valid_until` antes de `to` e (`valid_until >= from` ou modo Smart POS), em ordem de `valid_until` e `id`, até `limit` (as de validade passada saem lidas `EXPIRED`, como em `cardAuthorization`); sem trava, sem conferir permissão. O `billing` casa cada uma com o próprio pedido pelo `card_authorization_id` (único) e descarta as que não têm pedido de caução. Limite 1000, como `MAX_EXPIRING` do M3. *Descartada:* o `billing` ler todos os próprios pedidos e consultar o `payments` um a um (a tabela é *append-only* e cresce sem fim).
- **D5 — Falha.** A etapa só lê; não há trabalho por item que possa falhar sozinho. Uma falha da leitura escapa e falha a etapa: o motor já grava a pendência da falha e avisa na hora (`EndOfDayIssues.raise`), e a retomada repete a etapa, idempotente porque as pendências da tentativa falha foram desfeitas com a transação dela. *Descartada:* capturar a falha e concluir a etapa com uma pendência (esconderia a falha de infraestrutura e violaria a regra de não capturar exceção de bean transacional da etapa).
- **D6 — Resultado.** `DONE` com ao menos uma pendência; `NOT_APPLICABLE` sem nenhuma (como `EndOfDayPendingStep`).

## Review Focus

1. A caução integrada `AUTHORIZED` com a liberação Smart POS já pedida (ainda não confirmada) não é apontada como "a vencer" (Task 1).
2. A caução TEF e a manual já vencidas não são apontadas; a Smart POS vencida sem liberação é (Task 1 e Task 2).
3. Borda da janela: `validUntil == from` é apontada, `validUntil == to` não (Task 1).
4. A mensagem, a referência e o aviso nunca levam NSU, autorização, bandeira, 4 últimos dígitos ou terminal, mesmo com a caução integrada aprovada com esses dados (Task 2).
5. A retomada depois de uma falha (na própria etapa 600 ou numa etapa posterior) não duplica as pendências da 600 para a mesma data (Task 2).

---

### Task 1: Leitura das cauções integradas perto do vencimento

**Objetivo:** o `billing` expõe ao fechamento as cauções integradas que vencem numa janela e as Smart POS vencidas que ainda seguram valor, lidas do `payments` sem varrer todos os pedidos (D3 b e c, D4).

**Critérios de aceite:**
- `PaymentsApi.cardAuthorizationsToReview` devolve só as gravadas `AUTHORIZED` com `valid_until < to` e (`valid_until >= from` ou Smart POS), em ordem de validade, até o limite; a de validade passada vem `EXPIRED`; `PENDING`, `CAPTURED`, `RELEASED` e `DECLINED` não vêm — conferido por `./gradlew test --tests 'com.zeny.hotel.payments.CardAuthorizationsExpiringTest'`.
- `BillingApi.cardAuthorizationRequestsExpiring(from, to)` devolve: a `AUTHORIZED` com `validUntil` em `[from, to)` sem liberação pedida (TEF e Smart POS); a Smart POS vencida sem liberação pedida (`EXPIRED`); nunca a TEF vencida, a com liberação Smart POS pedida, a de outro dono sem pedido de caução, nem as fora da janela; borda `from` inclusive e `to` exclusive; ordem por `validUntil` e id — conferido por `./gradlew test --tests 'com.zeny.hotel.billing.CardAuthorizationRequestsExpiringTest'`.
- O tipo devolvido não carrega NSU, autorização, bandeira, 4 últimos dígitos nem terminal.

**Áreas tocadas:** `payments/PaymentsApi.kt` (operação e KDoc), a implementação da `PaymentsApi` e a persistência da `payments.card_authorization` (consulta por situação gravada e `valid_until`); `billing/BillingApi.kt` (operação, tipo `IntegratedDepositExpiry`, KDoc), `billing/application/BillingApiService.kt`, `billing/application/ActiveCardAuthorizationRequests.kt` (reaproveitar `holdsValue` e a regra da liberação pedida) e o `CardAuthorizationRequestStore` (busca por vários `card_authorization_id`); testes novos em `src/test/kotlin/com/zeny/hotel/payments/` e `src/test/kotlin/com/zeny/hotel/billing/`.

**Interfaces:**
- Produz `PaymentsApi.cardAuthorizationsToReview(from: Instant, to: Instant, limit: Int): List<CardAuthorizationView>` (sem trava, sem permissão).
- Produz `BillingApi.cardAuthorizationRequestsExpiring(from: Instant, to: Instant): List<IntegratedDepositExpiry>` (sem permissão, até 1000), com `data class IntegratedDepositExpiry(val id: CardAuthorizationRequestId, val folioId: FolioId, val mode: CardMode, val status: CardAuthorizationRequestStatus, val validUntil: Instant)` em `billing/BillingApi.kt` (tipos do `billing`). `status` é `AUTHORIZED` (a vencer) ou `EXPIRED` (Smart POS vencida que segura valor).

**Tamanho:** ~40 min; ~6 arquivos de produção.

**Depende de:** nenhuma.

### Task 2: Etapa 600 aponta as cauções a vencer

**Objetivo:** `CardPreAuthorizationsStep` calcula a janela (D2), levanta uma pendência por caução manual e integrada a apontar (D3) e conclui `DONE` ou `NOT_APPLICABLE` (D6), idempotente pela data (D5), com o aviso agrupado do motor.

**Critérios de aceite:**
- Com o motor real (`@EndOfDayIntegrationTest`), um fechamento com uma caução manual a vencer, uma integrada TEF a vencer, uma Smart POS vencida sem liberação e cauções fora da janela levanta exatamente as três pendências da etapa `card-pre-authorizations` com os `kind`s, referências e mensagens de D3, e a etapa termina `DONE`; sem caução a apontar, `NOT_APPLICABLE` — conferido por `./gradlew test --tests 'com.zeny.hotel.endofday.CardPreAuthorizationsStepTest'` (filtrando pendências pelo `step_name` ou pelas próprias referências, porque o banco isolado acumula as de outros testes).
- O aviso `notifications.end-of-day-pending` sai agrupado por `kind` ao concluir a etapa (com uma pendência, a referência; com mais, a contagem), e nenhuma mensagem nem aviso traz NSU, autorização, bandeira, 4 últimos dígitos ou terminal da caução aprovada — mesmo teste.
- Retomada: (a) uma falha numa etapa posterior à 600 e a retomada não levantam de novo as pendências da 600 para a mesma data; (b) uma falha na própria 600 depois de levantar desfaz as pendências dela, e a retomada levanta uma por caução — mesmo teste (ou `CardPreAuthorizationsStepAttackTest`).
- O horizonte `zeny.endofday.card-pre-authorizations.warning-horizon` fora de `PT0S`..`P30D` falha o boot; o padrão `P1D` está em `application.yaml` — teste unitário das propriedades.
- `RoomsAndPreAuthorizationStepsTest` e `RoomsAndPreAuthorizationStepsAttackTest` deixam de esperar `NOT_APPLICABLE` fixo da 600 onde houver caução, sem perder o que conferem das outras etapas.
- A ARCHITECTURE §13 (linha "Renovação de pré-autorizações perto do vencimento") e a §12.2 ("Renovação no TEF", que cita a E04) dizem o que a etapa faz (aponta e avisa, não renova; janela e horizonte; os três `kind`s) e o KDoc da etapa e do `EndOfDayModule` deixam de prometer renovação.

**Áreas tocadas:** `endofday/application/steps/CardPreAuthorizationsStep.kt`; propriedades novas do `endofday` (`endofday/application/`, registradas no `EndOfDayConfiguration`); `src/main/resources/application.yaml`; `endofday/EndOfDayModule.kt` (só KDoc); `docs/ARCHITECTURE.md` (§12.2, §13); testes em `src/test/kotlin/com/zeny/hotel/endofday/`.

**Interfaces:**
- Consome `BillingApi.cardPreAuthorizationsExpiring(from, to)` (existe), `BillingApi.cardAuthorizationRequestsExpiring(from, to)` e `IntegratedDepositExpiry` (Task 1), `HotelApi.timezone()`, `Clock`.
- Produz os `kind`s `CARD_PRE_AUTHORIZATION_EXPIRING`, `CARD_AUTHORIZATION_EXPIRING` e `CARD_AUTHORIZATION_EXPIRED_HOLDING` (constantes no `CardPreAuthorizationsStep`).

**Tamanho:** ~50 min; ~5 arquivos de produção (mais o `application.yaml` e a ARCHITECTURE).

**Depende de:** Task 1.
