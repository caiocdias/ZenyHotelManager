# M8 E19 — Pendências da FNRH agrupadas com a integração desligada — Plano

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:subagent-driven-development. Cada `### Task` é uma fatia vertical, executada por um `desenvolvedor` com TDD; não há passo a passo de código.

**Goal:** com a FNRH sem integração configurada, a etapa `end-of-day-pending` (950) do fechamento registra **uma** pendência `FNRH_SUBMISSION_PENDING` agrupada, com a contagem por status, em vez de uma por submissão; com a integração configurada, volta a uma por submissão. O relatório `GET /api/v1/reports/end-of-day-pending` continua listando cada submissão.

**Architecture:** o `fnrh` publica o sinal "integração configurada" numa view nova `fnrh.report_integration_status` (aditiva, sem texto livre). O `reporting` lê essa view pela porta `ReportingQueries` e agrupa só dentro de `ReportingApiService.endOfDayPendingItems()`; o `endofday` não muda (a 950 já transforma cada item em pendência). Nenhuma aresta de módulo nova.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith, Flyway 12 (PostgreSQL 18), JDBC `JdbcClient`, Kotest/JUnit 5, Testcontainers.

**Spec:** `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md`, seção "E19 — Pendências da FNRH agrupadas com a integração desligada" (cópia em `etapa.md` do workspace), com SPEC RF-FEC-04 e Q-12, ARCHITECTURE §3.1 e §11, H24 (a, c) do M6.

**Riscos:** nenhum (da lista fechada: sem autenticação/autorização, cálculo monetário, migração destrutiva, concorrência ou parsing de entrada externa; o detalhe da pendência segue RN-13, coberto pelos testes da Task 2).

## Global Constraints

- Grafo de módulos (ARCHITECTURE §3.1): `endofday → reporting` só com as três operações da `ReportingApi` (`snapshotDailyStatistics`, `archiveDayReports`, `endOfDayPendingItems`); o `reporting` lê só views `report_*` de outros schemas (`ModularityTest`, `ReportingViewsOnlyTest`). Nenhuma dependência de módulo nova; o `reporting` não importa nada de `fnrh`.
- View publicada não muda de nome nem de sentido: `fnrh.report_submissions` fica como está; o sinal novo é outra view. Migração só aditiva (restrição de produção do recorte de inauguração).
- Minimização (RN-13): detalhe e mensagem da pendência só com número, código e status; nunca id de reserva, código de reserva, nome, documento ou `last_failure` no detalhe agrupado.
- Contrato: `api/openapi.yaml` não muda (`EndOfDayPendingKind` não é exposto); `.github/scripts/check-api-breaking.sh main` sem `ERR` em `/api/v1`.
- Código, banco e API em inglês; KDoc, comentários e commits em pt-BR. Commits com o trailer `Soul: desenvolvedor`.
- Testes que afirmam pendências do fechamento filtram pelas próprias referências ou pelo `step_name` (o banco dos testes é compartilhado; handoff da M6 E13).
- Teste que liga a FNRH (configuração com usuário, senha e CPF) restaura a semente desligada em `finally` e não faz chamada de rede real: use o padrão dos testes existentes do `fnrh` (`FnrhSettingsClearSendTest`, `FnrhSettingsApiTest`).

## Review Focus

- Integração ligada com submissões `FAILED`/`INVALID`: cada uma continua uma pendência própria (falha real nunca some no agrupamento) — Task 2, teste `configured integration keeps one item per submission`.
- Linha da configuração ausente na view: tratada como "sem integração configurada", igual ao `FnrhConnectionSource.current()` que devolve `null` — Task 1, teste no fake e KDoc; Task 2 usa o booleano.
- Integração desligada e nenhuma submissão pendente: nenhum item FNRH (a 950 pode ficar `NOT_APPLICABLE` se não houver outros itens) — Task 2, teste `not configured with no fnrh submissions yields no fnrh item`.
- Configuração ligada mas sem credencial completa (burla do CHECK): `configured` falso — Task 1, a definição da view exige `enabled` e os três campos não nulos.
- Contagem com resíduo de outros testes no banco compartilhado: o teste de integração calcula o esperado lendo `fnrh.report_submissions` logo antes do fechamento — Task 2.

## Revisão de arquitetura

**Dispensada** (orquestrador, 2026-11-28). Conferido: a etapa não cria nem contraria ADR ou decisão da ARCHITECTURE (segue §11 "Leitura para relatórios": o `reporting` lê só views `report_*`, e o `fnrh` publica mais uma view no padrão da `report_submissions`); não quebra contrato público (view nova é acréscimo; `fnrh.report_submissions` intacta; `api/openapi.yaml` sem mudança, `EndOfDayPendingKind` não é exposto); a migração é aditiva (`CREATE VIEW`); nenhuma fronteira de módulo muda (`endofday → reporting` com as mesmas três operações, `reporting` sem dependência de módulo nova, `ModularityTest` inalterado); nenhuma peça nova de runtime. A `revisor-seguranca` confere esta dispensa contra o diff na revisão final.

