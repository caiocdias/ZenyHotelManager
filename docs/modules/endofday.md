# endofday

Fechamento do dia (SPEC §5.13, RF-FEC-01 a RF-FEC-05, RN-21): motor de etapas idempotentes e retomáveis, uma execução por data operacional, pendências com aviso, gatilho automático e métricas. Código em `src/main/kotlin/com/zeny/hotel/endofday`; migrações em `src/main/resources/db/migration/endofday/`.

A lista das etapas e o agendamento estão em `docs/ARCHITECTURE.md` §13; a trava da data operacional (`lockBusinessDate`) e o `lock_timeout` global, em §11; o custo da transação da etapa no download offline, em §9; a etapa das cauções (600), em §12.2 ("Renovação no TEF"). Este doc não os repete.

## Fronteira e dependências

- `allowedDependencies` = `shared, hotel, notifications, reservations, billing, rooms, reporting` (`src/main/kotlin/com/zeny/hotel/endofday/EndOfDayModule.kt:23`). A linha da ARCHITECTURE §3.1 cita também `payments`, que o código não usa: a etapa 600 lê as cauções pela `BillingApi`. O `ModularityTest` confere a igualdade exata.
- `endofday → reporting` é exceção de mesma camada registrada na §3.1 e tem alcance fechado: só a raiz `ReportingApi` e só `snapshotDailyStatistics`, `archiveDayReports` e `endOfDayPendingItems` (decisão do usuário, H24 a). Operação nova nessa aresta exige decisão. Não há aresta `endofday → files`: `ArchivedReport.fileId` é `UUID`.
- Só a etapa `advance-business-date` chama `HotelApi.advanceBusinessDate`. "Data fechada" deriva da execução `COMPLETED` da data.
- O fechamento não chama a governança: ela escuta `BusinessDateAdvanced` (publicado pelo `hotel`) e gera as tarefas e as rotinas de checklist do novo dia.
- Os casos de uso que as etapas chamam no `reservations` (`markNoShow`, `releaseUnused`, `expireProvisional`) **não conferem permissão** (ator sistema). Não os exponha em controller sem autorização própria; uma regra ArchUnit "só o `endofday` chama" foi sugerida e não existe.

## Execução e API

- Uma execução por data: `UNIQUE (business_date)` em `endofday.run` (`run_business_date_uk`, `src/main/resources/db/migration/endofday/V2026_11_12_1000__create_endofday_tables.sql:18`), com reconciliação na retomada. Decisão do usuário (H12), mais estrita que "única por data de execução concluída"; mudar exige migração.
- `POST /api/v1/end-of-day/runs` responde `201` **síncrono**: espera até `zeny.endofday.manual-wait` (PT30S) e devolve a execução no estado em que estiver, `RUNNING` inclusive. Decisão do usuário (H12); o `202` assíncrono foi descartado. É contrato publicado: mudar é breaking change.
- `POST /runs` e `POST /runs/{id}/resume` são `@Idempotent` e sensíveis: `endofday.runs.execute` ou aprovação (`endofday.run.start` com recurso `endofday.business-date:<data>`; `endofday.run.resume` com `endofday.run:<id>`; `src/main/kotlin/com/zeny/hotel/endofday/application/EndOfDayRunCommands.kt:70` e `:93`). O `resume` não usa `If-Match` (exceção registrada): a trava do fechamento serializa.
- A retomada manual trava a execução com `lock_timeout` de 5 s; esgotado, `409 END_OF_DAY_RUN_IN_PROGRESS` e tudo é desfeito, inclusive o uso do token de aprovação.
- Autorização sempre antes de qualquer checagem que revele estado. Códigos em `src/main/kotlin/com/zeny/hotel/endofday/EndOfDayErrorCodes.kt`; `END_OF_DAY_RUN_EXISTS` leva `runId`, que pode vir nulo na corrida perdida; `END_OF_DAY_DATE_MISMATCH` leva `currentBusinessDate`.
- Permissões: `endofday.runs.read` (Gerente, Recepcionista, Financeiro) e `endofday.runs.execute` (sensível, só Gerente). O tópico SSE `end-of-day` exige `runs.read` e publica `endofday.run` em toda transição.

