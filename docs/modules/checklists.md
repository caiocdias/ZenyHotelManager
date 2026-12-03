# checklists

Motor genérico de checklists: modelos com rascunho e versões imutáveis, execução online e offline, fotos, rotinas geradas na virada da data e relatórios de conformidade. Código em `src/main/kotlin/com/zeny/hotel/checklists`; API pública `ChecklistsApi`, tipos de conteúdo e execução e o evento `ChecklistCompleted` na raiz. Requisitos em `docs/SPEC.md` RF-CHK-01 a 09, §5.15, §8.2.11 e RN-22; fluxo offline da governança em `docs/ARCHITECTURE.md` §6.2.

## Lugar na arquitetura

- Camada **Plataforma**, `allowedDependencies = ["shared", "hotel", "staff", "files"]` (`src/main/kotlin/com/zeny/hotel/checklists/ChecklistsModule.kt:23`), todas só pelas APIs públicas; o `ModularityTest` confere a lista exata.
- **O motor não conhece UH, estoque, rouparia nem manutenção.** Tipo de UH, tipo de limpeza, área, ativo, insumo, tipo de enxoval, sujeito (`ChecklistSubject(type, id)`) e local (`ChecklistLocation`) são **ids opacos, nunca conferidos** (o `checklists` não pode depender de `rooms`, camada acima). Quem consome confere.
- As ações dos itens (`CONSUME_STOCK`, `LINEN_EXCHANGE`, `OPEN_OCCURRENCE`) são tratadas por quem escuta `ChecklistCompleted` (governança e manutenção hoje; estoque e rouparia quando existirem). O `checklists` nunca chama esses módulos.
- Persistência por `JdbcClient` (sem JPA), com o conteúdo em `jsonb` num formato próprio da persistência (`StoredContent`), separado dos tipos da raiz: mudar um tipo público não muda o JSON gravado sem querer.

## Modelos e versões

- O modelo tem nome, contexto (`ChecklistContext`, fixo desde a criação), ativo e um **rascunho**. Publicar congela o rascunho em `checklists.checklist_version` com o número seguinte; a versão **nunca muda**: *append-only* para o papel da aplicação e o trigger `checklist_version_immutable` recusa `UPDATE`/`DELETE` até do dono (`src/main/resources/db/migration/checklists/V2026_10_16_0340__create_checklist_templates.sql:84`).
- Editar um modelo publicado só muda o rascunho (`hasUnpublishedChanges`). Publicar sem diferença da última versão é `422 CHECKLIST_NOTHING_TO_PUBLISH`. Publicar exige `If-Match`: publica-se o rascunho que se viu.
- **Trava do modelo num comando à parte**: `SELECT … FOR UPDATE` só na linha do modelo, sem o `LEFT JOIN` da versão (`src/main/kotlin/com/zeny/hotel/checklists/infrastructure/JdbcChecklists.kt:218`). Com o join no mesmo comando, quem esperou a trava reavaliaria só a linha do modelo e não veria a versão nova; duas publicações simultâneas com o mesmo `ETag` dariam duas versões em vez de uma versão e um `412`.
- Modelo nunca é apagado; desativado, não é editado nem publicado (`422 CHECKLIST_TEMPLATE_INACTIVE`) e sai da escolha.
- **Chave do item** (`key`) é única no modelo e **estável entre versões**: condições, respostas, ações disparadas e relatórios a citam. Renomear o rótulo não muda a chave; trocar a chave quebra o histórico de "itens mais reprovados".
- **Condição** (`visibleWhen`) só sobre item **anterior** na ordem do modelo, do tipo `CHECK` ou de escolha; sem ciclo por construção. A visibilidade é em cadeia: condição sobre item oculto não é atendida.
- **Aplicabilidade** (`ApplicabilityRule`): cada conjunto não vazio precisa conter o atributo do sujeito; várias regras valem como "ou"; modelo sem regras é o **geral** do contexto. É versionada com o conteúdo: a escolha usa a da última versão publicada.
- `resolveTemplate(context, attributes)`: entre os modelos ativos e publicados do contexto, o de regra que casa e mais específica (mais critérios restritos), senão o geral; empate, o criado primeiro; nenhum, `null`.
- `required` é `false` por padrão em todos os tipos (foto nunca obrigatória por padrão) e só vale quando o item aparece.

## Execução

