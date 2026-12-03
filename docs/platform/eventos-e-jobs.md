# Eventos e jobs

Eventos entre módulos pelo outbox do Spring Modulith (`shared.event_publication`), com reenvio, abandono e expurgo próprios, e jobs `@Scheduled` com ShedLock. O código do kernel fica em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/events/` e `shared/infrastructure/scheduling/`. O fluxo de uma requisição está em `docs/ARCHITECTURE.md` §5 (passos 4 e 5); a tabela de jobs, o agendador e o filtro de log do ShedLock, em §13; o padrão de envio a integrações, em §12. Este doc não repete essas seções.

## Publicar um evento

- Publique dentro da transação de escrita do caso de uso: a publicação é gravada em `shared.event_publication` no mesmo commit, e o rollback a descarta. O evento é um tipo público na raiz do módulo dono (`src/main/kotlin/com/zeny/hotel/reservations/ReservationsEvents.kt`, `src/main/kotlin/com/zeny/hotel/payments/PaymentsEvents.kt`), sem dado pessoal.
- **Sem listener, nada vai ao outbox:** o Modulith grava uma publicação por listener existente. Um evento ainda sem consumidor não deixa linha; nos testes, conte-o com um coletor `@TransactionalEventListener`.
- **A forma do evento é contrato com as publicações guardadas.** A linha leva o JSON e o nome da classe; uma publicação `FAILED` ou pendente é desserializada de novo no reenvio. Depois que o evento tem listener, renomear a classe ou o pacote, tirar ou renomear um campo quebra a republicação. Acrescente os campos antes do primeiro listener (foi o caso de `PaymentRefunded.refundedAt`) ou só campos anuláveis ou com padrão.
- Cada listener tem a sua publicação: a falha de um não impede os outros do mesmo evento (o `BusinessDateAdvanced` tem dois, rotinas de checklist e governança).

## Escrever um listener

- `@ApplicationModuleListener` (assíncrono, depois do commit, em transação própria). Se lançar, a publicação fica `FAILED` e entra no reenvio.
- **Todo listener é idempotente.** Um evento pode chegar mais de uma vez: reenvio, staleness que passa a `FAILED` um reenvio ainda em execução, reenvio manual. Técnicas em uso:
  - chave única com `INSERT … ON CONFLICT DO NOTHING` (`fnrh` pela chave `(reservation_id, operation, event_key)`; tarefas do `housekeeping`; ocorrências por `(executionId, itemKey, tipo)`);
  - refazer a partir da fonte, nunca somar deltas (`InventoryListeners` relê a `RoomsApi`);
  - decidir pelo **estado atual** relido, não pelo evento (`src/main/kotlin/com/zeny/hotel/reservations/application/ReservationCardTokenRetention.kt`);
  - registro dos envios (`notifications.push_delivery`).
- **Sem ordem garantida** entre eventos nem entre listeners. Ordene pela versão do agregado que o evento leva, ou ignore o evento atrasado (o `housekeeping` descarta um `BusinessDateAdvanced` anterior à data operacional corrente, com `WARN` das duas datas; a guarda fica no listener, não no caso de uso, para os testes chamarem o caso de uso direto).
- Falha temporária que deve voltar: lance (o `PushDispatchListener` lança `PushDeliveryPostponed`). Falha permanente (token inválido, sessão encerrada, dado que nunca vai servir): trate dentro do listener e conclua; lançar repetiria até o abandono.
- O listener roda como ator sistema: a escrita é um caso de uso `@Audited` sem usuário, e `Authorization` não pode ser chamada (`401`). Quem recebe um alerta é escolhido por permissão no `NotificationsApi`.
- A falha de um listener nunca bloqueia quem publicou: é a razão de a integração (FNRH, provedor de pagamento) ouvir eventos em vez de ser chamada no caso de uso (RN-22: o fechamento do dia não depende do Serpro).
- Efeito só em memória, sem outbox: `@EventListener` em processo, registrando o efeito para o `afterCommit` (o `RealtimeHub` com `DeviceSessionsRevoked`, `src/main/kotlin/com/zeny/hotel/shared/application/realtime/RealtimeHub.kt:155`).

## Ciclo de uma publicação

Regra em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/events/OutboxRetryPolicy.kt`; propriedades em `zeny.events.*` (`src/main/resources/application.yaml:189`).