## Contrato de etapa

O contrato obrigatório está no KDoc de `src/main/kotlin/com/zeny/hotel/endofday/application/EndOfDaySteps.kt:10`. Os pontos que já causaram erro:

- Idempotência pela **data** (`context.businessDate`), nunca pelo `runId`: a retomada repete a etapa que não concluiu. Efeito fora do banco (S3) também precisa ser idempotente, porque o rollback não o desfaz.
- Trabalho por item que tolera falha roda em `REQUIRES_NEW` pelo `EndOfDayItems` (`src/main/kotlin/com/zeny/hotel/endofday/application/EndOfDayItems.kt:36`), aberto por `TransactionTemplate`, nunca por `@Transactional` chamado com `this.`. A transação do item **nunca** altera a linha `endofday.run` (a thread esperaria por ela mesma); inserir pendência pode.
- A pendência da falha de um item é levantada **na transação da etapa**, depois que a do item desfez; levantada dentro da do item, some com ele. Só `DomainException` vira pendência (`"<issueKind>: <código do erro>"`); qualquer outra exceção falha a etapa.
- Não capture a exceção de um bean `@Transactional` `REQUIRED` dentro da etapa: a transação da etapa já ficou *rollback-only* e o `complete` estoura com `UnexpectedRollbackException`.
- Nome é código publicado (`[a-z][a-z0-9-]{0,59}`): renomear ou remover pula a etapa (`STEP_UNREGISTERED`) nas execuções abertas; renomear ou remover `advance-business-date` é **proibido** (a execução concluiria sem avançar a data). O registro recusa nome ou posição repetidos no boot.
- Posições de 100 em 100 na ordem da RF-FEC-02, com uma exceção registrada: `end-of-day-pending` em 950.
- Resultado `DONE` ou `NOT_APPLICABLE`; nada de dado pessoal no resultado, no `kind`, na referência nem na mensagem (RN-13). A referência é um id opaco.

## Etapas: o que cada uma garante

| Posição | Nome | Regra que o nome não diz | Pendência |
|---|---|---|---|
| 100 | `no-show` | multa da política **copiada na reserva**, chave `reservations.reservation:<id>:<data>:no-show`; a UH alocada é solta no mesmo commit | `NO_SHOW_FAILED` |
| 200 | `pending-departures` | **nunca** faz check-out; só aponta, uma pendência por reserva em cada fechamento | `PENDING_DEPARTURE` |
| 300 | `room-charges` | chaves `…:<noite>:room`, `…:<noite>:package:<id>`, `…:<noite>:tourism-fee`; a noite recuperada (anterior à que fecha) não leva taxa de turismo, que o operador lança à mão | `ROOM_CHARGE_FAILED` |
| 400 | `block-release` | devolve ao inventário as UHs não usadas dos bloqueios vencidos (RN-16) | `BLOCK_RELEASE_FAILED` |
| 500 | `provisional-expiry` | até 1000 por execução; convive com o `ProvisionalExpiryJob` de 5 min (a expiração reconfere sob trava) | `PROVISIONAL_EXPIRY_FAILED` |
| 600 | `card-pre-authorizations` | aponta e avisa, **não renova** (ARCHITECTURE §12.2) | `CARD_*` |
| 700 | `occupied-rooms-dirty` | reconfere o status da UH, não a ocupação: UH desocupada e limpa na janela fica Suja (conservador) | `ROOM_DIRTY_FAILED` |
| 800 | `daily-statistics` | snapshot do `reporting` na transação da etapa | (falha a etapa) |
| 900 | `end-of-day-reports` | PDF do dia, `REQUIRES_NEW` por tipo dentro do `reporting` | (falha a etapa) |
| 950 | `end-of-day-pending` | uma pendência por item de `ReportingApi.endOfDayPendingItems()`, `kind` = nome do `EndOfDayPendingKind` | os da RF-FEC-04 |
| 1000 | `advance-business-date` | `SET LOCAL statement_timeout = 30s` e `lock_timeout = 10s` (`src/main/kotlin/com/zeny/hotel/endofday/application/steps/AdvanceBusinessDateStep.kt:34`): falha e fica retomável em vez de esperar sem fim | (falha a etapa) |