---

### Task 1: Sinal da integração da FNRH publicado em view e lido pelo `reporting`

**Objetivo:** o `fnrh` publica `fnrh.report_integration_status` (uma linha, coluna `configured boolean`) e o `reporting` a lê por `ReportingQueries.fnrhIntegrationConfigured()`, provado pelo `ReportingViewsOnlyTest`.

**Áreas tocadas:** `src/main/resources/db/migration/fnrh/`, `src/main/kotlin/com/zeny/hotel/reporting/application/ReportingQueries.kt`, `src/main/kotlin/com/zeny/hotel/reporting/infrastructure/JdbcReportingQueries.kt`; testes em `src/test/kotlin/com/zeny/hotel/reporting/` (`ReportingViewsOnlyTest`, `FakeReportingQueries`) e um teste novo da view.

**Tamanho:** ~30 min; 3 arquivos de produção (1 migração, 2 Kotlin).

**Depende de:** nenhuma.

**Interfaces:**
- Produz a migração `src/main/resources/db/migration/fnrh/V2026_11_27_1800__create_fnrh_report_integration_status.sql`: `CREATE VIEW fnrh.report_integration_status AS SELECT (s.enabled AND s.username IS NOT NULL AND s.password IS NOT NULL AND s.default_cpf IS NOT NULL) AS configured FROM fnrh.settings s;` com o mesmo `GRANT SELECT ... TO "${app_role}"` e `REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER` da `V2026_11_10_1100`, e o comentário de contrato no estilo dela (faz parte da API do módulo; coluna publicada não muda de nome nem de sentido; fica fora: usuário, senha, CPF, ambiente, versão). O timestamp `2026_11_27_1800` é deliberado: fica depois da última migração da `main` (`V2026_11_27_1500`) e das da branch estacionada do M7 (até `V2026_11_27_1700`), para a integração futura do M7 não ficar fora de ordem no Flyway.
- Produz, em `ReportingQueries`: `fun fnrhIntegrationConfigured(): Boolean` — `true` só se a view tem uma linha com `configured = true`; sem linha, `false`. KDoc dizendo isso.
- `JdbcReportingQueries` implementa lendo só `fnrh.report_integration_status`.
- `FakeReportingQueries` (teste) ganha uma propriedade mutável `var fnrhIntegrationConfigured: Boolean = false` que o método devolve, para a Task 2.

**Critérios de aceite:**
- Com a semente (desligada), `fnrhIntegrationConfigured()` é `false`; com a configuração ligada e completa, `true`; voltando à semente, `false` — teste de integração novo `FnrhIntegrationStatusViewTest` em `src/test/kotlin/com/zeny/hotel/reporting/` (anotação de integração do projeto), restaurando a semente em `finally`. Comando: `./gradlew test --tests 'com.zeny.hotel.reporting.FnrhIntegrationStatusViewTest'`.
- `ReportingViewsOnlyTest` passa com `"fnrh" to listOf("report_submissions", "report_integration_status")` e `fnrhIntegrationConfigured` em `CALLED` (o método roda com o papel que só lê as views). Comando: `./gradlew test --tests 'com.zeny.hotel.reporting.ReportingViewsOnlyTest'`.
- `ModularityTest` inalterado e verde: `./gradlew test --tests 'com.zeny.hotel.ModularityTest'`.

**Verificação da tarefa:** `timeout 20m ./gradlew test --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.fnrh.*' && timeout 10m ./gradlew lint`.

### Task 2: Pendências da FNRH agrupadas no fechamento quando a integração está desligada

