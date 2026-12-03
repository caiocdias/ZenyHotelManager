# Sincronização offline

Download incremental por cursor (`GET /api/v1/sync/changes`) e upload de comandos com idempotência por `commandId` (`POST /api/v1/sync/commands`), para os apps de governança e manutenção funcionarem sem rede. A API pública fica em `src/main/kotlin/com/zeny/hotel/shared/OfflineSync.kt`; a implementação, em `shared/application/sync/` (`OfflineChangesService`, `OfflineCommandService`), `src/main/kotlin/com/zeny/hotel/shared/infrastructure/sync/JdbcOfflineSync.kt` e `src/main/kotlin/com/zeny/hotel/shared/web/SyncController.kt`. O escopo offline, a lista de fontes e as regras de conflito estão em `docs/ARCHITECTURE.md` §9 e §6.2 (D11, RNF-05, RN-13, RN-22); aqui ficam a receita, os porquês e as armadilhas.

## Tornar uma tabela sincronizável

- Toda tabela sincronizável tem `change_seq bigint` e `change_xid xid8`, gravadas por um trigger que o módulo cria na **própria** migração: `CREATE TRIGGER <tabela>_offline_change BEFORE INSERT OR UPDATE ON <módulo>.<tabela> FOR EACH ROW EXECUTE FUNCTION shared.mark_offline_change();`. A função grava `nextval('shared.change_seq')` e `pg_current_xact_id()`.
- A aplicação nunca grava essas colunas, e a entidade JPA nem as mapeia: qualquer escrita, por qualquer caminho (JPA, `JdbcClient`, SQL manual), muda a posição.
- Tabela que já tem linhas: acrescente as colunas anuláveis, crie o trigger, faça `UPDATE … SET change_seq = NULL` (o trigger preenche), torne-as `NOT NULL` e crie o índice `(change_xid, change_seq)`. Modelo: `src/main/resources/db/migration/rooms/V2026_10_16_0111__add_room_offline_change.sql`.

## Cursor sem perda: por que o horizonte

- A sequence segue a ordem de alocação, não a de commit: uma transação que pegou `change_seq` menor pode confirmar depois de outra com número maior, e um cursor só por número perderia a linha dela. Por isso o download serve só linhas de transações já terminadas (`change_xid < pg_snapshot_xmin(pg_current_snapshot())`, o horizonte, lido uma vez por página), em ordem `(change_xid, change_seq)` (decisão do usuário, H6; descartadas: posição gravada pela aplicação, trava consultiva, atraso por tempo, contador serializado).
- O cursor é opaco (`PageCursor`): leva a posição, a impressão do usuário e das fontes visíveis com o escopo e, no download completo, o horizonte da primeira página. Na última página ele avança até logo antes do horizonte.
- **Consequência que pega todo mundo:** qualquer transação aberta com xid (que escreveu qualquer coisa, ou travou linha com `FOR UPDATE` ou `FOR NO KEY UPDATE`, mesmo sem escrever em tabela sincronizável) segura o download de **todas** as fontes, para todos os aparelhos, até terminar. Nada se perde, mas atrasa.
  - O limite é o `idle_in_transaction_session_timeout=60s` das sessões do pool (`src/main/resources/application.yaml:66`).
  - A etapa do fechamento do dia é a exceção conhecida: segura o horizonte até o teto dela, 30 min (§9).
  - Por isso jobs e listeners trabalham uma transação curta por item, nunca uma longa em volta do lote (`docs/platform/eventos-e-jobs.md`).

## Registrar uma fonte

- Na raiz do pacote, `OfflineSource("<nome>", XPermissions.Y)` (nome no plural, kebab-case: `housekeeping-tasks`; modelo `src/main/kotlin/com/zeny/hotel/rooms/RoomsOffline.kt`). A permissão é a de **execução** de quem usa o app offline (`housekeeping.tasks.execute`, `maintenance.workorders.manage`), não uma de administração. O boot recusa nome repetido ou permissão que nenhum `ModulePermissions` declara.
- Um bean em `infrastructure`, com `JdbcClient`, implementa `OfflineChangeSource` (`src/main/kotlin/com/zeny/hotel/shared/OfflineSync.kt:149`): `changes(request)` devolve até `request.limit` mudanças na janela, em ordem de posição, usando `OfflineChangeRequest.window("alias")`, `positionColumns("alias")`, `sqlParams()` e `OfflinePosition.from(rs)`, e aplica o escopo na própria SQL (`CAST(:owner AS uuid) IS NULL OR <dono> = CAST(:owner AS uuid)`).
- Registro ativo vira `OfflineChange.upsert(posição, id, versão, dados)`, com a `version` que é o `ETag` online. Desativado, ou fora do que a fonte entrega (tarefa que deixou de estar aberta), vira `OfflineChange.tombstone(...)` derivado da linha. A fonte devolve também esses: no download completo, o `shared` descarta os *tombstones* anteriores ao horizonte da primeira página (o aparelho nunca teve o registro).
- **O que vai no `data`:** só o necessário para executar offline. Nada de nome, documento ou contato de hóspede, nem dado de reserva (RN-13); nada de texto livre. Exceções registradas, cada uma uma decisão: os rótulos e títulos dos modelos de checklist (`checklist-templates`, texto de configuração do gestor; decisão do usuário, 2026-10-16) e a descrição da OS ao técnico (`maintenance-work-orders`; inclui a observação da camareira, cujo campo avisa para não escrever dado de hóspede). Exceção nova pede decisão do usuário.
- Mudança de vínculo fora da tabela da fonte não muda a linha e não reenvia o feed (a troca do vínculo usuário ↔ colaborador no `staff` não reenvia as tarefas; aceito).