- 800 e 900 são etapas separadas de propósito: o arquivo abre `REQUIRES_NEW` e só enxerga o snapshot já confirmado; na mesma transação, o `INSERT` do snapshot interno espera a chave única da externa e falha por `lock_timeout` em toda tentativa. 950 fica fora da 900 para ter resultado próprio e para a falha da leitura não repetir o arquivo.
- 800, 900 e 950 não capturam exceção: falha deixa a execução `FAILED`, retomável, com a data parada.
- 950 não usa `when` exaustivo sobre `EndOfDayPendingKind`: um tipo novo no `reporting` entra sem mudar o `endofday`.
- Datas fechadas antes de existirem 800 e 900 ficam sem snapshot e sem PDF, sem recomposição; painel e relatórios toleram data sem snapshot.
- 600: decisão revisável de apontar e não renovar; a SPEC (RF-CTA-08, RF-FEC-02 passo 6) ainda diz "renovar", e o ajuste do texto para "controle de validade, com aviso das cauções a renovar" está pendente. O corte de 1000 vale antes dos filtros do `billing`: 1000 lidas e menos sobreviventes não levantam `CARD_AUTHORIZATIONS_TRUNCATED` (risco baixo para 30 UHs).

## Travas e transações

- A linha `endofday.run` é travada com `SELECT … FOR NO KEY UPDATE` nativo, `MANDATORY` (`src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayRunRepository.kt:55`). Não troque por `FOR UPDATE`: travaria pela FK o `INSERT` de pendência numa transação `REQUIRES_NEW` da mesma thread.
- A transação de cada etapa sobe `idle_in_transaction_session_timeout` para 30 min só nela (`src/main/kotlin/com/zeny/hotel/endofday/application/EndOfDayRunTransitions.kt:183`, por `set_config(…, true)`), porque fica ociosa enquanto os itens rodam em `REQUIRES_NEW`; com os 60 s das demais sessões ela seria derrubada em toda tentativa. Teto finito, não 0: uma etapa presa ainda cai e solta a trava e o horizonte do snapshot offline.
- Motor: trava ShedLock `end-of-day-run` com `KeepAliveLockProvider` (`zeny.endofday.lock-at-most-for`, PT5M) e executor de **uma** thread `end-of-day`, sem contexto de segurança (etapas sempre com ator sistema). `execute` devolve `Finished`, `Busy` ou `StillRunning`.
- Transições (`begin`, `complete`, `fail`) conferem sob a trava a mesma tentativa; corrida perdida no `fail` é `StepAttemptLostException`. O motivo gravado é o `ErrorCode` da `DomainException` ou o nome da classe, nunca a mensagem. Falha fora das etapas é logada em `ERROR` só com a classe.
- Executores com `@Bean(defaultCandidate = false)` + `@Qualifier`, para não desligar o `applicationTaskExecutor` nem o `taskScheduler` do Boot (convenção seguida pelo agendador do `shared`).

## Pendências e avisos

- `EndOfDayIssues` (`src/main/kotlin/com/zeny/hotel/endofday/application/EndOfDayIssues.kt`) grava e avisa na transação de quem chama: pendência desfeita com a etapa nunca gera aviso. O aviso (`notifications.end-of-day-pending`, a quem tem `endofday.runs.read`) leva só a data, o tipo e a referência; a `message` fica na API.
- Pendências das etapas avisam **agrupadas por etapa e tipo** ao concluir (`notifyGrouped`, linha 63): uma pendência mostra a referência; mais, `"<n> pendência(s)"`. A etapa que falha não avisa as pendências que gravou; só o `STEP_FAILED` é avisado. Falha de etapa, `STEP_UNREGISTERED` e fora da janela avisam uma a uma.
- FNRH sem integração configurada: o `reporting` agrupa as submissões num único item de referência fixa `EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE` (`00000000-0000-0000-0000-00000000e019`), e o aviso sai `"FNRH_SUBMISSION_PENDING: FNRH sem integração configurada"` em vez do UUID (decisão do usuário, H24 c). Com a integração ligada, segue uma pendência por submissão.
- Mensagem das pendências da 950: `"<kind>: <detail>"`, com só número, código e status (sem saldo, valor, nome de ponto de caixa, `lastFailure` ou dado de hóspede). Formato coberto por `EndOfDayPendingFormatTest`.

