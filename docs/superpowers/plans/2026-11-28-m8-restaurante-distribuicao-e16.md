# M8 E16 — Expurgo dos dados sensíveis da FNRH — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada `### Task` é uma fatia vertical; os passos são de cada implementador (TDD).

**Goal:** um job semanal do `guests` apaga raça/cor, deficiência e a descrição de gênero 30 dias depois do fim da última estadia (Q-07, RN-19), retido por estadia em curso e por submissão da FNRH ainda por enviar, com modo simulação, trilha, métrica, alerta, e nascendo em simulação em produção.

**Architecture:** o `guests` é dono do dado e do job; ele não depende de `reservations` nem de `fnrh`: declara duas portas na raiz (modelo `GuestActiveStayCheck`), implementadas por `reservations` (estadia em curso e fim da última estadia) e por `fnrh` (submissão que retém o expurgo). Cada perfil é expurgado na sua transação, com o perfil travado e as portas consultadas de novo dentro dela. Modo por configuração (`OFF`, `SIMULATE`, `PURGE`), `SIMULATE` no `prod` e no override de produção até o usuário ligar.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, ShedLock 7, Micrometer, Flyway 12, Testcontainers 2, Prometheus (`promtool`).

**Spec:** seção "E16 — Expurgo dos dados sensíveis da FNRH" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace) + SPEC RN-19, RN-20, Q-07 (§10), §9 (Fase 2) + ARCHITECTURE §3.1, §11, §13, §16 + nota do brain `ZenyHotelManager - Módulo guests` ("Dados sensíveis da FNRH", "Anonimização", "Descrição de gênero") e `ZenyHotelManager - Módulo fnrh`.

**Riscos:** dado pessoal ou segredo; migração ou escrita destrutiva de dados; concorrência.

## Global Constraints

- `guests` não depende de `reservations` nem de `fnrh` (`ModularityTest`); as portas ficam na raiz do `guests`, as implementações nos módulos de cima (como `ReservationsActiveStayCheck`).
- Contrato: só acréscimo; enum de resposta sai como `x-extensible-enum`; `pattern` válido em ECMA-262; sem `DELETE`; `api/openapi.yaml` regenerado com `./gradlew updateOpenApi`, nunca à mão.
- Produção antes do gate: migração só aditiva (coluna nova anulável), sem reescrever dado existente na migração.
- Nenhum dado pessoal em log, trilha, métrica, `toString`, notificação ou resposta: só contagens, modo, datas de corte e ids técnicos de execução (nunca id de hóspede na trilha da execução).
- Sem biblioteca nova. Sem `HealthIndicator` novo (status por métrica).
- Documentação em pt-BR; código, API e banco em inglês (D17). A referência técnica nunca vai ao `CLAUDE.md`.
- Todo comando de build/teste com limite de tempo (`timeout 1800 ./gradlew ...`); nenhum laço de espera.

## Decisões da etapa (rulings do orquestrador, revisáveis pelo usuário)

