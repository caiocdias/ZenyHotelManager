# maintenance

Manutenção corretiva (SPEC §5.16, RF-MAN-01 a RF-MAN-03): ordem de serviço (OS) com estados, custos, anexos, observações, aviso urgente, bloqueio da UH em OOO/OOS e abertura automática por item de checklist. Código em `src/main/kotlin/com/zeny/hotel/maintenance`; migrações em `src/main/resources/db/migration/maintenance/`.

A fonte offline `maintenance-work-orders` e os comandos `maintenance.*` estão em `docs/ARCHITECTURE.md` §9; a OS por checklist, em §6.2. Este doc não os repete.

## Fronteira e dependências

- `allowedDependencies` = `shared, hotel, rooms, staff, checklists, files, notifications` (`src/main/kotlin/com/zeny/hotel/maintenance/MaintenanceModule.kt`), subconjunto da linha da ARCHITECTURE §3.1 (que já prevê `inventory` para o custo de peças). O `ModularityTest` exige igualdade exata.
- **Não** depende do `housekeeping`: o local de uma execução de checklist chega no próprio `ChecklistCompleted.location`. Alternativas descartadas: aresta `maintenance → housekeeping` e porta `ChecklistSubjectLocator`.
- Fala com o `rooms` só pela `RoomsApi` (`openOutOfOrder`, `releaseOutOfOrder`, `outOfOrder`, `room`, `area`); o step-up do bloqueio é do `maintenance`, porque a `RoomsApi` não confere permissão.

## OS: estados e regras

- Estados: `OPEN`, `IN_PROGRESS`, `ON_HOLD`, `DONE`, `CANCELLED`. "Aguardando peça ou terceiro" é `ON_HOLD` com motivo. Transições no KDoc de `src/main/kotlin/com/zeny/hotel/maintenance/domain/WorkOrder.kt:83`. `DONE` e `CANCELLED` são finais: editar (inclusive custos), agir, vincular ou desvincular anexo dá `409 WORK_ORDER_TRANSITION_NOT_ALLOWED`.
- Sem `DELETE`: a OS é cancelada, nunca apagada; o papel da aplicação não tem `DELETE` em `work_order` nem em `work_order_attachment` (desvincular marca `detached_at`/`detached_by`). `work_order_note` é só de inserção.
- Local: `roomId` **ou** `areaId`, exatamente um. Inexistente `400 UNKNOWN_ROOM`/`UNKNOWN_AREA`; inativo `422 WORK_ORDER_LOCATION_INACTIVE`. Responsável inexistente `400 UNKNOWN_EMPLOYEE`; inativo `422 WORK_ORDER_ASSIGNEE_INACTIVE` (padrão H16: inexistente é `400`, existente que fere regra é `422`).
- Número legível `OS-<ano>-NNNNNN`, ano da data operacional, pelo `DocumentNumberGenerator` (`src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrdersService.kt:714`). O banco confere o formato (`work_order_number_format_ck`, ano de 2000 a 9999, `src/main/resources/db/migration/maintenance/V2026_11_19_2101__fix_work_order_number_year_check.sql`).
- Custos (`laborCost`, `thirdPartyCost`, `partsCost`): `Money` de 0,00 a 99 999,99, 2 casas (`src/main/kotlin/com/zeny/hotel/maintenance/domain/WorkOrder.kt:384`). O custo de peças é valor informado até existir o `inventory`; o terceiro é texto livre até 200 até existir fornecedor como entidade.
- `POST` só aceita local, categoria, prioridade, descrição, origem e prazo; responsável, terceiro e custos enviados nele são ignorados (convenção de campo desconhecido). O `PUT` é substituição inteira com DTO próprio: os três custos são `required`, sem valor padrão.
- `origin = CHECKLIST` está no enum de entrada mas o `POST` o recusa com `400` no campo `origin` (`src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrdersService.kt:270`): a OS de checklist só nasce pelo ouvinte.
- `category`, `priority`, `origin` e `status` são `x-extensible-enum` (a preventiva entra depois).
- Texto livre (`description`, `holdReason`, `completionNotes`, `cancellationReason`, `thirdPartyName`, observações) nunca vai à trilha (`src/main/kotlin/com/zeny/hotel/maintenance/application/MaintenanceAudit.kt:3`: só ids, estado, custos e tamanhos). A OS não guarda dado de hóspede (RN-13); o contrato orienta a não escrevê-lo na descrição.