- **Reenvio:** o `EventPublicationResubmissionJob` (1 min) reenvia só as `FAILED` cuja próxima tentativa venceu. Depois de `n` reenvios (`completion_attempts − 1`), a espera é `initial-backoff × 2ⁿ` até `max-backoff` (1, 2, 4 … 32 min, depois 1 h), contada de `last_resubmission_date` pelo `Clock` da aplicação. No máximo `batch-size` (100) por execução. A leitura das `FAILED` não tem `LIMIT`, porque o Modulith limita antes de filtrar e as abandonadas esconderiam as vencidas; o evento só é desserializado se for reenviado.
- **Abandono:** a `FAILED` cujo `last_resubmission_date` está `give-up-after` (24 h) ou mais depois da publicação está abandonada (com os padrões, no 29º reenvio, 24 h 3 min depois). Continua `FAILED`, nunca é apagada, sai do reenvio automático, conta como `state="abandoned"` em `zeny_outbox_publications` e dispara `ZenyOutboxAbandonedPublications` (`for: 5m`, para não alarmar durante a última tentativa). A regra só olha as datas da linha; com a aplicação parada, o tempo parado também conta, mas sempre há ao menos uma tentativa depois do prazo.
- **Boot:** `republish-outstanding-events-on-restart` está **desligado** (`application.yaml:101`), porque reenviaria no boot todas as incompletas, sem filtro, inclusive as abandonadas. As `FAILED` voltam pelo job (1 min depois do boot); as que o processo anterior deixou em andamento viram `FAILED` pelo staleness (paradas há mais de 10 min, `application.yaml:104`).
- **Expurgo:** o `CompletedEventPublicationPurgeJob` (1 h) apaga só as `COMPLETED` com mais de `completed-retention` (7 dias); as incompletas nunca. O modo de conclusão fica o padrão (`update`): `delete` apagaria na hora, sem retenção, e `archive` moveria para outra tabela, sem expurgo.
- **Métricas:** o `OutboxMetrics.refresh()` não usa ShedLock (só lê, para a própria instância) e é serializado por um `ReentrantLock` com o `now` lido dentro dele (`OutboxMetrics.kt:49`): sem isso, um refresh mais antigo que terminasse depois sobrescrevia o mais novo.

### Reenvio manual de uma publicação abandonada

Não há endpoint. Depois de corrigir a causa, como o dono do banco ou o papel da aplicação (no compose: `docker compose -f docker/compose.yaml exec db sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'`):

```sql
-- listar as abandonadas
SELECT id, listener_id, event_type, publication_date, completion_attempts, last_resubmission_date
FROM shared.event_publication
WHERE status = 'FAILED' AND last_resubmission_date >= publication_date + interval '24 hours'
ORDER BY publication_date;

-- devolver uma ao reenvio (sem o filtro de id, todas); o job a reenvia em até 1 min
UPDATE shared.event_publication SET last_resubmission_date = publication_date
WHERE id = '<id>' AND status = 'FAILED' AND last_resubmission_date >= publication_date + interval '24 hours';

-- desistir de vez (o efeito não será feito); o expurgo a apaga depois da retenção
UPDATE shared.event_publication SET status = 'COMPLETED', completion_date = now()
WHERE id = '<id>' AND status = 'FAILED';
```

Com `give-up-after` diferente de 24 h, troque o intervalo. Se o reenvio falhar de novo, ela volta a ficar abandonada depois dessa única tentativa. O `OutboxRetryTest` executa esse procedimento.

## Efeitos depois do commit, fora do outbox

- **Escrever num `afterCommit`** exige transação nova (`TransactionTemplate` com `PROPAGATION_REQUIRES_NEW`): ali os recursos da transação confirmada ainda estão ligados à thread, e uma escrita comum entraria nela sem nunca ser confirmada. Envolva em `try/catch`: o alerta nunca desfaz o resultado já gravado. Modelos: `src/main/kotlin/com/zeny/hotel/payments/application/PaymentRequestAlerts.kt:33` e `src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhSubmissionRecorder.kt:51`.
- **Chamada a provedor externo nunca dentro de transação nem num `afterCommit`.** Quem enfileira um pedido chama o envio depois que o método transacional **retorna**, a partir de um chamador sem transação; os enviadores conferem `!isActualTransactionActive()` (`src/main/kotlin/com/zeny/hotel/payments/application/PaymentRequestSender.kt:100`), o que também os recusa dentro de um `afterCommit`. O job da integração é a rede de segurança: o envio direto e o job podem disputar o mesmo pedido, e a tomada com prazo garante uma única chamada de criação.
- Publicação no canal de tempo real: também no `afterCommit`, em memória (`docs/platform/tempo-real.md`).

## Jobs