- **D-E16-1 — Data de referência do prazo:** `referenceDate = max(data, no fuso do hotel, do último check-out do hóspede em qualquer reserva; data de gravação dos dados sensíveis)`. A data de gravação é a coluna nova `guests.guest.sensitive_data_recorded_at` (anulável; nula nos perfis já existentes, que usam `created_at`). O expurgo vence quando `hoje (fuso do hotel, Clock) >= referenceDate + retention` (padrão `P30D`). Prós: segue a Q-07 ("30 dias após o checkout") e nunca apaga dado recém-coletado de quem ainda não se hospedou. Contra: uma coluna nova (aditiva).
- **D-E16-2 — Reserva futura não retém:** hóspede só com reserva futura (sem estadia em curso) entra no prazo normal; na chegada, a recepção pede os dados de novo (a validação local da FNRH acusa `REQUIRED`). Prós: minimização (RN-19, LGPD art. 6º III), regra simples. Contra: dado pedido de novo a quem volta.
- **D-E16-3 — Descrição de gênero (M5 E15) segue o mesmo prazo:** é dado sensível (identidade de gênero); sai junto, e o gênero `OTHER` fica (sem descrição a FNRH acusa `person.genderDescription`/`REQUIRED`).
- **D-E16-4 — Retenção pela FNRH:** `BLOCKING` (retém sem teto): o hóspede participa de reserva com submissão `PENDING` e a integração da FNRH está configurada (a enviar ou em nova tentativa). `CAPPED` (retém só até o teto): submissão `FAILED` ou `INVALID`, ou `PENDING` com a integração **não** configurada (E19: elas ficam `PENDING` para sempre; sem esta regra nenhum dado seria expurgado em produção). Teto `fnrh-hold-cap` (padrão `P30D`) contado a partir do vencimento do expurgo. Passado o teto, expurga; a submissão continua como está e segue na lista de pendências da FNRH (`GET /api/v1/fnrh/submissions` e o fechamento do dia).
- **D-E16-5 — Estadia em curso retém sem teto:** hóspede de reserva `IN_HOUSE` ainda sem check-out próprio não é expurgado.
- **D-E16-6 — Titular inteiro:** as portas recebem o perfil e a cadeia dos absorvidos por ele em mesclagens (`GuestsDirectory.absorbedChain`), como a anonimização; um perfil `MERGED` com dado sensível é tratado pela cadeia do sobrevivente.
- **D-E16-7 — Produção nasce em `SIMULATE`:** o job agendado roda e grava na trilha as contagens, sem escrever no perfil, até o usuário trocar `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` para `PURGE` no host.
- **D-E16-8 — Trilha:** uma entrada por execução (`guests.sensitive-data-purge.run`, `userId` nulo = sistema) e uma por simulação pedida pela API (`guests.sensitive-data-purge.simulate`, com o usuário), com modo e contagens, sem id de hóspede. A escrita técnica no perfil não gera entrada por perfil.

## Review Focus

- Corrida entre o expurgo e um check-in, um `PUT /{id}/sensitive-data` ou uma mesclagem do mesmo perfil: o expurgo trava o perfil, reconsulta as portas e a data de referência dentro da transação; o dado regravado depois do corte não é apagado (Task 1, teste de corrida; Task 2, teste com check-in no meio).
- Integração da FNRH desligada em produção: `PENDING` não pode reter para sempre (Task 2, teste `PENDING` sem integração → expurga depois do teto).
- Valor cifrado ilegível (chave retirada do anel) num perfil vencido: o expurgo não precisa decifrar; anula a coluna e conta (Task 1, teste com `sensitive_data` de chave desconhecida).
- Simulação nunca escreve: nem perfil, nem versão, nem `sensitive_data_recorded_at` (Task 1, teste que compara a linha antes e depois).
- Configuração inválida (`mode` desconhecido, `retention` ou `fnrh-hold-cap` negativos ou zero) impede o boot com mensagem clara, em vez de expurgar com prazo errado (Task 1, teste de propriedades).

---

### Task 1: Expurgo no `guests` (portas, serviço, job, simulação, métrica, trilha)

**Objetivo:** o `guests` decide e executa o expurgo pelas duas portas, com modos, ShedLock, métrica e trilha, e expõe a simulação na API.

**Tamanho:** ~55 min; ~9 arquivos de produção.

**Depende de:** nenhuma.

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/guests/` (raiz, `application/`, `infrastructure/`, `web/`, `domain/Guest.kt`), `src/main/resources/db/migration/guests/`, `src/main/resources/application.yaml`, `api/openapi.yaml`, `src/test/kotlin/com/zeny/hotel/guests/`, `src/test/kotlin/com/zeny/hotel/testsupport/` (adiamento do job).

**Interfaces (produz):**

```kotlin
// com.zeny.hotel.guests (raiz), arquivo novo GuestsRetention.kt
/** Estadia do titular para o prazo do expurgo (Q-07). Implementada por `reservations`. */
interface GuestStayHistory {
    /** Para os perfis [guestIds] (um titular inteiro): se algum está hospedado agora e a data do último check-out. */
    fun stayStatus(guestIds: List<GuestId>): GuestStayStatus
}
data class GuestStayStatus(val inHouse: Boolean, val lastCheckOutOn: LocalDate?)

