# M8 E16 — Expurgo dos dados sensíveis da FNRH — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada `### Task` é uma fatia vertical; os passos são de cada implementador (TDD).

**Goal:** um job semanal do `guests` apaga raça/cor, deficiência e a descrição de gênero 30 dias depois do fim da última estadia (Q-07, RN-19), retido por estadia em curso e por submissão da FNRH ainda por enviar, com modo simulação, trilha, métrica, alerta, e nascendo em simulação em produção.

**Architecture:** o `guests` é dono do dado e do job; ele não depende de `reservations` nem de `fnrh`: declara duas portas na raiz (modelo `GuestActiveStayCheck`), implementadas por `reservations` (estadia em curso e instante do último check-out) e por `fnrh` (submissão que retém o expurgo). O prazo é calculado em instantes (sem fuso do hotel, que o `guests` não conhece). Cada titular é expurgado na sua transação, com as linhas travadas e escritas por JDBC (sem carregar a entidade, que decifraria o valor) e as portas consultadas de novo dentro dela. Modo por configuração (`OFF`, `SIMULATE`, `PURGE`), `SIMULATE` no `prod` e no override de produção até o usuário ligar.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Modulith 2.1, ShedLock 7, Micrometer, Flyway 12, Testcontainers 2, Prometheus (`promtool`).

**Spec:** seção "E16 — Expurgo dos dados sensíveis da FNRH" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace) + SPEC RN-19, RN-20, Q-07 (§10), §9 (Fase 2) + ARCHITECTURE §3.1, §11, §13, §16 + nota do brain `ZenyHotelManager - Módulo guests` ("Dados sensíveis da FNRH", "Anonimização", "Descrição de gênero") e `ZenyHotelManager - Módulo fnrh`.

**Riscos:** autenticação ou autorização (permissão e endpoint novos); dado pessoal ou segredo; migração ou escrita destrutiva de dados; concorrência.

## Global Constraints

- `guests` não depende de `reservations` nem de `fnrh` (`ModularityTest`); `GuestsModule.allowedDependencies` não muda; as portas ficam na raiz do `guests`, as implementações nos módulos de cima (como `ReservationsActiveStayCheck`).
- Contrato: só acréscimo; enum de resposta sai como `x-extensible-enum`; `pattern` válido em ECMA-262; sem `DELETE`; `api/openapi.yaml` regenerado com `./gradlew updateOpenApi`, nunca à mão.
- Produção antes do gate: migração só aditiva (coluna nova anulável), sem reescrever dado existente nem reforçar `CHECK` existente (a imagem anterior precisa continuar funcionando com o banco novo, ARCHITECTURE §11).
- Nenhum dado pessoal em log, trilha, métrica, `toString`, notificação ou resposta: só contagens, modo, instantes de corte e ids técnicos (nunca id de hóspede na trilha da execução).
- Sem biblioteca nova. Sem `HealthIndicator` novo (status por métrica). Todo `@Scheduled` do projeto usa `fixedDelayString` + `initialDelayString`; sem cron.
- Documentação em pt-BR; código, API e banco em inglês (D17). A referência técnica nunca vai ao `CLAUDE.md`.
- Todo comando de build/teste com limite de tempo (`timeout 1800 ./gradlew ...`); nenhum laço de espera.

## Decisões da etapa (rulings do orquestrador, revisáveis pelo usuário)