## Permissões e escopo

- Códigos `maintenance.workorders.read|request|manage`, sem hífen em `workorders`: o padrão de `PermissionCode` só aceita letras e dígitos por segmento.
- `request` só aceita `ALL`; `read` e `manage` aceitam `OWN` e `ALL`. Dono no `OWN` = quem abriu **ou** o usuário do colaborador responsável (pela `StaffApi`).
- Modelos (`src/main/kotlin/com/zeny/hotel/maintenance/MaintenancePermissions.kt`): Gerente e Manutenção com as três em `ALL` (sem fila invisível: o técnico vê e assume OS sem responsável); Governanta e Recepção com `request` e `read` em `ALL`. O `OWN` existe para roles criadas pelo administrador.
- `403` antes de `404`/`409`/`412`; no `OWN`, OS alheia é `403`, não `404`.
- Anexo: upload exige `request`, download exige `read`. Vincular aceita `request` na OS que o ator abriu e com arquivo que ele mesmo enviou, ou `manage` no escopo dele. Observação: `manage`, ou `request` na OS que o usuário abriu.

## Anexos

- Finalidades `maintenance.work-order-photo` (JPEG/PNG, reencode sem EXIF/GPS) e `maintenance.work-order-document` (PDF), até 10 MB, não sensíveis (`src/main/kotlin/com/zeny/hotel/maintenance/MaintenanceFilePurposes.kt`). Outra finalidade: `422 WORK_ORDER_ATTACHMENT_INVALID`; arquivo já vinculado a outra OS: `409 FILE_ALREADY_ATTACHED`.
- Vincular e desvincular não pedem `If-Match` e não mudam a versão nem o `ETag` da OS: o `ETag` não cobre a lista de anexos.
- O download é pela URL assinada do `files`. No `files`, o `OWN` do download é "quem enviou", não o dono da OS.

## Bloqueio da UH (OOO/OOS)

Código em `src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrderRoomBlocks.kt` (KDoc completo na linha 50).

- `POST /{id}/room-block {kind, startsOn, endsOn}`. O período incoerente (fim antes do início, ou 365 dias ou mais) dá `400 OUT_OF_ORDER_PERIOD_INVALID` **na construção do pedido**, antes de qualquer permissão ou estado (`src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrderRoomBlocks.kt:34`); o limite de 365 é cópia do `OutOfOrder.MAX_DAYS` interno do `rooms`.
- OOO: `requireOrApproval` com `SensitiveAction("maintenance.work-order.block-room", rooms.outoforder.manage, ref)`; OOS: `require(rooms.outofservice.manage)`. O `ref` é `maintenance.work-order:<id>/rooms.room:<roomId>` (`src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrderRoomBlocks.kt:145`): a aprovação fica presa à OS **e** à UH, para não valer se a OS mudar de UH antes do uso.
- Abertura com `returnStatus = DIRTY`, motivo `"OS <número>"` e responsável = nome do colaborador, do terceiro ou "Manutenção", cortado em 120 caracteres. Esse nome e o motivo vão à trilha do `rooms`. Os erros do `rooms` passam como estão. O alerta de reserva alocada no período é do `reservations` (escuta `OutOfOrderChanged`); a OS não espera realocação.
- Recusas: OS de área `422 WORK_ORDER_NOT_ROOM`; bloqueio vigente `409 WORK_ORDER_ROOM_ALREADY_BLOCKED`; trocar o local no `PUT` com bloqueio vigente `409 WORK_ORDER_LOCATION_LOCKED`.
- **Bloqueio vigente** = `outOfOrderId` presente e período não liberado. Um período que terminou sozinho continua vigente (trava local e novo bloqueio) até a OS concluir ou cancelar.
- **Concluir** libera sem step-up (RF-MAN-03: o bloqueio já foi autorizado para a OS) por `releaseOutOfOrder(id, RoomStatusSource.MANUAL)`; a UH volta Suja. Período já liberado à mão no `rooms` não faz a conclusão falhar.
- **Cancelar** com bloqueio vigente exige o que o `rooms` exige para liberar: OOO, aprovação (`maintenance.work-order.cancel`, ref com a UH do período); OOS, `rooms.outofservice.manage`. Sem bloqueio vigente, só `manage`.
- Prorrogar ou encurtar o período é pelo `PUT` do período no `rooms`, não pela OS.

## OS por checklist e observações