/** Retenção do expurgo por submissão da FNRH (D-E16-4). Implementada por `fnrh`. */
interface GuestFnrhPurgeHold {
    /** Para os perfis [guestIds] (um titular inteiro): a retenção mais forte, ou null. */
    fun hold(guestIds: List<GuestId>): FnrhPurgeHold?
}
enum class FnrhPurgeHold { BLOCKING, CAPPED }
```

- Sem nenhum bean de uma porta, ela responde "sem estadia" / "sem retenção" (lista vazia de beans; o `guests` não exige implementação). Com vários beans, vale o mais forte (`inHouse` de qualquer um; maior `lastCheckOutOn`; `BLOCKING` > `CAPPED`).
- Configuração `zeny.guests.sensitive-data-purge`: `mode` (`OFF` | `SIMULATE` | `PURGE`; padrão do `application.yaml` base `SIMULATE`, `local` `PURGE`, `prod` `${ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE:SIMULATE}`), `retention` (`P30D`), `fnrh-hold-cap` (`P30D`), `cron` (`0 30 4 * * MON`, fuso do hotel como nos outros crons do projeto). Inválida impede o boot.
- Job `GuestSensitiveDataPurgeJob` (`guests/infrastructure/`), ShedLock `guests-sensitive-data-purge`; `OFF` não roda nada. Método de teste `purgeNow(): SensitiveDataPurgeResult` e adiamento nos testes como o `GUESTS_REKEY_DEFERRED`.
- `data class SensitiveDataPurgeResult(val mode, val cutoffDate: LocalDate, val purged: Int, val notDue: Int, val heldInHouse: Int, val heldFnrh: Int, val heldWithinCap: Int, val purgedPastCap: Int, val failed: Int)` — `purgedPastCap` também conta em `purged`; em `SIMULATE`, `purged` é "seria expurgado".
- Métricas: gauge `zeny.guests.sensitive-data.purge.held` (vencidos e retidos: `heldInHouse + heldFnrh + heldWithinCap`), gauge `zeny.guests.sensitive-data.purge.past-cap` (`purgedPastCap` da última execução), ambos `NaN` antes da primeira execução.
- API: `GET /api/v1/guests/sensitive-data-purge/simulation` → `200` com `SensitiveDataPurgeSimulationResponse {asOf, mode, cutoffDate, retentionDays, fnrhHoldCapDays, wouldPurge, notDue, heldInHouse, heldFnrh, heldWithinCap, wouldPurgePastCap}` (`mode` como `x-extensible-enum`); permissão nova `guests.sensitive-data-purge.simulate` (escopo só `ALL`, sugerida ao modelo de role do Gerente, como `guests.data.export`); nunca escreve no perfil.
- Expurgo de um perfil: `sensitive_data`, `gender_description` e `sensitive_data_recorded_at` a `NULL`, versão do perfil incrementada (o `ETag` muda); gênero e demais campos intocados.
- `sensitive_data_recorded_at` = `Clock` na gravação de `sensitive_data` não nulo (`POST`, `PUT /{id}/sensitive-data`) e de `gender_description` não nulo (`POST`, `PUT /{id}`); a mesclagem leva o maior dos dois quando o dado vem do absorvido.

- [ ] **Step 1:** testes que falham, em `src/test/kotlin/com/zeny/hotel/guests/GuestSensitiveDataPurgeTest.kt` (`@IntegrationTest`, `MutableClock`, beans de teste das duas portas controláveis pelo teste):
  - `purges after retention and not before`: check-out de teste em D; em D+29 `purged == 0` e a coluna continua; em D+30 `purged == 1`, `sensitive_data`, `gender_description` e `sensitive_data_recorded_at` nulos, gênero `OTHER` mantido, versão +1.
  - `in house is held and purged on the next run after check-out`.
  - `blocking fnrh hold holds without cap`; `capped hold holds until cap then purges and counts past cap` (D+30+29 retido, D+30+30 expurgado, `purgedPastCap == 1`).
  - `recorded after check-out restarts the deadline` (D-E16-1); `profile without stay uses created_at or recorded_at`.
  - `merged chain is passed whole to the ports` (D-E16-6).
  - `rerun changes nothing` (segunda execução: `purged == 0`, linha idêntica); `runs once under ShedLock` (duas chamadas concorrentes do método agendado: uma execução).
  - `simulate never writes` (linha, versão e trilha do perfil iguais; contagens certas); `off does nothing`.
  - `unreadable ciphertext is purged without decrypting`.
  - `concurrent sensitive-data write after cutoff survives` (gravação em outra transação depois do corte do perfil: valor novo fica).
  - `audit has counts and no personal data` (entrada `guests.sensitive-data-purge.run`, `userId` nulo, sem id/nome/valor do hóspede); `metrics report held and past cap` (NaN antes, valores depois).
  - API: `simulation requires permission` (`403` sem ela), `simulation returns counts and audits` (`guests.sensitive-data-purge.simulate` com o usuário).
  - `invalid configuration fails startup` (`mode` desconhecido, `retention` `P0D`, `fnrh-hold-cap` negativo).
- [ ] **Step 2:** `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.guests.GuestSensitiveDataPurgeTest'` → FAIL (classes inexistentes).
- [ ] **Step 3:** migração aditiva `V2026_11_28_2000__add_guest_sensitive_data_recorded_at.sql` (coluna anulável; o `guest_anonymized_ck` passa a exigir a coluna nula no anonimizado, sem tocar linhas); portas, propriedades validadas, serviço (`application/GuestSensitiveDataPurgeService.kt`: lista candidatos com dado sensível ou descrição por id em lotes, um perfil por transação com `guestsForUpdate`, reconsulta), job, métricas, trilha, controller e DTOs, permissão; `./gradlew updateOpenApi`.
- [ ] **Step 4:** o teste do Step 1 → PASS; `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.guests.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.persistence.*'` → PASS; `timeout 900 ./gradlew lint checkOpenApi` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- Depois do prazo apaga, antes não, com `MutableClock` → `GuestSensitiveDataPurgeTest` (`purges after retention and not before`).
- Hospedado e retenção `BLOCKING` não expurgam e entram na execução seguinte sem a condição → `in house is held…`, `blocking fnrh hold…`.
- `CAPPED` só até o teto, depois expurga e conta → `capped hold…`.
- Reexecução não muda nada; ShedLock → `rerun changes nothing`, `runs once under ShedLock`.
- Simulação lista contagens sem escrever, sob permissão própria → `simulate never writes`, `simulation requires permission`, `simulation returns counts and audits`.
- Trilha por execução com contagens, sem dado pessoal → `audit has counts and no personal data`.
- Métrica do retido → `metrics report held and past cap`.
- `guests` sem dependência nova → `./gradlew test --tests 'com.zeny.hotel.ModularityTest'`.