- **D-E16-1 — Referência do prazo, em instantes:** `reference = max(último check-out do hóspede em qualquer reserva, sensitive_data_recorded_at ?: created_at)`; vence quando `Clock.instant() >= reference + retention` (padrão `P30D`). `sensitive_data_recorded_at` é coluna nova anulável de `guests.guest`, gravada pelo domínio (`Guest`) só quando `sensitive_data` passa a um valor novo não nulo, ou `gender_description` muda para um valor não nulo (não num `PUT` que reenvia a mesma descrição). Prós: segue a Q-07 e nunca apaga dado recém-coletado de quem ainda não se hospedou. Contra: uma coluna nova.
- **D-E16-2 — Reserva futura não retém:** hóspede só com reserva futura entra no prazo normal; na chegada a recepção pede os dados de novo (a validação local da FNRH acusa `person.race`/`REQUIRED`, levado ao envio pelo erro neutro `person.sensitiveData`/`INVALID_VALUE` do M5, e `person.genderDescription`/`REQUIRED`; a deficiência nula não é exigida). Prós: minimização (RN-19, LGPD art. 6º III). Contra: dado pedido de novo a quem volta.
- **D-E16-3 — Descrição de gênero (M5 E15) segue o mesmo prazo:** é dado sensível; sai junto, e o gênero `OTHER` fica (sem descrição a FNRH acusa `person.genderDescription`/`REQUIRED`).
- **D-E16-4 — Retenção pela FNRH, por reserva, só com a integração configurada:** para cada reserva em que algum perfil do titular é titular ou hóspede, olha a cabeça não resolvida da fila (a de menor `(causal_version, operation_rank, sequence)` entre `PENDING`/`FAILED`/`INVALID`). Cabeça `PENDING` → `BLOCKING` (retém sem teto). Cabeça `FAILED` ou `INVALID` → `CAPPED` (a reserva inteira, inclusive os `PENDING` parados atrás dela). Com a integração **não** configurada, nenhuma submissão retém (os `PENDING` nunca seriam enviados; reter dobraria o prazo da Q-07). `CAPPED` retém só até `reference + retention + fnrh-hold-cap` (padrão `P30D`); passado o teto, expurga, e a submissão continua como está, na lista de pendências da FNRH (`GET /api/v1/fnrh/submissions` e o fechamento do dia). Mais forte entre reservas: `BLOCKING` > `CAPPED`.
- **D-E16-5 — Estadia em curso retém sem teto:** hóspede de reserva `IN_HOUSE` ainda sem check-out próprio não é expurgado.
- **D-E16-6 — Titular inteiro:** itera por titular `ACTIVE` (o perfil e a cadeia dos absorvidos, `GuestsDirectory.absorbedChain`), com as linhas travadas em ordem de id como a anonimização; as portas recebem a cadeia inteira; o expurgo limpa o dado sensível do titular e dos absorvidos (o `absorb` não o limpa hoje).
- **D-E16-7 — Produção nasce em `SIMULATE`:** o job agendado roda e grava na trilha as contagens, sem escrever no perfil, até o usuário trocar `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` para `PURGE` no host.
- **D-E16-8 — Trilha:** uma entrada por execução (`guests.sensitive-data-purge.run`, `userId` nulo = sistema) e uma por simulação pedida pela API (`guests.sensitive-data-purge.simulate`, com o usuário), com modo e contagens, sem id de hóspede. A escrita técnica no perfil não gera entrada por perfil.

## Review Focus

- Corrida entre o expurgo e um check-in, um `PUT /{id}/sensitive-data` ou uma mesclagem do mesmo titular: o expurgo trava as linhas, reconsulta as portas e a referência dentro da transação; o dado regravado depois do corte não é apagado (Task 1, teste de corrida; Task 2, teste com check-in no meio).
- Integração da FNRH desligada em produção: `PENDING` não retém (Task 2, teste `pending without integration does not hold`).
- Valor cifrado ilegível (chave retirada do anel) num perfil vencido: o expurgo não decifra; anula a coluna e conta (Task 1).
- Simulação nunca escreve nem trava: linha, versão e `sensitive_data_recorded_at` iguais (Task 1; Task 3 pela API).
- Configuração inválida (`mode` desconhecido, `retention` ou `fnrh-hold-cap` zero, negativos ou com fração de dia) impede o boot com mensagem clara (Task 1).

---