- Situações `PENDING` (só de rotina) → `IN_PROGRESS` → `COMPLETED`. A execução guarda a **versão usada** (RF-CHK-06), `startedAt`/`completedAt` **reais** (offline: os do dispositivo corrigidos), a sessão e os `commandId` de início e fim. Nunca é apagada; concluída, não muda mais.
- **Só o executor responde e conclui** (`403 CHECKLIST_EXECUTOR_REQUIRED`, mesmo com `ALL`). Na rotina, quem dá `start` primeiro vira o executor.
- Concluir exige resposta em todo obrigatório **visível** (`422 CHECKLIST_REQUIRED_ITEMS_MISSING`, chaves em `missingItems`). A resposta de item oculto sai na conclusão, e a foto dela é desvinculada.
- **`ChecklistCompleted` sai uma vez**, pelo outbox, na transação da conclusão. Concluir de novo é `409 CHECKLIST_EXECUTION_ALREADY_COMPLETED`; a trava da linha enfileira duas conclusões simultâneas.
- **Consumidores deduplicam por `executionId` + `itemKey` + tipo da ação**. A execução registrada à parte de uma rotina (`duplicateOf`) publica o próprio evento com as próprias ações (decisão do usuário, 2026-10-16): o consumidor decide se aplica (não baixar estoque em dobro, por exemplo).
- `ChecklistTriggeredAction.describe` (`src/main/kotlin/com/zeny/hotel/checklists/ChecklistsEvents.kt:65`) é a regra única de descrição de uma ocorrência (rótulo, categoria, nota). Governança e manutenção a usam; não monte a descrição de novo no consumidor.
- **Local da execução** (`ChecklistLocation(roomId | areaId)`, exatamente um): `ChecklistsApi.startExecution(…, location)` tem o parâmetro **obrigatório** de propósito: o dono do sujeito declara o local ou `null`. Na rotina, sujeito `rooms.room`/`rooms.area` vira o local; execução avulsa do cliente (endpoint e offline) fica sem local; a duplicata copia o da original. O local vai em `ChecklistCompleted.location` (a manutenção abre a OS com ele), mas **não** na resposta HTTP da execução.
- **Observação (`note`)** vai em claro no evento e em `checklist_answer.note` (decisão do usuário, 2026-10-16). Não deve conter dado de hóspede (RN-13); o aviso está no DTO, mas nada impede.

## Fotos

- Finalidade `checklists.photo` (JPEG/PNG até 10 MB, com reencode; upload `checklists.executions.execute`, download `checklists.executions.read`). Cada foto nova é conferida com `FilesApi.find` (finalidade certa, **enviada pelo executor**, sem outro dono) e vinculada à execução na transação; a que sai das respostas é desvinculada e o expurgo do `files` a apaga depois.
- **A foto precisa ser de quem iniciou a execução** (`src/main/kotlin/com/zeny/hotel/checklists/application/ExecutionOperations.kt:318`), também quando a Governanta conclui. Se a Governanta inicia a tarefa, ela vira a executora, e a foto que a camareira mandar depois é recusada (decisões (f) e (k) da governança).
- **Online** recusa: foto inexistente `422 CHECKLIST_PHOTO_NOT_FOUND`, inválida `422 CHECKLIST_PHOTO_INVALID`. **Offline e pela API pública com `TOLERATE`**, nenhuma das duas perde o checklist (H10, RN-22): a resposta fica sem a foto, com `photoMissing` (conta como respondida num item de foto obrigatório), e o comando é aplicado com o alerta `CHECKLIST_PHOTO_MISSING` ou `CHECKLIST_PHOTO_INVALID`. A política é escolhida por quem chama (`ChecklistPhotoPolicy`, `src/main/kotlin/com/zeny/hotel/checklists/ChecklistExecutions.kt:158`).

## Offline

- Comandos `checklists.start-execution` e `checklists.complete-execution`; fontes `checklist-templates` e `checklist-executions` (ambas com `checklists.executions.execute`). A conclusão da tarefa de governança offline **não** usa estes comandos: vai por `housekeeping.complete-task` (`docs/ARCHITECTURE.md` §6.2).
- Execução avulsa offline usa o **`commandId` como id**. Versão já substituída é aceita e guardada, com o alerta `CHECKLIST_VERSION_OUTDATED`.
- **Horários** (RN-22): início = `occurredAt` corrigido do comando de início; fim = o do comando de conclusão; cada `answeredAt` + a mesma defasagem (`occurredAt − deviceOccurredAt`), nunca depois do fim nem antes do início.
- **Rotina já assumida por outra pessoa** nunca é descartada: a execução deste usuário é registrada à parte (`duplicate_of` = a original, id = `commandId`) com o alerta `CHECKLIST_ROUTINE_ALREADY_TAKEN`; o `complete-execution` que cita a original conclui a dele.
- **Texto do modelo vai ao aparelho**: rótulos e títulos são exceção aceita pelo usuário (2026-10-16) à regra "nada de texto livre nas fontes offline": é configuração do gestor, nunca dado de hóspede. As respostas não vão.