### Task 2: Implementações das portas em `reservations` e `fnrh`, ponta a ponta

**Objetivo:** as portas respondem com o estado real das reservas e das submissões, e o expurgo funciona ponta a ponta com check-out, FNRH e o retorno do hóspede.

**Tamanho:** ~45 min; ~4 arquivos de produção.

**Depende de:** Task 1 (usa `GuestStayHistory`, `GuestStayStatus`, `GuestFnrhPurgeHold`, `FnrhPurgeHold`, `GuestSensitiveDataPurgeJob.purgeNow()`).

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/reservations/` (`application/`, `infrastructure/JdbcBookingStore.kt`, e `ReservationsApi.kt` só se o `fnrh` precisar de uma consulta nova), `src/main/kotlin/com/zeny/hotel/fnrh/` (`application/`, `infrastructure/`), `src/test/kotlin/com/zeny/hotel/reservations/`, `src/test/kotlin/com/zeny/hotel/fnrh/`.

**Interfaces:**
- Consome: as portas da Task 1.
- Produz: `ReservationsGuestStayHistory : GuestStayHistory` (`inHouse` = algum perfil é hóspede de reserva `IN_HOUSE` sem `checked_out_at` próprio; `lastCheckOutOn` = maior `checked_out_at` dos perfis em qualquer reserva, convertido para a data no fuso do hotel; trava os perfis como o `ReservationsActiveStayCheck`). `FnrhGuestPurgeHold : GuestFnrhPurgeHold` (submissões das reservas em que algum perfil é titular ou hóspede: `BLOCKING` se há `PENDING` com a integração configurada; `CAPPED` se há `FAILED`/`INVALID`, ou `PENDING` sem integração configurada; senão `null`). Se o `fnrh` não tiver como achar as reservas de um hóspede, acrescenta à `ReservationsApi` `reservationIdsOfGuests(guestIds: Collection<GuestId>): Set<ReservationId>` (titular ou hóspede, qualquer situação).

- [ ] **Step 1:** testes que falham:
  - `src/test/kotlin/com/zeny/hotel/reservations/ReservationsGuestStayHistoryTest.kt`: `in house guest reports in house`; `checked out guest reports last check-out date in hotel zone` (check-out às 23:30 de Brasília → a data local, não a UTC); `guest who left a shared reservation earlier is not in house`; `cancelled and no-show do not count as check-out`.
  - `src/test/kotlin/com/zeny/hotel/fnrh/FnrhGuestPurgeHoldTest.kt`: `pending with integration configured is blocking`; `pending without integration is capped`; `failed and invalid are capped`; `sent cancelled dismissed do not hold`; `blocking wins over capped`.
  - `src/test/kotlin/com/zeny/hotel/fnrh/FnrhSensitiveDataPurgeEndToEndTest.kt`: check-in e check-out reais com dados sensíveis; `MutableClock` +30 dias → expurgado; submissão `PENDING` com integração configurada → retido e expurgado na execução seguinte a ela ficar `SENT`; `FAILED` passado o teto → expurgado e a submissão continua `FAILED` na lista `GET /api/v1/fnrh/submissions`; `returning purged guest gets REQUIRED without decrypt error` (nova reserva e check-in do mesmo perfil: a validação local acusa `REQUIRED` em raça/cor, deficiência e `person.genderDescription`, sem exceção de decifragem).
- [ ] **Step 2:** `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.reservations.ReservationsGuestStayHistoryTest' --tests 'com.zeny.hotel.fnrh.FnrhGuestPurgeHoldTest' --tests 'com.zeny.hotel.fnrh.FnrhSensitiveDataPurgeEndToEndTest'` → FAIL.
- [ ] **Step 3:** implementar os dois beans (e a consulta da `ReservationsApi`, se necessária).
- [ ] **Step 4:** os testes do Step 2 → PASS; `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.fnrh.*' --tests 'com.zeny.hotel.reservations.*' --tests 'com.zeny.hotel.guests.*'` → PASS; `timeout 900 ./gradlew lint checkOpenApi` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- Hospedado ou com submissão a enviar/em nova tentativa não é expurgado e entra na execução seguinte → `FnrhSensitiveDataPurgeEndToEndTest`.
- `FAILED`/`INVALID` só até o teto, e o caso segue na lista de pendências da FNRH → `FnrhSensitiveDataPurgeEndToEndTest`.
- Hóspede expurgado que volta: `REQUIRED`, sem erro de decifragem → `returning purged guest gets REQUIRED without decrypt error`.
- `guests` não depende de `reservations` nem de `fnrh` → `ModularityTest`.

