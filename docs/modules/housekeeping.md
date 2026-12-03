# housekeeping

Governança (SPEC §5.14, RF-GOV-01 a RF-GOV-10): tipos de limpeza e créditos, faxinas programadas, geração automática das tarefas, distribuição do dia, execução online e offline, inspeção, achados e perdidos e danos. Código em `src/main/kotlin/com/zeny/hotel/housekeeping`; migrações em `src/main/resources/db/migration/housekeeping/`.

O caminho offline (comandos `housekeeping.*`, fontes `housekeeping-tasks` e `housekeeping-inspections`) está em `docs/ARCHITECTURE.md` §6.2 e §9; o tópico `housekeeping` de tempo real, em §10. Este doc não os repete.

## Fronteira e dependências

- `allowedDependencies` = `shared, hotel, rooms, reservations, checklists, staff, notifications, billing` (`src/main/kotlin/com/zeny/hotel/housekeeping/HousekeepingModule.kt:22`); o `ModularityTest` confere a igualdade exata, então aresta nova exige mudar os dois e a linha da ARCHITECTURE §3.1.
- **Nunca** depender de `frontdesk`: por isso o aviso de UH liberada vai a quem tem `housekeeping.tasks.read`, não a quem tem a permissão de check-in (decisão do usuário, H22 b).
- A governança escuta **só** `GuestCheckedOut`, `RoomMoved` e `BusinessDateAdvanced` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingTaskListeners.kt:28`, `:34`, `:43`). Não escuta `GuestCheckedIn`, `GuestCheckInUndone` nem `Reservation*` (decisão do usuário, H19 b; ARCHITECTURE §6.1). O plano do dia sai do avanço da data; a chegada e a hora prevista são relidas do `reservations` no momento da sugestão. Não acrescente ouvinte de reserva para "atualizar" tarefa.
- `HousekeepingTaskCompleted` (`src/main/kotlin/com/zeny/hotel/housekeeping/HousekeepingEvents.kt`) é publicado na conclusão e **não tem consumidor**: o status da UH muda pela chamada síncrona à `RoomsApi` (SPEC §8.3).
- O `maintenance` não depende do `housekeeping`: o local da execução do checklist vai no `ChecklistCompleted.location`, que a governança informa em `ChecklistsApi.startExecution(..., location)` para a tarefa e a inspeção.

## Configuração: tipos de limpeza e faxinas programadas

- Carga inicial em `src/main/resources/db/migration/housekeeping/V2026_11_17_1000__create_cleaning_types.sql`: `CHECKOUT`, `STAYOVER`, `TOUCH_UP`, `DEEP_CLEAN`, `PRE_ARRIVAL` ativos e `TURNDOWN` inativo (Q-14). O `code` de cada um é igual à `system_key`. A geração encontra o tipo de cada origem pela `key` (`CleaningTypeStore.byKey`), nunca pelo código editável.
- A `system_key` é imutável em três níveis: `updatable=false` na entidade, índice único parcial `cleaning_type_system_key_uk` e o trigger `cleaning_type_system_key_never_changed`. O trigger mora em `src/main/resources/db/migration/housekeeping/V2026_11_17_1002__create_scheduled_cleanings.sql:50`, e não na migração dos tipos, porque mover mudaria o checksum de migração já aplicada.
- Tipos e faxinas só se desativam: o trigger `housekeeping.refuse_delete()` recusa `DELETE` e o papel da aplicação não tem `DELETE` nelas. Só `cleaning_type_credit` aceita `DELETE`, porque o `PUT` do tipo substitui os créditos.
- `credits` é **obrigatório** no corpo do tipo: omitido dá `400 REQUIRED`; `[]` remove todos. (Um `PUT` sem `credits` já apagou créditos em silêncio.)
- `missingCreditRoomTypeIds` é calculado na leitura (tipo ativo sem crédito para tipo de UH ativo). Crédito para tipo de UH desativado é aceito. Enxoval nulo = sem troca por noites, só a pedido.
- Vínculo ao modelo de checklist (0..1): o modelo precisa ser do contexto `HOUSEKEEPING`, ativo e publicado **só no momento do vínculo**. Desativado ou despublicado depois, continua vinculado e a leitura não falha. Na execução, a precedência é: vínculo ativo e publicado, depois `ChecklistsApi.resolveTemplate`, depois sem checklist.
- `scheduled_cleaning`: exatamente um local; índice `scheduled_cleaning_active_uk` com `NULLS NOT DISTINCT WHERE active` (uma faxina ativa por local e tipo). `nextDueOn = lastDoneOn + frequencyDays` ou, sem `lastDoneOn`, a data operacional.
- Reativar a faxina mantém o `nextDueOn` antigo e confere tipo e local ativos (`422`). O `PUT` que troca o tipo exige tipo ativo mesmo com a faxina inativa.
- `lastDoneOn` abaixo de `StorableRange.MIN_DATE` dá `400 VALIDATION_FAILED` (o pgjdbc gravaria `-infinity`); depois da data operacional, `422 SCHEDULED_CLEANING_LAST_DONE_IN_FUTURE`.
- Concorrência: trava sempre na ordem **faxina, depois tipo** (`FOR NO KEY UPDATE`). Desativar tipo com faxina ativa dá `422 CLEANING_TYPE_HAS_ACTIVE_SCHEDULES`; nunca sobra faxina ativa em tipo inativo.
- `ScheduledCleaning.recordDone(date)` (`src/main/kotlin/com/zeny/hotel/housekeeping/domain/ScheduledCleaning.kt:110`) nunca faz o `lastDoneOn` voltar. Faxina inativa não muda, e a tarefa conclui assim mesmo (a trilha registra que estava inativa).

## Geração das tarefas

- `housekeeping_task` é única por `(room_id, area_id, business_date, cleaning_type_id)` com `NULLS NOT DISTINCT`, **em qualquer status**. É a chave de idempotência da geração (`insertIfAbsent`, `ON CONFLICT DO NOTHING`). Consequências: segunda saída no dia não gera outra `CHECKOUT`; avulsa repetida dá `409 HOUSEKEEPING_TASK_ALREADY_EXISTS` mesmo com a existente `CANCELLED`. Para limpar de novo no dia, peça avulsa de outro tipo (ex.: `TOUCH_UP`).
- A data da tarefa é a `businessDate` do evento (ou a `current` do avanço). Tarefa não feita fica aberta na data dela; a `CHECKOUT` entregue depois do avanço fica na data anterior.
- `GuestCheckedOut` e `RoomMoved` geram `CHECKOUT` (origens `CHECKOUT` e `ROOM_MOVE`) na UH que ficou vaga (`fromRoomId` na troca).
- `BusinessDateAdvanced` gera, nesta ordem: programadas vencidas, depois permanências e pré-chegadas. As programadas vêm primeiro para a tarefa levar o `scheduledCleaningId`; uma programada gerada barra a pré-chegada do mesmo local e data.
- Permanência: só para quem estava em `inHouse(date - 1)` menos as saídas da data; nunca para UH vaga nem para a que sai na data.
- Pré-chegada: UH ativa, fora de OOO/OOS, vaga, não Suja, com chegada alocada na data e sem tarefa (fora `CANCELLED`) nos últimos N dias, N = `zeny.housekeeping.pre-arrival-after-days` (padrão 3, de 1 a 30; `src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingProperties.kt:13`).
- `arrivalExpected` é retrato do momento da geração; alocação, cancelamento ou no-show posteriores não o atualizam. A sugestão recalcula a chegada (vale a recalculada).
- Programada não gera com tarefa aberta (qualquer status fora `DONE` e `CANCELLED`), nem para faxina, tipo ou local inativo, nem em OOO/OOS.
- Estados esperados (tipo inativo, crédito ausente, UH inativa ou em OOO) nunca lançam: log só com ids. Erro inesperado desfaz a geração do dia inteiro e o outbox reentrega (aceitável para 30 UHs).
- Créditos = crédito do tipo para o tipo da UH; sem crédito, ou em área, 0. Prioridade vem do tipo.

## Distribuição: plano do dia

- Algoritmo em `src/main/kotlin/com/zeny/hotel/housekeeping/domain/AssignmentSuggester.kt:61` (KDoc com a prova de término). Guloso e determinístico, não ótimo. Garante: a diferença de créditos entre a camareira mais e a menos carregada nunca passa do maior crédito de uma tarefa. Créditos negativos quebrariam a prova: nunca os aceite.
- Ordem: early check-in (hora prevista estritamente antes do `checkInTime` da política; chegada atrasada com hora anterior também conta), chegadas por hora, chegadas sem hora, demais; depois prioridade, andar em ordem natural, local, id. Áreas valem 0 crédito, e o grupo "sem andar" vai inteiro para uma camareira.
- DND tira da sugestão **só** a `STAYOVER` (ela segue `PENDING`; a governanta pode acrescentá-la no ajuste).
- Janela do plano: data operacional até +7 dias (`src/main/kotlin/com/zeny/hotel/housekeeping/application/AssignmentPlansService.kt:546`). Plano de data passada fica congelado (`422`). O plano da data operacional leva as `PENDING`/`ASSIGNED` com `business_date` até ela (inclusive dias anteriores); plano futuro só leva as da própria data.
- Quem recebe: escalados do setor `HOUSEKEEPING` na data (`StaffApi.daySchedule`); a publicação reconfere a escala. Colaborador inexistente e fora da escala dão o mesmo `422 ASSIGNMENT_EMPLOYEE_NOT_SCHEDULED` (exceção registrada à H16); tarefa inexistente, `400 ASSIGNMENT_UNKNOWN_TASK`. Sem o setor de governança cadastrado é `IllegalStateException` (invariante, sem código).
- `suggest` refaz o rascunho inteiro; `PATCH` acrescenta, move e remove (`remove` ≠ "sem camareira"). Depois de publicado, `suggest` volta a `DRAFT` e as tarefas só mudam na próxima publicação. Versão comparada sob `SELECT … FOR UPDATE` do plano; falha otimista numa tarefa durante a publicação dá `412`, nunca `500`.
- Publicação: grava camareira, posição e `ASSIGNED`; tarefa ausente do rascunho e ainda `ASSIGNED` volta a `PENDING` (`ASSIGNED → PENDING`, SPEC §8.4, confirmada pelo usuário em H19). Tarefa que já andou (`IN_PROGRESS` em diante) nunca é tocada: item com a mesma camareira é ignorado; item que a daria a outra recusa a publicação inteira (`422 ASSIGNMENT_TASK_NOT_ASSIGNABLE`, nada gravado). Item de tarefa `DONE`/`CANCELLED` é ignorado e sai do plano publicado.
- A publicação grava a posse em `task_assignment` só quando a camareira muda (`src/main/kotlin/com/zeny/hotel/housekeeping/application/AssignmentPlansService.kt:379`); só mudar a posição não grava. A posição publicada fica na tarefa para o app manter a ordem depois de novo `suggest`.
- Aviso `notifications.task-assigned`: um por camareira com mudança; republicação sem mudança não avisa. O resultado lista os não avisados (`NO_USER`, `NOT_DELIVERED`).

## Execução, inspeção e posse

- Máquina de estados em `src/main/kotlin/com/zeny/hotel/housekeeping/domain/HousekeepingTask.kt` cobre a SPEC §8.4, inclusive `REJECTED → IN_PROGRESS` (refazer) e `REFUSED → ASSIGNED` (`retry`). O instante de toda transição é `max(agora ou occurredAt corrigido, lastTransitionAt)` (`src/main/kotlin/com/zeny/hotel/housekeeping/domain/HousekeepingTask.kt:401`): nenhum instante fica antes da última transição. `worked_seconds` soma só os trechos em `IN_PROGRESS`.
- Transição inválida: `409 HOUSEKEEPING_TASK_TRANSITION_NOT_ALLOWED`; `start` de tarefa com data futura: `422 HOUSEKEEPING_TASK_NOT_DUE` (tarefas abertas de datas anteriores seguem válidas).
- Ordem de trava única: **tarefa → inspeção → execução do checklist → UH → faxina programada**. Qualquer caminho novo (online, offline, conclusão, conflito) segue essa ordem.
- Concluir: `markCleanIfDirtyWithStatus` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingTaskExecution.kt:264`). A tarefa vai a `AWAITING_INSPECTION` **só** se a UH foi de Suja a Limpa com inspeção pendente; tipo sem inspeção, UH já Limpa/Inspecionada ou tarefa de área vão a `DONE` e a UH não muda (decisão do usuário, H18 d). Execução do checklist já concluída por fora: sem erro e sem segundo `ChecklistCompleted`.
- Recusa por DND chama `setServiceFlagIfOccupied` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingTaskExecution.kt:220`): em UH vaga ou área não muda a UH e responde `200` com a tarefa `REFUSED`. Offline, decide pela ocupação **atual**, não a do `occurredAt`.
- Inspeção: sem dono; qualquer inspetor conclui a aberta por outro, mas a foto obrigatória segue a regra do `checklists` (de quem iniciou) e `inspectorId` é quem concluiu. Uma inspeção `IN_PROGRESS` por tarefa (índice parcial); o `start` sobe a versão da tarefa para serializar dois inícios.
- Aprovar tarefa cuja UH perdeu a pendência (check-out a sujou, ou o `rooms` já aprovou): tarefa `DONE`, UH intocada, a resposta diz que a UH não foi inspecionada; nunca `500` nem `422` do `rooms`. Reprovar com UH sem pendência também deixa a UH como está (decisão revisável: a UH pode seguir pronta).
- Os itens reprovados vivem só na inspeção; tarefa e feed leem `rejectedItems` da **última** inspeção reprovada, que segue visível depois de um refazer aprovado.
- Inspeção voluntária (`POST /api/v1/room-inspections`): sem checklist, só aprova, nunca avisa UH liberada.
- Aviso de UH liberada centralizado em `src/main/kotlin/com/zeny/hotel/housekeeping/application/RoomReleaseNotices.kt:25`: só na passagem de não pronta para pronta, decidida com a linha travada; vai a quem tem `housekeeping.tasks.read`, menos o ator. Novo fluxo que deixe a UH pronta deve passar por ele.
- Posse e conflito RN-22: com `OWN`, a decisão sai com a tarefa travada. Ex-dona (tarefa reatribuída, retirada ou cancelada) tem o comando **registrado** em `task_conflict` e aplicado com alerta `HOUSEKEEPING_TASK_CONFLICT`, sem mudar status, tempos, checklist nem UH. Quem nunca foi dona recebe `REJECTED RESOURCE_OUT_OF_SCOPE`. `markConflict` (`src/main/kotlin/com/zeny/hotel/housekeeping/domain/HousekeepingTask.kt:387`) sobe a versão mas **não** o `updatedAt`. O resumo do conflito não tem texto livre e as fotos ficam sem vínculo (decisões do usuário, H22 c e d). Não há leitura nem resolução do conflito: o sinal durável é `hasConflict`.

## Achados e perdidos e danos

- Vencido = data local de `found_at` no fuso do hotel + `lostAndFoundRetentionDays` ≤ data operacional, calculado na consulta, sem coluna (`src/main/kotlin/com/zeny/hotel/housekeeping/domain/LostAndFoundItem.kt:93`). Descarte e doação só de item vencido (`409 HOUSEKEEPING_LOST_FOUND_NOT_EXPIRED`); devolução a qualquer tempo. O "a quem" da devolução só aparece a quem tem `lostfound.manage` e fica fora da trilha.
- Vínculo do dano à reserva pelo instante do fato: sugere a reserva hospedada na UH só se `max(checkIn.at, roomAssignment.assignedAt)` ≤ instante do fato (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingDamages.kt:353`). Nunca vincula com origem tarefa `CHECKOUT`/`ROOM_MOVE`, em área nem para fato anterior ao check-in atual.
- A revisão **substitui** o vínculo inteiro: revisão sem `reservationId` retira o vínculo (o cliente precisa reenviar o atual para mantê-lo).
- Cobrança: `BillingApi.post` com chave `housekeeping.damage:<id>`, descrição fixa `"Dano na UH <número>"` e `serviceChargeRate = Percent.ZERO` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingDamages.kt:302`). Dano achado depois do check-out não é cobrável pelo fluxo (a conta está encerrada; a recepção reabre e lança à mão).
- Ouvinte `HousekeepingOccurrenceListener` (`ChecklistCompleted`): sujeito `housekeeping.task`, `housekeeping.inspection` (só pela execução da própria inspeção) ou `rooms.room`/`rooms.area` **só de rotina**. Execução avulsa com sujeito UH ou área não gera registro. Deduplicação por (`executionId`, `itemKey`, tipo); a cópia de rotina (`duplicateOf`) cria o próprio registro.

## Permissões

Todas em `src/main/kotlin/com/zeny/hotel/housekeeping/HousekeepingPermissions.kt`; nenhuma sensível. Regras que um agente erra:

- A Camareira (`ROOM_ATTENDANT`) tem `housekeeping.tasks.execute` com `OWN` e **não** tem `housekeeping.tasks.read`. Dar `OWN` a `tasks.read` vazaria a lista do dia, o plano e o tópico `housekeeping`. Ela vê as próprias tarefas pela fonte offline e pela resposta das ações.
- Com `OWN` em `tasks.execute`, tarefa alheia e inexistente dão o mesmo `403 RESOURCE_OUT_OF_SCOPE`; com `ALL`, `404`. A dona é resolvida por `StaffApi.employeeOfUser`; não há coluna de usuário na tarefa.
- `housekeeping.damages.manage` lança na conta **sem** `billing.postings.create` (risco aceito, limitado pela trilha; os modelos que a têm também têm a outra). A tela de papéis deve avisar ao conceder.
- Referência inexistente no corpo dá `400 …UNKNOWN_…` (H16, decisão do usuário); referência existente que fere regra (inativa, contexto errado, não publicada) dá `422`. `403` sempre antes de `404`/`409`/`412`.

## Armadilhas

- `GET /api/v1/housekeeping-tasks?date=` filtra `business_date = :date` (`src/main/kotlin/com/zeny/hotel/housekeeping/infrastructure/HousekeepingTaskPersistence.kt:69`): tarefa aberta de data anterior **não** aparece na lista online. Ela está no plano da data operacional (`assignableUpTo`, mesma classe, linha 145) e no feed offline.
- O texto livre (`notes` da avulsa, descrição dos achados e danos, motivos) nunca vai ao feed offline, à trilha nem a aviso. A descrição de achado e dano montada do checklist usa `ChecklistTriggeredAction.describe`, compartilhada com o `maintenance`.
- Comandos offline usam `ChecklistPhotoPolicy.TOLERATE` (alerta); o online usa `REFUSE`. `CLOCK_SKEW_EXCEEDED` é alerta: o comando é aplicado.
- Custo estimado do dano offline vai como texto decimal (`"45.50"`); número JSON dá `COMMAND_PAYLOAD_INVALID`.
- Testes: os seis tipos da carga nunca são alterados; testes que dependem de "sem modelo de checklist" chamam `HousekeepingExecutionTestSupport.neutralizeGeneralHousekeepingTemplates()`, porque modelos gerais `HOUSEKEEPING` deixados por outros testes no banco compartilhado mudam o resultado (já causou falha intermitente em `HousekeepingOccurrenceListenerTest`). Testes de geração encontram faxinas ativas deixadas por outros testes.

## Desvios da SPEC e dívidas conhecidas

- SPEC §8.2.10: a `Inspection` do código não tem `notes`, tem tarefa e checklist anuláveis e o inspetor é usuário, não colaborador; "quem encontrou" o achado é `UserId`, não `Employee`.
- O "a quem" da devolução é dado pessoal de terceiro em texto livre, sem expurgo até a anonimização.
- Caso raro: reserva de D-1 com check-in em D e a geração de D atrasada ainda ganha `STAYOVER` em D; corrigir exige a data efetiva do check-in no `reservations`.
- Etapa futura que cancele tarefa precisa gravar o *tombstone* de escopo se limpar a camareira; expurgo de tarefa precisa tratar as FKs de `task_conflict` e `task_assignment`.
- Os limites numéricos do resumo do conflito são cópia dos do `checklists` e podem divergir.

## Pedidos em aberto

- **PF-07** (front desktop): a Recepção pede avulsa (`housekeeping.tasks.request`) mas não lê os tipos de limpeza, porque `GET /api/v1/cleaning-types` exige `housekeeping.config.read` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/CleaningTypesService.kt:149` e `:162`), que só Gerente e Governanta têm (`src/main/kotlin/com/zeny/hotel/housekeeping/HousekeepingPermissions.kt:64`). Pedido: aceitar `tasks.request`/`tasks.read` na leitura dos tipos ativos, ou dar `config.read` ao modelo Recepção. Não atendido.
- **PF-08** (front desktop): nenhuma leitura devolve a inspeção aberta de uma tarefa; só a resposta do `inspection/start` traz `id` e `checklistExecutionId`. Perdida a sessão, concluir dá `422 CHECKLIST_REQUIRED_ITEMS_MISSING` e novo início dá `409 HOUSEKEEPING_INSPECTION_ALREADY_OPEN`. Pedido: campo anulável `openInspection {id, checklistExecutionId?, inspectorId, startedAt}` em `HousekeepingTaskResponse` (`src/main/kotlin/com/zeny/hotel/housekeeping/web/HousekeepingTasksController.kt:165`) ou `GET …/{id}/inspection`. A fonte `housekeeping-inspections` também não traz o id da inspeção aberta. Não atendido.