### Task 1: Expurgo no `guests` (portas, serviço, job, métrica, trilha)

**Objetivo:** o `guests` decide e executa o expurgo pelas duas portas, com modos, ShedLock, métrica e trilha.

**Tamanho:** ~55 min; ~10 arquivos de produção.

**Depende de:** nenhuma.

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/guests/` (raiz, `application/`, `infrastructure/`, `domain/Guest.kt`), `src/main/resources/db/migration/guests/`, `src/main/resources/application.yaml`, `src/test/kotlin/com/zeny/hotel/guests/`, `src/test/kotlin/com/zeny/hotel/testsupport/` e as listas explícitas de propriedades de teste que hoje levam `GUESTS_REKEY_DEFERRED` (o adiamento novo entra em todas).

**Interfaces (produz):**

```kotlin
// com.zeny.hotel.guests (raiz), arquivo novo GuestsRetention.kt
/** Estadia do titular para o prazo do expurgo (Q-07). Implementada por `reservations`. */
interface GuestStayHistory {
    /** Para os perfis [guestIds] (um titular inteiro). [forUpdate]: travar como a anonimização (o expurgo real); a simulação passa false. */
    fun stayStatus(guestIds: List<GuestId>, forUpdate: Boolean): GuestStayStatus
}
data class GuestStayStatus(val inHouse: Boolean, val lastCheckOutAt: Instant?)