### Task 3: Alerta, produção e documentação

**Objetivo:** o expurgo retido gera alerta; o `prod` e o override de produção nascem em `SIMULATE`; a operação sabe simular, revisar e ligar; ARCHITECTURE e SPEC refletem a decisão.

**Tamanho:** ~35 min; ~2 arquivos de produção (`application.yaml` já na Task 1; aqui `docker/compose.prod.yaml` e `docker/prometheus/alerts.yaml`) + documentos.

**Depende de:** Task 1 (nomes das métricas e da variável `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE`).

**Áreas tocadas:** `docker/prometheus/alerts.yaml`, `docker/prometheus/test/alerts-test.yaml`, `docker/compose.prod.yaml` (e o pré-voo em `docker/prod/` se ele lista as variáveis), `docs/operacao/implantacao.md`, `docs/operacao/backup-e-restauracao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/ARCHITECTURE.md` (§13, e §3.1 se a tabela lista portas), `docs/SPEC.md` (RN-19 e §9), `README.md` (se lista os jobs ou permissões), testes do perfil `prod` em `src/test/kotlin/` (o teste que já confere o `prod`, como o `ProductionProfileApiTest`, ou um novo).

**Interfaces:** consome as métricas `zeny_guests_sensitive_data_purge_held` e `zeny_guests_sensitive_data_purge_past_cap` e a variável `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` (Task 1).