## *Tombstones* da aplicação

- Registro apagado de verdade, ou que saiu do escopo `OWN` de alguém (reatribuído), vai por `OfflineTombstones.record(source, id, leftScopeOf)` (`src/main/kotlin/com/zeny/hotel/shared/OfflineSync.kt:161`), dentro da transação de escrita. A tabela `shared.sync_tombstone` é *append-only* e tem o mesmo trigger.
- `leftScopeOf` vazio: todos que veem a fonte apagam. Com usuários: só eles, quando têm a permissão com `OWN`, recebem o *tombstone*; quem tem `ALL` continua com o registro. Não mande ao antigo dono que continua dono por outro vínculo (na OS, quem a abriu continua vendo depois de trocar o responsável).

## Download

- `GET /api/v1/sync/changes?cursor=…&limit=…` (padrão 50, máximo 200) só exige autenticação: entrega as fontes de cuja permissão o usuário tem concessão, no escopo dela. Resposta `{changes[{source, id, version, deleted, data}], cursor, hasMore, reset}`.
- Sem cursor, o estado completo (`reset: true`). Cursor de outro usuário ou com outras fontes ou escopos (permissão ganha ou perdida) recomeça o completo com `reset: true`, e o cliente descarta o que tem. Cursor ilegível ou adulterado, `400 INVALID_CURSOR`.

## Escrever um comando

- Um bean de `application` implementa `OfflineCommandHandler<P>` (`src/main/kotlin/com/zeny/hotel/shared/OfflineSync.kt:239`): `type` (`OfflineCommandType("<módulo>.<verbo>-<objeto>")`, kebab-case, que **não muda** depois de publicado, porque apps antigos continuam enviando), `payloadType` (data class com Bean Validation, própria do módulo) e `handle(command)`.
- `handle` é um caso de uso de escrita, `@Audited` e `@Transactional` (regra `offlineCommandHandlersAreAudited`), que checa a permissão pela porta `Authorization` (o ator é o usuário da sincronização). Em geral delega ao mesmo caso de uso do online, com ação de trilha própria (`…-offline`) e o instante `max(occurredAt corrigido, última transição do registro)`.
- **Rejeitar:** lance `DomainException`; o efeito é desfeito e a rejeição fica gravada com o `code` (a repetição devolve a mesma). **Aplicar com alerta** (RN-22: registrado e sinalizado, nunca descartado): devolva `OfflineCommandOutcome(warnings)`. Qualquer outra exceção é `FAILED` (`COMMAND_FAILED`, nada gravado) e os comandos seguintes do lote voltam `NOT_PROCESSED`, para o aparelho reenviar na ordem. Um deadlock ou espera de trava, que online seria `409 CONCURRENT_UPDATE`, aqui é `COMMAND_FAILED`.
- Registro criado offline usa o `commandId` (UUIDv7 do aparelho) como id: o reenvio não cria outro.
- **Payload estrito**, pelo mesmo mapeador da API (§7): data ou instante fora do formato ou do `StorableRange` dá `REJECTED COMMAND_PAYLOAD_INVALID`.
- **Decimal vai como texto.** O payload chega como `Map<String, Any?>` (`src/main/kotlin/com/zeny/hotel/shared/web/SyncController.kt:188`) e só depois é convertido no tipo do handler (`src/main/kotlin/com/zeny/hotel/shared/application/sync/OfflineCommands.kt:496`): um número JSON passa por `double` e perde precisão acima de uns 15 algarismos. Valor monetário ou decimal entra como texto (`"45.50"`), com a validação estrita do módulo; número JSON nesse campo é `COMMAND_PAYLOAD_INVALID`.
- **Padrão `ALL` × `OWN`** (governança e manutenção): com `ALL`, aplica direto. Com `OWN`, a posse é decidida com o registro travado: a ex-dona gera conflito (aplicado com alerta, registrado sem texto livre, marcado e avisado à governanta, com entrada própria na trilha); quem nunca foi dona recebe `REJECTED RESOURCE_OUT_OF_SCOPE`. Transição inválida da própria dona não é conflito.
- Versão do aparelho divergente (checklist mais antigo que o vigente) aplica com alerta em vez de rejeitar; só a referência inexistente ou de outro contexto é recusada.
- Comando recusado sem registro de conflito perde o que foi digitado offline (notas e custos da OS final; custo aceito na manutenção). Decida, por comando, se o fato precisa sobreviver à recusa.