/** Retenção do expurgo por submissão da FNRH (D-E16-4). Implementada por `fnrh`. */
interface GuestFnrhPurgeHold {
    /** Para os perfis [guestIds] (um titular inteiro): a retenção mais forte, ou null. */
    fun hold(guestIds: List<GuestId>): FnrhPurgeHold?
}
enum class FnrhPurgeHold { BLOCKING, CAPPED }
```

- Sem nenhum bean de uma porta, ela responde "sem estadia" / "sem retenção" (o `guests` não exige implementação). Com vários beans, vale o mais forte (`inHouse` de qualquer um; maior `lastCheckOutAt`; `BLOCKING` > `CAPPED`).
- Configuração `zeny.guests.sensitive-data-purge` (classe de propriedades validada): `mode` (`OFF` | `SIMULATE` | `PURGE`; base `SIMULATE`, `local` `PURGE`, `prod` `${ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE:SIMULATE}`), `retention` (`P30D`), `fnrh-hold-cap` (`P30D`), `interval` (`P7D`), `initial-delay` (`PT15M`). Durações em dias inteiros e positivas; inválida impede o boot.
- Serviço `application/GuestSensitiveDataPurgeService.kt`: `fun run(mode: SensitiveDataPurgeMode): SensitiveDataPurgeResult` (em `SIMULATE` não trava nem escreve; chama as portas com `forUpdate = false`) — consumido pelo job e, na Task 3, pela API.
- Job `infrastructure/GuestSensitiveDataPurgeJob.kt`: `fixedDelayString`/`initialDelayString`, ShedLock `guests-sensitive-data-purge` (`lockAtMostFor` `PT1H`); `OFF` não faz nada; `fun purgeNow(): SensitiveDataPurgeResult?` para testes; adiamento nos testes como o `GUESTS_REKEY_DEFERRED` (constante nova no `testsupport`).
- `data class SensitiveDataPurgeResult(val mode: SensitiveDataPurgeMode, val asOf: Instant, val purged: Int, val notDue: Int, val heldInHouse: Int, val heldFnrhBlocking: Int, val heldFnrhCapped: Int, val purgedPastCap: Int, val failed: Int)` — contagens por titular; `purgedPastCap` também conta em `purged`; em `SIMULATE`, `purged` é "seria expurgado".
- Métricas: gauge `zeny.guests.sensitive-data.purge.held` com a tag `reason` (`in_house`, `fnrh_blocking`, `fnrh_capped`) e gauge `zeny.guests.sensitive-data.purge.past-cap` (`purgedPastCap` da última execução, em qualquer modo), todos `NaN` antes da primeira execução.
- Expurgo de um titular: por JDBC, `SELECT … FOR UPDATE` das linhas em ordem de id e `UPDATE guests.guest SET sensitive_data = NULL, gender_description = NULL, sensitive_data_recorded_at = NULL, version = version + 1, updated_at = <Clock>` (vale para `ACTIVE` e `MERGED`); gênero e demais campos intocados; nunca decifra.
- `Guest.anonymize` também limpa `sensitive_data_recorded_at`.

- [ ] **Step 1:** testes que falham, em `src/test/kotlin/com/zeny/hotel/guests/GuestSensitiveDataPurgeTest.kt` (`@IntegrationTest`, `MutableClock`, beans de teste das duas portas controláveis pelo teste):
  - `purges after retention and not before`: check-out de teste em T; em T+29d `purged == 0` e a coluna continua; em T+30d `purged == 1`, `sensitive_data`, `gender_description` e `sensitive_data_recorded_at` nulos, gênero `OTHER` mantido, versão +1.
  - `in house is held and purged on the next run after check-out`.
  - `blocking fnrh hold holds without cap`; `capped hold holds until cap then purges and counts past cap` (T+59d retido, T+60d expurgado, `purgedPastCap == 1`).
  - `recorded after check-out restarts the deadline`; `profile without stay uses recorded_at or created_at`; `resending the same gender description does not restart the deadline` (`PUT /{id}` com a mesma descrição e outro telefone: `sensitive_data_recorded_at` igual).
  - `merged chain is passed whole to the ports and absorbed data is purged`.
  - `rerun changes nothing` (segunda execução: `purged == 0`, linha idêntica); `runs once under ShedLock` (duas chamadas concorrentes do método agendado, com a primeira segura por um latch no bean de teste da porta: uma execução).
  - `simulate never writes nor locks` (linha, versão e trilha do perfil iguais; contagens certas; as portas recebem `forUpdate = false`); `off does nothing`.
  - `unreadable ciphertext is purged without decrypting`.
  - `concurrent sensitive-data write after cutoff survives` (gravação em outra transação depois do corte do perfil: valor novo fica).
  - `anonymize clears recorded_at`.
  - `audit has counts and no personal data` (entrada `guests.sensitive-data-purge.run`, `userId` nulo, sem id/nome/valor do hóspede); `metrics report held by reason and past cap` (NaN antes, valores depois).
  - `invalid configuration fails startup` (`mode` desconhecido, `retention` `P0D`, `fnrh-hold-cap` negativo, `retention` `PT36H`).
- [ ] **Step 2:** `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.guests.GuestSensitiveDataPurgeTest'` → FAIL (classes inexistentes).
- [ ] **Step 3:** migração aditiva `V2026_11_28_2000__add_guest_sensitive_data_recorded_at.sql` (coluna anulável, sem `CHECK` novo nem reforçado); domínio, portas, propriedades, serviço, job, métricas, trilha.
- [ ] **Step 4:** o teste do Step 1 → PASS; `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.guests.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.persistence.*'` → PASS; `timeout 900 ./gradlew lint` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- Depois do prazo apaga, antes não, com `MutableClock` → `GuestSensitiveDataPurgeTest` (`purges after retention and not before`).
- Hospedado e retenção `BLOCKING` não expurgam e entram na execução seguinte sem a condição → `in house is held…`, `blocking fnrh hold…`.
- `CAPPED` só até o teto, depois expurga e conta → `capped hold…`.
- Reexecução não muda nada; ShedLock → `rerun changes nothing`, `runs once under ShedLock`.
- Trilha por execução com contagens, sem dado pessoal → `audit has counts and no personal data`.
- Métrica do retido → `metrics report held by reason and past cap`.
- `guests` não depende de `reservations` nem de `fnrh` → `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.ModularityTest'`.

