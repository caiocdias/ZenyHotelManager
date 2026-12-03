# rooms

Cadastro de características, tipos de UH, UHs e áreas comuns; status da UH (ocupação, governança, sinalização), histórico, discrepâncias; períodos OOO/OOS. Código em `src/main/kotlin/com/zeny/hotel/rooms`; API pública `RoomsApi` e eventos (`RoomsEvents.kt`) na raiz. Requisitos em `docs/SPEC.md` RF-UH-01 a 08, §8.4 (máquina de status), RN-05, RN-07, RN-08 e RN-09.

## Lugar na arquitetura

- Camada **Cadastros**, `allowedDependencies = ["shared", "hotel"]`; do `hotel` usa só a data operacional. Módulos da Plataforma (`checklists`, `notifications`, `files`) **não podem** depender de `rooms`: para eles, UH e área são ids opacos (`ChecklistSubject` `rooms.room`/`rooms.area`, `ChecklistLocation`).
- Fonte da verdade de UH, status e bloqueio. O inventário do `reservations` não muda na transação do cadastro nem do OOO: escuta `RoomRegistryChanged` e `OutOfOrderChanged` e refaz as datas a partir da `RoomsApi` (`docs/ARCHITECTURE.md` §11).

## Regras e invariantes

- **Nada é apagado**: sem `DELETE` em `/room-features`, `/room-types`, `/rooms`, `/areas` nem nos períodos OOO/OOS; o trigger `rooms.refuse_delete` recusa no banco (`src/main/resources/db/migration/rooms/V2026_10_15_1957__create_rooms.sql:121`). Os vínculos tipo↔característica e UH↔característica saem quando a edição os retira.
- **Características pré-carregadas** (`VIEW`, `ACCESSIBLE`, `CONNECTING`) têm a chave estável `RoomFeatureKey`; o gestor troca código e nome. Outros módulos procuram "acessível" por `RoomsApi.feature(RoomFeatureKey.ACCESSIBLE)`, **nunca pelo código**. `CONNECTING` é característica da UH, não vínculo entre UHs (decisão do usuário, 2026-10-15).
- **Unicidades no banco** (`room_number_uk`, `room_type_code_uk`, `room_feature_code_uk`, `area_name_uk`) gravadas com `saveAndFlush` e convertidas pelo adaptador em `409 …_ALREADY_IN_USE`: a corrida de dois números iguais dá `409`, nunca `500`. O número de uma UH desativada continua dela.
- **UH ativa só em tipo ativo**: criar, trocar de tipo ou reativar UH com tipo desativado é `422 ROOM_TYPE_INACTIVE`; desativar tipo com UHs ativas é `422 ROOM_TYPE_HAS_ACTIVE_ROOMS`. As duas pontas travam a linha do tipo. Característica já vinculada fica mesmo desativada; só a nova é conferida.
- **Status mora na própria `rooms.room`**: a versão é a mesma do cadastro, então uma mudança de status muda o `ETag` da UH (um `PUT` de cadastro com `ETag` antigo leva `412` depois de uma limpeza).
- **Toda mudança de status passa pelo `RoomStatusChanger`** (`src/main/kotlin/com/zeny/hotel/rooms/application/RoomStatusService.kt:47`), dentro de um caso de uso `@Audited`: trava a UH (`roomForUpdate`, `FOR UPDATE` + `refresh`), aplica o domínio e, se algo mudou, grava um registro por campo em `rooms.room_status_change`, a trilha, `RoomStatusChanged` pelo outbox e a mensagem de tempo real. Repetir a operação do estado atual não grava nada (sem histórico nem evento). Não escreva status por outro caminho.
- **Máquina de governança** no domínio (`Room`), tabela completa na SPEC §8.4; transição fora dela é `422 HOUSEKEEPING_TRANSITION_NOT_ALLOWED`, sem efeito. Única transição fora da SPEC: `Room.applyReturnStatus` (`src/main/kotlin/com/zeny/hotel/rooms/domain/Room.kt:180`), o retorno de um OOO ao `returnStatus`, sem inspeção pendente.
- `markVacant` com origem `CHECK_OUT` também suja a UH (RN-09). A prontidão para check-in (RN-05) é do `rooms`: ativa, Vaga, fora de OOO na data operacional e Inspecionada, ou Limpa sem inspeção pendente; OOS não impede.
- **`RoomStatusSource`** (`MANUAL`, `TASK`, `CHECK_IN`, `CHECK_OUT`, `END_OF_DAY`) é contrato publicado e repetido em `room_status_change_source_ck` (`V2026_10_15_2130__add_room_status.sql:55`). Não acrescente valor por conveniência: a OS de manutenção libera o período com `MANUAL`, e a proveniência fica na trilha `maintenance.*` (decisão U1).
- **Append-only**: `rooms.room_status_change` e `rooms.housekeeping_observation` só têm `SELECT, INSERT` para o papel da aplicação (`V2026_10_15_2130__add_room_status.sql:85`), declaradas no bean `AppendOnlyTables` do módulo.
- **Discrepância** (RF-UH-08) é calculada na consulta, não gravada: a UH diverge quando a **última** observação da governança, feita depois da última mudança de ocupação ou de número de hóspedes (`occupancy_changed_at`), não bate com a recepção. A recepção corrigir, ou uma observação nova que concorde, a resolve. A observação não tem texto livre.
- **Dados de hóspede fora** (RN-13): `RoomStatusChanged`, `OutOfOrderChanged` e `RoomRegistryChanged` não levam número de hóspedes, motivo, responsável nem autor; a fonte offline também não.