## Upload, idempotência e relógio

- `POST /api/v1/sync/commands`, de 1 a 100 comandos, sem `@Idempotent`: a idempotência é por `commandId`, em `shared.offline_command`, não em `shared.idempotency_key`. Em ordem, cada comando na sua transação, um resultado por comando (`APPLIED`, `APPLIED_WITH_WARNINGS`, `REJECTED`, `FAILED`, `NOT_PROCESSED`; `occurredAt` corrigido; `replayed`). Uma rejeição não interrompe o lote.
- A transação do comando começa por `INSERT … ON CONFLICT DO NOTHING` do `commandId` com o usuário: a repetição simultânea espera o commit da primeira e devolve o resultado dela, então o efeito acontece uma vez. O resultado vai na mesma transação do efeito; a rejeição, numa transação nova depois do rollback. Guarda tipo, situação, código, mensagem, alertas e `occurredAt` corrigido, nunca o payload.
- `commandId` já guardado responde pelo que está guardado, **antes** da checagem de faixa e qualquer que seja o `deviceClock`: `replayed: true`; de outro usuário, `COMMAND_ID_CONFLICT`; com outro tipo, `COMMAND_ID_REUSED`; esvaziado pela retenção, `COMMAND_EXPIRED`. Códigos do protocolo em `OfflineSyncCodes` (`src/main/kotlin/com/zeny/hotel/shared/OfflineSync.kt:248`); as recusas do protocolo não são guardadas.
- **Relógio (RN-22):** defasagem = recebimento do lote − `deviceClock`; inclui a latência da rede, então um lote que demora parece vir de um aparelho atrasado. `occurredAt` corrigido = `occurredAt + defasagem`, nunca depois do recebimento, em microssegundos. Acima de `zeny.sync.clock-tolerance` (5 min) o comando é aplicado com o alerta `CLOCK_SKEW_EXCEEDED`, e o horário é corrigido de qualquer forma (decisão do usuário).
- **Faixa plausível:** `deviceClock` e `occurredAt` entre 2020-01-01 (`OfflineSyncProperties.EARLIEST_DEVICE_TIME`) e o recebimento mais `max-device-clock-ahead` (366 dias, cobre o ano errado para frente); fora dela, `REJECTED DEVICE_TIME_INVALID`; o instante do `commandId` fora dela, `REJECTED COMMAND_ID_INVALID`. Nunca `FAILED` nem `500`. Os dois campos do envelope são `@UnboundedInstant` (`SyncController.kt:191`): ficam fora do `StorableRange` do mapeador justamente para a recusa ser por comando, e não `400` no lote. Só um valor que nem cabe no `Instant` é `400 VALIDATION_FAILED` no lote.
- **Retenção em dois tempos**, contada de `retain_from` (o mais tardio entre o processamento e o instante do `commandId`, cru e corrigido): passados `command-retention` (30 dias), o `OfflineCommandPurgeJob` esvazia o resultado (`status = 'EXPIRED'`, ficam id, usuário, tipo, `processed_at`, `retain_from`) e o reenvio desse id é `COMMAND_EXPIRED`; passados `command-id-retention` (365 dias), a linha é apagada.
- **Expiração pelo instante corrigido:** um `commandId` sem linha é `COMMAND_EXPIRED` se o instante dele mais a defasagem passou da retenção. Assim, um aparelho atrasado mais de 30 dias não perde comandos novos, e um id "do futuro" (aparelho adiantado) é aceito, não descartado.
  - Assimetria aceita: um id gerado com o relógio 30 dias ou mais atrasado e enviado depois de o relógio ser acertado vira `COMMAND_EXPIRED` definitivo; o servidor não o distingue de um comando de fato antigo.
  - Risco residual: um reenvio depois de apagado o id só seria aplicado de novo com o aparelho atrasado uns 335 dias em relação ao primeiro envio, e ainda dentro da faixa plausível.
  - Atribuição: o usuário decidiu a expiração pelo instante corrigido e a aceitação do id do futuro com `retain_from`; o implementador escolheu esvaziar a linha em vez de mover o id para outra tabela (a mesma chave primária continua barrando a reserva, sem corrida entre duas tabelas), os 365 dias e a faixa plausível.

## Testes

- `OfflineSyncTest` (com `MutableClockConfiguration`) usa o módulo só de teste `src/test/kotlin/syncexample/`: fonte `example-notes` com `OWN` sobre `test_support.sync_note` (com o trigger do `shared`) e os comandos `syncexample.*`. O `RecordNoteHandler.invocations` conta as execuções, um efeito não idempotente que prova "aplicado uma vez" sem depender da chave primária da nota.
- `OfflineSyncCatalogTest` confere as recusas do boot; `ConcurrentUpdateOfflineSyncTest`, o `COMMAND_FAILED` sob trava.
- Filtre pelos registros do próprio teste: o banco é compartilhado. Antes de baixar `/api/v1/sync/changes` num teste cujos dados listeners também escrevem, espere o `InventoryListenersQuiescence`.