- [ ] **Step 1:** testes que falham: em `docker/prometheus/test/alerts-test.yaml`, `ZenyGuestSensitiveDataPurgeHeld` (`held > 0` por 1 h, `warning`) dispara e não dispara com `0` nem com `NaN`; `ZenyGuestSensitiveDataPurgedPastCap` (`past_cap > 0`, `warning`, descrição mandando conferir a pendência da FNRH). Teste do perfil `prod`: sem a variável, `zeny.guests.sensitive-data-purge.mode` é `SIMULATE`; teste ou autoteste do override: o serviço `api` do `docker/compose.prod.yaml` passa `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` com padrão `SIMULATE` (mesmo padrão das variáveis já conferidas no repositório).
- [ ] **Step 2:** `timeout 600 bash docker/prometheus/test/run-rules-test.sh` → FAIL; teste do `prod` → FAIL.
- [ ] **Step 3:** regras, override, documentos: `implantacao.md` com a seção "Expurgo dos dados sensíveis da FNRH" (rodar a simulação pela API com um usuário de permissão `guests.sensitive-data-purge.simulate`, ler a entrada semanal da trilha, revisar as contagens, ligar com `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=PURGE` e recriar a `api`, voltar a `SIMULATE`); `backup-e-restauracao.md`: o dado expurgado continua nos backups até a retenção deles vencer (o prazo de retenção que o documento já dá) e, depois de uma restauração, rodar o expurgo (o job semanal reaplica; o passo manual é reiniciar a `api` em `PURGE` e conferir a métrica); `checklist-inauguracao-minima.md`: item "expurgo em `SIMULATE`; revisar a simulação antes de ligar"; ARCHITECTURE §13: linha do job (semanal, ShedLock `guests-sensitive-data-purge`) e as decisões D-E16-1 a D-E16-8 em resumo; SPEC RN-19 e §9 com o expurgo implementado.
- [ ] **Step 4:** `timeout 600 bash docker/prometheus/test/run-rules-test.sh` → PASS; teste do `prod` → PASS; `timeout 900 ./gradlew lint` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- O expurgo retido gera alerta → `run-rules-test.sh`.
- `prod` e override nascem em `SIMULATE`; `implantacao.md` diz como simular, revisar e ligar → teste do `prod` e do override + inspeção registrada no handoff.
- ARCHITECTURE §13 e SPEC §9 refletem a decisão → diff.
- Build, testes e contrato → gate `./gradlew build` e `.github/scripts/check-api-breaking.sh main` (orquestrador, fim da etapa).