### Task 2: Implementações das portas em `reservations` e `fnrh`, ponta a ponta

**Objetivo:** as portas respondem com o estado real das reservas e das submissões, e o expurgo funciona ponta a ponta com check-out, FNRH e o retorno do hóspede.

**Tamanho:** ~45 min; ~4 arquivos de produção.

**Depende de:** Task 1 (usa `GuestStayHistory`, `GuestStayStatus`, `GuestFnrhPurgeHold`, `FnrhPurgeHold`, `GuestSensitiveDataPurgeJob.purgeNow()`).

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/reservations/` (`application/`, `infrastructure/JdbcBookingStore.kt`, e `ReservationsApi.kt` só se o `fnrh` precisar de uma consulta nova), `src/main/kotlin/com/zeny/hotel/fnrh/` (`application/`, `infrastructure/`), `src/test/kotlin/com/zeny/hotel/reservations/`, `src/test/kotlin/com/zeny/hotel/fnrh/`.

**Interfaces:**
- Consome: as portas da Task 1.
- Produz: `ReservationsGuestStayHistory : GuestStayHistory` (`inHouse` = algum perfil é hóspede de reserva `IN_HOUSE` sem `checked_out_at` próprio; `lastCheckOutAt` = maior `checked_out_at` dos perfis em qualquer reserva; com `forUpdate`, trava os perfis como o `ReservationsActiveStayCheck`, senão só lê). `FnrhGuestPurgeHold : GuestFnrhPurgeHold` (D-E16-4: por reserva do titular, a cabeça não resolvida; `null` com a integração não configurada). Se o `fnrh` não tiver como achar as reservas de um hóspede, acrescenta à `ReservationsApi` `reservationIdsOfGuests(guestIds: Collection<GuestId>): Set<ReservationId>` (titular ou hóspede, qualquer situação).

- [ ] **Step 1:** testes que falham:
  - `src/test/kotlin/com/zeny/hotel/reservations/ReservationsGuestStayHistoryTest.kt`: `in house guest reports in house`; `checked out guest reports last check-out instant`; `guest who left a shared reservation earlier is not in house`; `cancelled and no-show do not count as check-out`; `without forUpdate takes no lock`.
  - `src/test/kotlin/com/zeny/hotel/fnrh/FnrhGuestPurgeHoldTest.kt`: `pending head with integration configured is blocking`; `pending without integration does not hold`; `failed or invalid head is capped including pendings behind it`; `sent cancelled dismissed do not hold`; `blocking reservation wins over capped reservation`.
  - `src/test/kotlin/com/zeny/hotel/fnrh/FnrhSensitiveDataPurgeEndToEndTest.kt`: check-in e check-out reais com dados sensíveis; `MutableClock` +30 dias → expurgado; submissão `PENDING` com integração configurada → retido e expurgado na execução seguinte a ela ficar `SENT`; `FAILED` passado o teto → expurgado e a submissão continua `FAILED` em `GET /api/v1/fnrh/submissions`; `returning purged guest gets REQUIRED without decrypt error` (nova reserva e check-in do mesmo perfil: a validação local acusa `REQUIRED` em raça/cor, deficiência e `person.genderDescription`, sem exceção de decifragem).
- [ ] **Step 2:** `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.reservations.ReservationsGuestStayHistoryTest' --tests 'com.zeny.hotel.fnrh.FnrhGuestPurgeHoldTest' --tests 'com.zeny.hotel.fnrh.FnrhSensitiveDataPurgeEndToEndTest'` → FAIL.
- [ ] **Step 3:** implementar os dois beans (e a consulta da `ReservationsApi`, se necessária).
- [ ] **Step 4:** os testes do Step 2 → PASS; `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.fnrh.*' --tests 'com.zeny.hotel.reservations.*' --tests 'com.zeny.hotel.guests.*'` → PASS; `timeout 900 ./gradlew lint checkOpenApi` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- Hospedado ou com submissão a enviar/em nova tentativa não é expurgado e entra na execução seguinte → `FnrhSensitiveDataPurgeEndToEndTest`.
- `FAILED`/`INVALID` só até o teto, e o caso segue na lista de pendências da FNRH → `FnrhSensitiveDataPurgeEndToEndTest`, `FnrhGuestPurgeHoldTest`.
- Hóspede expurgado que volta: `REQUIRED`, sem erro de decifragem → `returning purged guest gets REQUIRED without decrypt error`.
- `guests` não depende de `reservations` nem de `fnrh` → `ModularityTest`.