## OOO e OOS

- `OUT_OF_ORDER` tira a UH do inventário e da prontidão; `OUT_OF_SERVICE` a mantém vendável e pronta. Datas em **datas de negócio**, inclusive, até 365 dias; "hoje" é sempre `HotelApi.currentBusinessDate()`.
- **Dias bloqueados**: de `startsOn` até `endsOn`, ou até a véspera da liberação (`blockedUntil`; `null` = liberado antes de começar). O banco calcula `blocked_period` (`daterange` meio-aberto) e recusa sobreposição de dois períodos da mesma UH, de qualquer tipo (`out_of_order_overlap_ex`, `src/main/resources/db/migration/rooms/V2026_10_15_2236__create_out_of_order.sql:40`). A aplicação confere antes e converte a violação `23P01` (pelo nome da restrição) no mesmo `409 OUT_OF_ORDER_OVERLAP`.
- **RN-07**: OOO numa UH ocupada com o período incluindo hoje é `422 OUT_OF_ORDER_ROOM_OCCUPIED`. OOS pode, e OOO que só começa depois de hoje também (a reserva atingida é tratada pelo `reservations`, que escuta `OutOfOrderChanged` e notifica `reservations.reallocation-required`).
- **Liberar**: em vigor hoje → `RETURNED` (a UH vai ao `returnStatus` pelo `RoomStatusChanger`); ainda não começado → `CANCELLED`; já terminado → `ENDED` (sem mexer no status); já liberado → nada. Abrir ou liberar sem mudar a governança não publica `RoomStatusChanged`.
- **Ordem das travas**: toda escrita de período trava a UH (`roomForUpdate`) e **depois** o período (`findForUpdate`, com `refresh`). Siga a mesma ordem em qualquer caminho novo, para conviver com as mudanças de ocupação sem deadlock.
- **Step-up**: abrir, alterar e liberar um **OOO** usam `authorization.requireOrApproval` com `X-Approval-Token` (`rooms.outoforder.manage` é sensível); OOS usa `require` simples. A aprovação vincula a ação e o registro (`rooms.room:<id>` na abertura, `rooms.out-of-order:<id>` depois), não as datas. A `RoomsApi` não checa permissão: o step-up é de quem chama (a manutenção faz o próprio).
- O OOO/OOS **não entra na fonte offline** `rooms`: depende da data operacional e não escreve na linha da UH.