- Forma: `@Scheduled(fixedDelayString = "\${zeny.<módulo>.<job>.interval}", initialDelayString = "\${….initial-delay}")` mais `@SchedulerLock(name = LOCK_NAME, lockAtMostFor = "…")`, com o nome numa constante do job, único e em kebab-case (`<módulo>-<o-que>`). O job fica em `infrastructure`.
- **Todo `@Scheduled` é `fixedDelay`, sem cron.** Decisão por hora do dia (fechamento, conciliação diária às 06:30) é tomada dentro do job, no fuso do hotel, com um gatilho frequente.
- O ShedLock trava em `shared.shedlock` com a hora do banco (`usingDbTime()`, `src/main/kotlin/com/zeny/hotel/shared/infrastructure/scheduling/SchedulingConfiguration.kt:37`), não a da JVM.
- `lockAtMostFor`: `PT10M` é o padrão; jobs que chamam provedor externo usam `PT30M` ou `PT1H` (FNRH, pedidos de pagamento), porque uma execução pode levar dezenas de chamadas de até 25 s. Custo: uma instância que morre com a trava atrasa o job até esse prazo.
- Método com `@SchedulerLock` não pode devolver tipo primitivo (o ShedLock recusa na chamada): devolva `Unit`.
- Tarefa que só lê para a própria instância (refresh de métricas) não trava.
- **Lote:** uma transação por item (`TransactionTemplate` ou `REQUIRES_NEW`), com a linha travada e o estado conferido de novo dentro da trava; a falha de um item vai ao log e adia só ele. Nunca uma transação longa em volta do lote: ela segura o horizonte do download offline (`docs/platform/offline.md`) e esbarra no `idle_in_transaction_session_timeout` de 60 s.
- Escrita em dado de negócio passa por caso de uso `@Audited` com ator sistema; expurgo de dado técnico fica em `infrastructure`, fora da trilha (`docs/modules/audit.md`).
- **Log de falha:** nunca a mensagem da exceção (pode trazer valores do banco). Use `ExceptionClasses.chain` (`src/main/kotlin/com/zeny/hotel/shared/ExceptionClasses.kt:19`: `A <- B <- C`, até 10 elos, sem mensagem nem stack) com o nome do job. O que escapa do job o agendador já loga assim (§13).
- **O agendador tem uma thread.** Um job que espera trava todos os outros: o gatilho do fechamento só dispara o motor e volta (`zeny.endofday.trigger.wait`, `PT5S`). Trabalho longo vai para um executor próprio, um bean com `defaultCandidate = false` (convenção de `src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayExecutionConfiguration.kt` e do `paymentsPixChecksExecutor`); injetar `Executor` sem qualificador não pega esses beans, e injetar o agendador pede `@Qualifier("taskScheduler")`.
- Gatilho externo (webhook) com fallback: marca "verificar já" numa transação curta, despacha para um executor limitado que descarta o excedente com log, e o job atende o que ficou marcado.
- **Ao subir o ShedLock:** o `ShedLockLogFilter` depende da API clássica do SLF4J com Logback e é *fail-open* com outro backend; e versões novas do `KeepAliveLockProvider` (usado pela trava `end-of-day-run`) logam a exceção com a mensagem, o que o filtro atual não cobre.

## Testes

- Todo job novo é adiado nos testes (`zeny.<…>.initial-delay=PT24H`), de preferência em `src/test/resources/config/application.yaml`, que vale para todos os contextos, inclusive os montados à mão; a alternativa é uma constante `*_DEFERRED` em `src/test/kotlin/com/zeny/hotel/testsupport/IntegrationTest.kt` acrescentada a todos os contextos com banco compartilhado (detalhes em `docs/platform/testes.md`). O teste chama o método do job direto, filtrando pelos próprios registros. Sem isso, um contexto em cache com relógio adiantado apaga ou processa, no banco compartilhado, os dados de outro teste.
- Teste que lê o efeito de um listener espera as publicações dele: o `InventoryListenersQuiescence` (`src/test/kotlin/com/zeny/hotel/testsupport/InventoryListenersQuiescence.kt:40`) filtra por `listener_id LIKE …`; um listener novo cujo efeito outros testes leem entra no filtro.
- `OutboxRetryTest` (com `MutableClockConfiguration` e o `ProbeListener`, que falha N vezes e conta as execuções) cobre backoff, abandono, métrica, staleness e reenvio manual; `EventPublicationRegistryTest` prova que o boot de um segundo processo não reenvia nada.
- `ScheduledJobErrorLogTest`, `JobFailureLogTest` e `ShedLockLogFilterTest` provam, com sentinela na mensagem e nas causas, que nenhum log de job leva a mensagem.