### Task 3: Simulação pela API, alerta, produção e documentação

**Objetivo:** a simulação sai pela API sob permissão própria; o expurgo retido gera alerta; o `prod` e o override de produção nascem em `SIMULATE`; a operação sabe simular, revisar e ligar; ARCHITECTURE e SPEC refletem a decisão.

**Tamanho:** ~45 min; ~6 arquivos de produção + documentos.

**Depende de:** Task 1 (`GuestSensitiveDataPurgeService.run`, `SensitiveDataPurgeResult`, métricas, `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE`).

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/guests/` (`web/`, `GuestsPermissions.kt`, configuração de permissões), `api/openapi.yaml`, `docker/prometheus/alerts.yaml`, `docker/prometheus/test/alerts-test.yaml`, `docker/compose.prod.yaml` (e o pré-voo em `docker/prod/` se ele lista as variáveis), `docs/operacao/implantacao.md`, `docs/operacao/backup-e-restauracao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/ARCHITECTURE.md` (§13), `docs/SPEC.md` (RN-19 e §9), `README.md` (se lista jobs ou permissões), testes em `src/test/kotlin/com/zeny/hotel/guests/` e do perfil `prod`.

**Interfaces:**
- Consome: `GuestSensitiveDataPurgeService.run(SensitiveDataPurgeMode.SIMULATE)`, métricas `zeny_guests_sensitive_data_purge_held{reason}` e `zeny_guests_sensitive_data_purge_past_cap`, variável `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` (Task 1).
- Produz: `GET /api/v1/guests/sensitive-data-purge/simulation` → `200` com `SensitiveDataPurgeSimulationResponse {asOf, configuredMode, retentionDays, fnrhHoldCapDays, wouldPurge, notDue, heldInHouse, heldFnrhBlocking, heldFnrhCapped, wouldPurgePastCap}` (`configuredMode` como `x-extensible-enum`); permissão nova `guests.sensitive-data-purge.simulate` (escopo só `ALL`, sugerida ao modelo de role do Gerente, como `guests.data.export`); nunca escreve no perfil; auditada `guests.sensitive-data-purge.simulate` com o usuário e as contagens.

- [ ] **Step 1:** testes que falham:
  - `src/test/kotlin/com/zeny/hotel/guests/GuestSensitiveDataPurgeApiTest.kt`: `simulation requires permission` (`403` sem ela); `simulation returns counts without writing and audits` (perfil vencido continua com o dado e a versão; entrada `guests.sensitive-data-purge.simulate` com o usuário, sem id de hóspede).
  - `docker/prometheus/test/alerts-test.yaml`: `ZenyGuestSensitiveDataPurgeHeldByFnrh` (`held{reason=~"fnrh_.*"} > 0` por 1 h, `warning`) dispara, e não dispara com `reason="in_house"`, com `0` nem com `NaN`; `ZenyGuestSensitiveDataPurgedPastCap` (`past_cap > 0`, `warning`, descrição mandando conferir a pendência da FNRH).
  - Perfil `prod`: sem a variável, `zeny.guests.sensitive-data-purge.mode` é `SIMULATE` (no teste que já confere o `prod`, como o `ProductionProfileApiTest`, ou um novo); override: teste nomeado (como os do pré-voo em `docker/prod/`) que confere que o serviço `api` do `docker/compose.prod.yaml` passa `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` com padrão `SIMULATE`.
- [ ] **Step 2:** `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.guests.GuestSensitiveDataPurgeApiTest'` → FAIL; `timeout 600 bash docker/prometheus/test/run-rules-test.sh` → FAIL; testes do `prod` → FAIL.
- [ ] **Step 3:** controller, DTOs, permissão, `./gradlew updateOpenApi`; regras; override; documentos: `implantacao.md` com a seção "Expurgo dos dados sensíveis da FNRH" (dar a permissão à role que fará a revisão se as roles já existem; rodar a simulação pela API; ler a entrada semanal `guests.sensitive-data-purge.run` da trilha; revisar as contagens; ligar com `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=PURGE` e recriar a `api`; voltar a `SIMULATE`); `backup-e-restauracao.md`: o dado expurgado continua nos backups até a retenção deles vencer (o prazo que o documento já dá) e, depois de uma restauração, o expurgo é reaplicado pela primeira execução do job (`initial-delay` depois do boot em `PURGE`), conferido pela métrica; `checklist-inauguracao-minima.md`: item "expurgo em `SIMULATE`; revisar a simulação antes de ligar"; ARCHITECTURE §13: linha do job (semanal, ShedLock `guests-sensitive-data-purge`) e as decisões D-E16-1 a D-E16-8 em resumo; SPEC RN-19 e §9 com o expurgo implementado.
- [ ] **Step 4:** os testes do Step 2 → PASS; `timeout 900 ./gradlew lint checkOpenApi` → PASS.
- [ ] **Step 5:** commit com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**