- `src/main/kotlin/com/zeny/hotel/maintenance/application/MaintenanceChecklistListener.kt:24`: uma OS por ação `OPEN_OCCURRENCE` de tipo `MAINTENANCE` com local existente e ativo; `origin = CHECKLIST`, `priority = NORMAL`, categoria mapeada pelo nome ou `OTHER`, `openedBy` = executor. Sem local, local inexistente ou inativo: ignora com log só de ids.
- Idempotência: chave = execução de referência (`duplicateOf ?: executionId`) + item, com índice único e trava consultiva `pg_advisory_xact_lock` (`src/main/kotlin/com/zeny/hotel/maintenance/infrastructure/WorkOrderPersistence.kt:89`) contra entregas simultâneas. O mesmo defeito marcado em dias diferentes abre uma OS por execução (decisão revisável).
- Observações: `POST /{id}/notes` (1 a 1000 caracteres) e o comando offline `add-work-order-note`. Id de OS ou de observação já usado: `409 WORK_ORDER_ID_IN_USE`.

## Aviso urgente

`notifications.urgent-work-order` ao criar OS `URGENT` ou ao editá-la de outra prioridade para `URGENT` (`src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrdersService.kt:394`); editar OS que já era urgente não reavisa. Vai a quem tem `maintenance.workorders.manage` em qualquer escopo, menos o ator, com número, local e categoria, sem a descrição. Limitação conhecida: quem tem `manage` com `OWN` recebe aviso de OS que não é dele.

## Porquês e decisões revisáveis

- A liberação do OOO grava origem `MANUAL` no histórico da UH para não mudar o enum publicado `RoomStatusSource` nem a restrição do banco; a proveniência fica na trilha `maintenance.*`.
- Concluir libera sem step-up e cancelar com bloqueio pede o step-up do `rooms`. Ressalva aberta ao usuário: quem tem `manage` pode concluir em vez de cancelar e liberar o OOO sem aprovação.
- OS final não aceita mudança de custo.
- A descrição vai ao feed offline do técnico, exceção registrada à regra de não levar texto livre ao feed (ARCHITECTURE §9).
- Comando offline recusado vira `REJECTED` sem registro de conflito: notas e custos offline recusados se perdem. O offline não abre bloqueio nem cancela (exigem step-up online).

## Armadilhas

- Status e categoria da OS são espelhados em enums locais do `reporting` (`MaintenanceStatus`, `MaintenanceCategory` em `src/main/kotlin/com/zeny/hotel/reporting/application/MaintenanceReportService.kt`), guardados por teste contra os CHECKs do banco (`ReportingAttackTest`). Valor novo de status ou categoria exige atualizar o enum do `reporting` e a view `maintenance.report_work_orders`.
- Testes que baixam `/api/v1/sync/changes` chamam antes `InventoryListenersQuiescence.await(jdbc)` (`src/test/kotlin/com/zeny/hotel/testsupport/InventoryListenersQuiescence.kt`).
- O feed lê `rooms.room`/`rooms.area` uma vez por linha (N+1, aceito para 30 UHs); número da UH e nome da área no feed podem ficar defasados depois de renomear.
- O `201` da observação aponta para a OS, não para a observação; observações não têm limite por OS na listagem.
- `WORK_ORDER_ID_IN_USE` é um oráculo de existência de OS para quem só tem `request` (ids UUIDv7; aceito).

## Pedidos em aberto

- **PF-10** (front desktop): `WorkOrderResponse` (`src/main/kotlin/com/zeny/hotel/maintenance/web/WorkOrdersController.kt:523`) traz só `roomId` e `areaId`, e o modelo Manutenção não tem `rooms.registry.read`, `rooms.status.read` nem `staff.employees.read` (`src/main/kotlin/com/zeny/hotel/rooms/RoomsPermissions.kt:66` e `:83`); a lista e o detalhe da OS no desktop mostram "UH —" e a abertura fica sem local para escolher. Pedido: trazer número da UH, nome da área (e, se possível, nome do responsável) na resposta e na lista, ou dar ao modelo Manutenção a leitura mínima de UHs e áreas. Não atendido. Hoje a única fonte desses nomes para o técnico é a fonte offline `rooms` (`rooms.offline.read`, que o modelo Manutenção tem) e o próprio feed `maintenance-work-orders` (`src/main/kotlin/com/zeny/hotel/maintenance/infrastructure/WorkOrderOfflineSource.kt:88`).