## Rotinas

- Geradas **só** pelo `ChecklistRoutineListener` (`@ApplicationModuleListener` de `BusinessDateAdvanced`, `src/main/kotlin/com/zeny/hotel/checklists/application/ChecklistRoutines.kt:212`); não há endpoint de geração. Rotinas só aparecem depois de um fechamento do dia.
- Para cada rotina ativa de modelo ativo e publicado que ocorre na data nova: uma execução `PENDING` com `due_at` = a data no horário da rotina (fuso do hotel) e os **candidatos** = colaboradores ativos com usuário vinculado, escalados no setor (`StaffApi.daySchedule`) num turno que cobre o horário: turno da data ou turno da véspera que atravessa a meia-noite. Folga, falta e férias não estão na escala do dia.
- **Idempotente**: `INSERT … ON CONFLICT DO NOTHING` sobre `checklist_execution_routine_day_uk` (`routine_id`, `business_date`, sem as registradas à parte); o evento reentregue não duplica.
- A versão da execução de rotina é escolhida na partida (a última publicada ao assumir online; a do app offline), não na geração.
- Colaborador ativo cujo usuário foi desativado no `iam` continua candidato (impacto aceito: sem permissões, não age).
- Com `OWN`, cada candidato é dono da pendente (`= ANY (candidate_ids)` na SQL): leitura alheia por id é `404`, comando `403 RESOURCE_OUT_OF_SCOPE`.

## Relatórios

- Views `checklists.report_execution_compliance`, `report_check_item_outcome` e `report_location_history`, sem respostas de texto, observações nem fotos; o papel da aplicação só tem `SELECT` nelas.
- **Conformidade** (regra única em `src/main/kotlin/com/zeny/hotel/checklists/domain/CheckOutcomes.kt`): só itens `CHECK` têm resultado; "não se aplica" fica **fora do denominador** (OK / (OK + NÃO OK), `Percent` com 4 casas e `HALF_EVEN`); sem nada avaliado, a taxa é `null`, nunca zero. Item oculto não conta. A execução à parte de rotina conta como as outras (foi uma verificação de fato).
- Exigem `checklists.reports.read` (só `ALL`); ler execuções não basta. Sem CSV no `checklists` (exportação é RF-REL-07).

## API pública: pontos de atenção

- `template(id)` devolve o `ChecklistTemplateSummary` **público** (id, contexto, ativo, publicado). Existe outra `data class ChecklistTemplateSummary` em `src/main/kotlin/com/zeny/hotel/checklists/application/ChecklistsPorts.kt:43` (a da listagem); a implementação usa o nome qualificado (`src/main/kotlin/com/zeny/hotel/checklists/application/ChecklistTemplates.kt:179`). Cuidado com o import.
- `currentVersion(templateId)`: a versão publicada vigente. `completeExecutionIfOpen(…, photoPolicy)`: trava a execução; **já concluída por fora devolve `null`**, sem erro, sem trilha e sem segundo `ChecklistCompleted`, e as respostas são ignoradas. É o que a governança usa para concluir a tarefa sem disputar com o executor.
- `startExecution` com id já usado: `409 CHECKLIST_EXECUTION_ALREADY_EXISTS`, pela violação de `checklist_execution_pk` reconhecida pelo nome da restrição.

## Armadilhas

- **Testes**: banco compartilhado. O teste do `resolveTemplate` desativa todos os modelos `EVENT` antes (`src/test/kotlin/com/zeny/hotel/checklists/ChecklistTemplatesApiTest.kt:536`); não dependa de um modelo `EVENT` ativo em outro teste. O contexto `RESTAURANT` é usado só pelo `ChecklistExecutionsApiTest`. Relatórios: filtre sempre pelo modelo ou local do próprio teste.
- O outbox só grava a publicação de `ChecklistCompleted` com listener: os testes importam `ChecklistExecutionsTestConfiguration` (listener de teste). O `BusinessDateTest` filtra a publicação pelo próprio listener, porque o das rotinas também recebe `BusinessDateAdvanced`.
- Recusas do conteúdo voltam como `400` com o caminho do campo em `errors[]` (`sections[0].items[2].visibleWhen.itemKey`); o cliente usa esse caminho para marcar o campo.