## Gatilho automático

- `EndOfDaySchedule.dueAt` (`src/main/kotlin/com/zeny/hotel/endofday/domain/EndOfDaySchedule.kt:18`): horário antes de 12:00 vence no dia seguinte; de 12:00 em diante, no próprio dia; sempre no fuso do hotel.
- `EndOfDayTrigger.tick()` decide, nesta ordem: `NOT_DUE`; `NO_STEPS` (registro vazio, sem aviso); `OUTSIDE_WINDOW` (passou `zeny.endofday.trigger.catch-up-window`, PT24H, até P7D: nada roda sozinho, aviso uma vez por data e processo); senão cria (`createAutomatic`) ou retoma a `RUNNING` interrompida. `FAILED` espera a retomada manual; `COMPLETED` devolve `ALREADY_CLOSED`.
- O gatilho só dispara o motor e volta: espera no máximo `zeny.endofday.trigger.wait` (PT5S, até PT1M), sem aumentar o pool do agendador (decisão do usuário, H12).

## Métricas e alertas

- Timer `zeny.endofday.run.duration` (tags `outcome`, `resumed`), counter `zeny.endofday.run.failures`, gauges `zeny.endofday.runs.failed` e `zeny.endofday.overdue.seconds` (0 antes do horário e com registro vazio; `NaN` se a leitura falhar).
- Hotel ainda não criado (banco novo, `refresh` antes do `ApplicationRunner` do `hotel`) é "sem dado": `NaN`, sem `WARN`, só quando a leitura lança `IllegalStateException` **e** `HotelApi.profile()` é nulo (`src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayMetrics.kt:117`). Outra falha vira `WARN` só com a classe. Padrão a seguir nas métricas de integração.
- Regras `ZenyEndOfDayFailed`, `ZenyEndOfDayNotRun` (> 3600 s) e `ZenyEndOfDayMetricsUnavailable` em `docker/prometheus/alerts.yaml:61`, entregues por e-mail pelo Alertmanager.

## Armadilhas

- Teste que roda o fechamento usa `@EndOfDayIntegrationTest` (`src/test/kotlin/com/zeny/hotel/testsupport/EndOfDayIntegrationTest.kt`), com banco próprio `zeny_endofday`: o avanço da data no banco compartilhado quebraria os outros testes. Etapas falsas (`EndOfDayTestConfiguration`) só no contexto do motor; as reais, com `EndOfDayRealStepsTestConfiguration`. Prova de concorrência com a data: ordens forçadas por `pg_blocking_pids`, não corrida.
- O relógio dos testes fica parado: `run_step` mede 0 ms. O teste do keep-alive parte de `ClockProvider.now()`, porque o `KeepAliveLockProvider` compara com o relógio real.
- A fila do executor do motor não tem limite (`src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayExecutionConfiguration.kt:69`): com uma etapa presa, cada rodada do gatilho enfileira um pedido sem efeito. Sugestão aberta: não reenfileirar enquanto houver `Future` pendente do mesmo `runId`.
- `RoomsAndPreAuthorizationStepsAttackTest` (linha 313 de `src/test/kotlin/com/zeny/hotel/endofday/RoomsAndPreAuthorizationStepsAttackTest.kt`) ainda calcula o fim da janela da etapa 600 pela fórmula antiga (início de `hoje + 1` mais P1D) e pode falhar de forma intermitente; o certo é o `dueAt` do próximo fechamento com o `max(agora)` da etapa.
- O PDF do dia é renderizado e enviado ao S3 dentro da transação `REQUIRES_NEW` do arquivo, fora da exceção de 30 min: se passar de 60 s ocioso, a sessão cai e a etapa 900 falha (retomável, sem corrupção). Ver `docs/modules/reporting.md`.
- Pendências das etapas não têm trilha própria de auditoria; só as transições da execução são auditadas (ator sistema).