- Simulação lista contagens sem escrever, sob permissão própria → `GuestSensitiveDataPurgeApiTest`.
- O expurgo retido gera alerta → `timeout 600 bash docker/prometheus/test/run-rules-test.sh`.
- `prod` e override nascem em `SIMULATE` → testes do `prod` e do override; `implantacao.md` diz como simular, revisar e ligar → `grep -n 'ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE' docs/operacao/implantacao.md`.
- ARCHITECTURE §13 e SPEC §9 refletem a decisão → `grep -n 'guests-sensitive-data-purge' docs/ARCHITECTURE.md` e `grep -n 'expurgo' docs/SPEC.md`.
- Build, testes e contrato → gate `./gradlew build` e `.github/scripts/check-api-breaking.sh main` (orquestrador, fim da etapa).

## Revisão de arquitetura

- Veredito: **aprovado com notas** (`revisor-arquitetura`, opus, rodada 0, agente `aa4fa56cd629675b1`): 0 Crítico, 10 Importantes, 6 Menores.
- Aplicados no plano: I1 (sem cron: `interval`/`initial-delay`), I2 (prazo em instantes; `guests` sem `hotel`), I3 (trava e escrita por JDBC, sem decifrar; `ACTIVE` e `MERGED`), I4 (cabeça `FAILED`/`INVALID` torna a reserva `CAPPED`), I5 (sem integração configurada, nada retém; vai a "Decisões para o usuário"), I6 (gauge com `reason`; alerta só da FNRH), I7 (`recorded_at` só quando o valor muda, no domínio), I8 (sem reforçar `CHECK`; `anonymize` limpa a coluna), I9 (`Riscos:` com autorização; API, DTOs e permissão movidos para a Task 3), I10 (critérios da Task 3 com comando). Menores aplicados: simulação sem trava (`forUpdate`), latch no teste do ShedLock, durações em dias inteiros, iteração por titular `ACTIVE`, adiamento nas listas de propriedades de teste.
- Não verificado pelo revisor (fica para a execução): ator de sistema na trilha (`AuditRecord.userId` nulo = sistema, conferido pelo orquestrador em `shared/Auditing.kt`); permissão nova chega às roles já criadas (coberto no `implantacao.md`).