## API pública: operações condicionais

- Além das mudanças diretas (`markDirty`, `markClean`, `markOccupied`…, que recusam transição inválida com `422`), a `RoomsApi` tem variantes **condicionais** que decidem **com a linha travada** e não recusam: `markOccupiedIfReady` (check-in do `frontdesk`), `markCleanIfDirty`/`markCleanIfDirtyWithStatus`, `setServiceFlagIfOccupied`, `markInspectedIfPending`, `rejectInspectionIfPending`, `markInspectedIfClean` (governança). As `…WithStatus`/`…IfPending`/`…IfClean` devolvem `RoomStatusOutcome` com antes e depois, inclusive a prontidão (RN-05).
- **Por que existem**: quem age sobre a UH a partir de outro módulo (conclusão de tarefa, inspeção, check-in) não pode ler o status e depois mudar em duas chamadas; a UH pode ter sido suja pelo check-out ou pelo fechamento no meio. Ao criar uma operação nova vinda de outro módulo, faça a variante condicional no `rooms` em vez de ler e decidir fora.
- `recordObservation` registra a observação da governança pela API pública (a conclusão da tarefa), com as regras do endpoint.

## Tempo real e offline

- Tópico `rooms` (exige `rooms.status.read`, só `ALL`): `rooms.room-status` (`id` = UH, `version` = a da UH) a cada mudança de status e `rooms.out-of-order` (`id` = período) ao abrir, alterar e liberar; só quando algo mudou.
- Fonte offline `rooms` (`rooms.offline.read`, só `ALL`; modelos Gerente, Governanta, Camareira e Manutenção): UHs ativas com número, andar e status, sem número de hóspedes nem observações; UH desativada vai como *tombstone*. A posição vem do trigger `rooms.room_offline_change` (toda mudança de cadastro ou status).

## Armadilhas

- **Corrida otimista no período devolve `412`, não `409`.** A liberação manual que perde a corrida contra a conclusão de uma OS cai no `OptimisticLockingFailureException`, que o handler global traduz em `412 PRECONDITION_FAILED` (`src/main/kotlin/com/zeny/hotel/shared/web/ApiExceptionHandler.kt:76`); a convenção para corrida perdida sem `If-Match` do cliente seria `409 CONCURRENT_UPDATE`. Os testes da manutenção aceitam os dois (`src/test/kotlin/com/zeny/hotel/maintenance/WorkOrderConcurrencyAttackTest.kt:134`). Dívida em aberto.
- **Testes**: banco compartilhado. Discrepâncias e painéis sempre filtrados pelas UHs do próprio teste. Teste que edita uma característica pré-carregada devolve o código e o nome originais no fim. Datas partem de `HotelApi.currentBusinessDate()` (o `BusinessDateTest` avança a data). Para conferir eventos pelo outbox, o teste registra um listener próprio (`RoomStatusListenerConfiguration`, `OutOfOrderListenerConfiguration`).
- Views de leitura para relatórios: `rooms.report_room_status` e `rooms.report_out_of_order` (`V2026_11_19_2000__create_room_report_views.sql`), só `SELECT` para o papel da aplicação.

## Pedidos em aberto

- **PF-10 (front desktop, 2026-11-29): número da UH e nome da área legíveis para o modelo Manutenção.** Afeta o `rooms` se a solução for a opção (b), dar ao modelo Manutenção a leitura mínima de UHs e áreas (hoje ele só tem `rooms.outoforder.read`, `rooms.outofservice.manage` e `rooms.offline.read`, `src/main/kotlin/com/zeny/hotel/rooms/RoomsPermissions.kt:64`). Detalhe e estado em `docs/modules/maintenance.md`.
