# staff

Setores, colaboradores, turnos, padrões de escala e a escala do dia. Código em `src/main/kotlin/com/zeny/hotel/staff`; API pública `StaffApi` na raiz. Requisitos em `docs/SPEC.md` RF-PES-01 a 04 e RF-ACS-12; setores pré-carregados na SPEC §5.3.

## Regras e invariantes

- **Nada é apagado.** Setor e colaborador não têm `DELETE`, e o trigger `staff.refuse_delete` (`src/main/resources/db/migration/staff/V2026_10_14_2320__create_staff.sql:139`) recusa a exclusão no banco. Colaborador sai por `deactivate`.
- **Setores pré-carregados** vêm da migração com a chave estável `DepartmentKey`. O nome é renomeável; a chave não muda. Outros módulos procuram um setor pela chave, nunca pelo nome.
- **Vínculo colaborador ↔ usuário** (H7): um usuário tem no máximo um colaborador (`employee_user_uk`, `V2026_10_14_2320__create_staff.sql:48`). Só um `userId` **novo** é validado pela `IamApi.findUser` (inexistente `400 UNKNOWN_USER`, inativo `422 USER_INACTIVE`, já vinculado `409 USER_ALREADY_LINKED`); manter o vínculo atual não falha, mesmo que o usuário tenha sido desativado depois.
- **Turno** em horas e minutos no fuso do hotel. Fim antes do início = atravessa a meia-noite, e a entrada pertence à data em que o turno **começa**. Quem calcula "quem está trabalhando às HH:MM" precisa olhar também o turno da véspera que atravessa a meia-noite (o `checklists` faz isso nas rotinas).
- **Padrões de escala**: `TWELVE_THIRTY_SIX` (um dia sim, um não, contado do início), `SIX_ON_ONE_OFF` (ciclos de 7 a partir do início) e `FIXED` (nos `weekdays`). Dois padrões ativos do mesmo colaborador não se sobrepõem: `409 SCHEDULE_PATTERN_OVERLAP`, repetido no banco por `EXCLUDE USING gist` (`schedule_pattern_overlap_ex`, `V2026_10_14_2320__create_staff.sql:98`).
- **Uma entrada por colaborador e data** (`schedule_entry_day_uk`, `V2026_10_14_2320__create_staff.sql:124`).
- **Manual prevalece sobre padrão.** `POST /api/v1/schedule/generate` cria, refaz e retira só as entradas `source = PATTERN`; as `MANUAL` (`SHIFT`, `SWAP`, `DAY_OFF`, `ABSENCE`, `VACATION`) nunca são sobrescritas nem retiradas pela geração.
- **Geração só para a frente**: período de até 92 dias (`src/main/kotlin/com/zeny/hotel/staff/domain/SchedulePlanner.kt:37`) a partir da data operacional; antes dela, `422 SCHEDULE_PERIOD_IN_PAST`. A geração ignora colaboradores inativos.
- **Desativar um colaborador** retira as entradas de **trabalho** dele a partir da data operacional, cada uma na trilha; folgas, faltas e férias ficam (`src/main/kotlin/com/zeny/hotel/staff/application/StaffRegistry.kt:166`).
- **Concorrência**: toda escrita sobre um colaborador o trava antes (`SELECT … FOR UPDATE`); a geração trava os colaboradores do escopo em ordem de id, para não haver deadlock entre duas gerações.
- **Escopo `OWN` na escala**: `staff.schedule.read` com `OWN` mostra só o colaborador vinculado ao usuário, filtrado na SQL; o padrão de outro colaborador responde `404` (não revela que existe). Modelos: Gerente tudo; Governanta as leituras com `ALL`; Camareira, Manutenção e Garçom `staff.schedule.read` com `OWN`. Nenhuma permissão do `staff` é sensível.

## API pública (`StaffApi`)

- Sem checar permissão: quem chama já se autorizou. `departments()`, `daySchedule(date, departmentId)` (quem trabalha na data no setor, com o turno, em ordem de início; **sem** folgas, faltas e férias), `employeeOfUser(userId)` e `employees(ids)` (busca em lote).
- `employees(ids)` existe para quem precisa saber, ao publicar algo calculado antes, se um colaborador saiu da escala ou foi desativado no meio (a distribuição da governança avisa quem foi removido).
- Quem usa: `checklists` (setor e escala para os candidatos das rotinas), `housekeeping` (distribuição das camareiras), `frontdesk` (setor e responsável dos recados: valida o setor contra `departments()`, `src/main/kotlin/com/zeny/hotel/frontdesk/application/TraceService.kt:229`), `maintenance` (responsável da OS e fonte offline).

## Armadilhas

- **Colaborador ativo com usuário desativado no `iam`** continua aparecendo na escala e como candidato de rotinas de checklist (impacto aceito: sem permissões, ele não age). Não filtre por isso no `staff`.
- **Ler setores exige `staff.employees.read`**, que a Recepcionista não tem no modelo padrão. Tela de outro módulo que precise listar setores (recados) esbarra nisso: veja "Pedidos em aberto".
- **Testes**: o banco é compartilhado. A geração de escala nos testes sempre limita o setor ou o colaborador; sem isso, refaz a escala de colaboradores de outros testes. `StaffTestSupport` cria setor, colaborador, turno e padrão pela API. As datas partem de `HotelApi.currentBusinessDate()`.

## Integrações

- Dependências: `shared`, `iam` (só a `IamApi`, para validar o vínculo) e `hotel` (a data operacional e o fuso).
- O setor de governança é achado por `DepartmentKey.HOUSEKEEPING` em `departments()` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/AssignmentPlansService.kt:339`): o padrão para qualquer módulo que dependa de um setor pré-carregado.

## Pedidos em aberto

- **PF-01 (front desktop, 2026-11-15): setores legíveis para quem trabalha com recados.** A Recepcionista cria recados com setor, mas `GET /api/v1/departments` exige `staff.employees.read` (`src/main/kotlin/com/zeny/hotel/staff/application/StaffRegistry.kt:76`), que o modelo dela não tem. Pedido: (a) aceitar também `frontdesk.traces.read` ou `frontdesk.traces.manage` na listagem de setores, ou (b) uma leitura própria no `frontdesk` (por exemplo `GET /api/v1/traces/departments`) com `frontdesk.traces.manage`. Ainda não atendido: a resposta do recado já traz `departmentName`, mas não há como listar os setores para escolher. Até lá, o hotel dá `staff.employees.read` ao papel da recepção pela tela de roles. O lado do recado está em `docs/modules/frontdesk.md`.