**Objetivo:** `ReportingApiService.endOfDayPendingItems()` agrupa as submissões FNRH pendentes num único item quando `fnrhIntegrationConfigured()` é `false`; com `true`, mantém um item por submissão. O relatório HTTP não muda.

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/reporting/ReportingApi.kt` (KDoc de `endOfDayPendingItems`, de `FNRH_SUBMISSION_PENDING` e a constante de referência), `src/main/kotlin/com/zeny/hotel/reporting/application/ReportingApiService.kt` (e, se o agrupamento pedir, uma função privada ou um arquivo pequeno no mesmo pacote); testes em `src/test/kotlin/com/zeny/hotel/reporting/` e `src/test/kotlin/com/zeny/hotel/endofday/`. O `EndOfDayPendingStep` só muda de KDoc, se precisar.

**Tamanho:** ~45 min; 2 a 3 arquivos de produção.

**Depende de:** Task 1 (`ReportingQueries.fnrhIntegrationConfigured()`, `FakeReportingQueries.fnrhIntegrationConfigured`).

**Interfaces:**
- Consome `ReportingQueries.fnrhIntegrationConfigured(): Boolean` (Task 1), lido na mesma transação de quem chama, logo depois de `EndOfDayPendingService.loadWithoutAuthorization()`.
- Produz, em `ReportingApi.kt`: `companion object` em `EndOfDayPendingItem` com `val FNRH_NOT_CONFIGURED_REFERENCE: UUID = UUID.fromString("00000000-0000-0000-0000-00000000e019")` — a referência estável do item agrupado (a mesma em todo fechamento).
- Regra de agrupamento (decisão do plano, "por tipo" = o tipo da pendência): com a integração desligada, **todas** as submissões FNRH pendentes (`PENDING`, `FAILED`, `INVALID`) viram um único `EndOfDayPendingItem(FNRH_SUBMISSION_PENDING, FNRH_NOT_CONFIGURED_REFERENCE, detail)`, com `detail = "FNRH sem integração configurada: <total> submissões (<STATUS> <n>, ...)"`, os status na ordem fixa `PENDING`, `FAILED`, `INVALID`, omitindo os de contagem zero (ex.: `"FNRH sem integração configurada: 4 submissões (PENDING 3, FAILED 1)"`; com total 1, `"... 1 submissões (PENDING 1)"` é aceito, sem flexão). Sem submissões, nenhum item FNRH. Com a integração configurada, o comportamento atual (um item por submissão, referência = id da reserva, `"FNRH <operation> <status>"`). Os demais tipos não mudam e mantêm a ordem atual da lista.

**Critérios de aceite:**
- Unitário com `FakeReportingQueries` (`EndOfDayFnrhGroupingTest`, novo, em `src/test/kotlin/com/zeny/hotel/reporting/`): desligada + 3 `PENDING` + 1 `FAILED` de reservas diferentes → exatamente um item `FNRH_SUBMISSION_PENDING` com `reference == FNRH_NOT_CONFIGURED_REFERENCE` e `detail == "FNRH sem integração configurada: 4 submissões (PENDING 3, FAILED 1)"`, sem nenhum id ou código de reserva no detalhe; `configured integration keeps one item per submission` (ligada → 4 itens, referências = ids das reservas, `"FNRH UPDATE_RESERVATION FAILED"` etc.); `not configured with no fnrh submissions yields no fnrh item`; os itens de conta, caixa, recebimento e reembolso iguais nos dois casos. Comando: `./gradlew test --tests 'com.zeny.hotel.reporting.EndOfDayFnrhGroupingTest'`.
- Fechamento real (`EndOfDayFnrhGroupedPendingTest`, novo, em `src/test/kotlin/com/zeny/hotel/endofday/`, com `@EndOfDayIntegrationTest`): com a FNRH na semente desligada e N ≥ 2 submissões `PENDING` semeadas (o seed de `EndOfDayPendingSeed` ou equivalente), o fechamento grava em `end-of-day-pending` **uma** pendência com `reference = FNRH_NOT_CONFIGURED_REFERENCE`, `kind = FNRH_SUBMISSION_PENDING` e `message = "FNRH_SUBMISSION_PENDING: " + detail`, com o detalhe esperado calculado das contagens por status lidas em `fnrh.report_submissions` logo antes do fechamento, e nenhuma pendência com a referência das reservas semeadas; o fechamento do dia seguinte, com a situação igual, grava de novo uma única pendência com a mesma referência; ligando a integração (configuração completa, restaurada em `finally`), o fechamento seguinte grava uma pendência por submissão semeada, com a referência = id da reserva, e nenhuma com `FNRH_NOT_CONFIGURED_REFERENCE`. O aviso de notificação do tipo sai uma vez por fechamento e sem número de reserva. Em todos os fechamentos, `GET /api/v1/reports/end-of-day-pending` lista cada submissão semeada. Comando: `./gradlew test --tests 'com.zeny.hotel.endofday.EndOfDayFnrhGroupedPendingTest'`.
- Os testes existentes que supõem uma pendência FNRH por submissão com a integração desligada (no mínimo `EndOfDayPendingIssuesTest`, `EndOfDayPendingItemsTest`, `EndOfDayPendingFormatTest`, `MilestoneM6EndToEndTest`; confira com `grep -rln FNRH_SUBMISSION_PENDING src/test`) passam: cada um passa a ligar a integração no seu cenário (restaurando em `finally`) ou a afirmar o item agrupado, preservando o que ele já provava (formato, minimização, filtro pelas próprias referências). Nenhuma asserção é apagada sem substituta; o relatório do desenvolvedor lista cada teste alterado e por quê.
- `ModularityTest` e `ReportingViewsOnlyTest` verdes, `api/openapi.yaml` sem diferença (`./gradlew checkOpenApi`).

**Verificação da tarefa:** `timeout 25m ./gradlew test --tests 'com.zeny.hotel.reporting.*' --tests 'com.zeny.hotel.endofday.*' --tests 'com.zeny.hotel.MilestoneM6EndToEndTest' --tests 'com.zeny.hotel.ModularityTest' && timeout 10m ./gradlew lint checkOpenApi`.
