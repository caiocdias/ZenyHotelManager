# audit

Trilha de auditoria de toda escrita (RF-ACS-11, RNF-11). A anotação `@Audited` e as portas `AuditContext`, `AuditTrail` e `AppendOnlyTables` ficam em `src/main/kotlin/com/zeny/hotel/shared/Auditing.kt`; o aspecto, em `shared/infrastructure/audit/`; a gravação, a máscara e a consulta, no módulo `audit` (`src/main/kotlin/com/zeny/hotel/audit`). O fluxo está em `docs/ARCHITECTURE.md` §5 (item 6) e a tabela *append-only* em §8.3 e §11.

## Regras

- **Toda escrita é auditada:** todo método público `@Transactional` sem `readOnly` na camada `application` leva `@Audited("<módulo>.<entidade>.<verbo>")`. A regra ArchUnit `writeUseCasesAreAudited` (`src/test/kotlin/com/zeny/hotel/architecture/LayerRules.kt:97`) barra o que faltar, inclusive `@Transactional` na classe e o `jakarta.transaction.Transactional`. O `handle` de todo `OfflineCommandHandler` também (`offlineCommandHandlersAreAudited`, `LayerRules.kt:108`).
- **Código da ação:** minúsculas e kebab-case, estável depois de publicado (`iam.user.reset-password`, `housekeeping.task.complete-offline`). É o mesmo formato da `SensitiveAction` e **não** o do `PermissionCode` (que aceita camelCase e recusa hífen). O tipo da entidade segue `<módulo>.<entidade>` (`AuditScopes.kt:164` recusa outro formato).
- **Mesma transação:** o aspecto (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/audit/AuditAspect.kt:42`) roda **dentro** da transação do caso de uso; a ordem é fixada em `AuditOrdering` e o `@EnableTransactionManagement` do `shared` substitui o do Boot (`AuditAspect.kt:104`). Rollback não deixa entrada; falha ao montar ou gravar a entrada desfaz a escrita. Fora de uma transação de escrita, o método falha com `IllegalStateException` antes de executar.
- **Rollback em toda exceção** (`rollbackOn = ALL_EXCEPTIONS`, `AuditAspect.kt:104`; decisão em ARCHITECTURE §5, item 6): exceção *checked* também desfaz a escrita, então nunca há escrita confirmada sem entrada. Os únicos que confirmam em erro são os `noRollbackFor` explícitos de quem grava a recusa: `src/main/kotlin/com/zeny/hotel/iam/application/Authentication.kt:80` e `:124`, `TokenRefreshService.kt:43`, `src/main/kotlin/com/zeny/hotel/iam/application/Approvals.kt:117` e `src/main/kotlin/com/zeny/hotel/files/application/FilesService.kt:215`.
- **Ficam fora da trilha** os dados técnicos: expurgos de dado transitório em `infrastructure` (refresh tokens trocados, chaves de idempotência, publicações concluídas do outbox, resultados de comandos offline), a re-cifragem de documentos (o valor não muda, só a chave) e o contato do agente de impressão. O expurgo de dado de usuário (anexos órfãos, tokens de cartão, dados sensíveis da FNRH) **passa** por um caso de uso auditado, com ator sistema.

## Descrever a mudança

Injete `AuditContext` e descreva cada entidade dentro do método:

- `track(tipo, id) { retrato }` para uma que já existe: o retrato de agora é o "antes" e o do fim do método, o "depois". Sem mudança, não há entrada.
- `created(tipo, id) { retrato }` para uma criada; `record(tipo, id, antes, depois)` com os valores prontos.
- `attributeTo(usuário, sessão)` quando a requisição não traz o ator (login, refresh).
- `approval(id)`: a porta `Authorization` já o chama ao consumir o token de aprovação.
- `noChanges()` quando nada foi escrito (sem outras descrições, não grava nada).
- Sem nenhuma descrição, grava-se uma entrada só com a ação: a escrita nunca fica sem entrada.
- Ator: o de `attributeTo`, senão o da requisição (`CurrentActor`); sem nenhum (listener, job, realm de serviço), `user_id` nulo, que é o sistema.

## Retratos

- Data classes ou mapas só com o que interessa a quem audita (os do `iam` em `src/main/kotlin/com/zeny/hotel/iam/application/IamAudit.kt`). Nunca hash de senha ou PIN, token, valor decifrado, texto livre do provedor, referência do provedor nem dado de hóspede que não precise estar ali. Texto livre digitado pelo usuário (motivo de reembolso, notas) também fica fora quando pode conter dado pessoal.
- **Credencial de integração nunca vai à trilha, nem o usuário** (decisão vigente desde a FNRH): a configuração de uma integração registra só se há credencial (`secretSet`, `passwordSet`), o ambiente e o que não é segredo.
- `track` compara "antes" e "depois" por `equals` (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/audit/AuditScopes.kt:56`): o retrato precisa ter igualdade de valor (data class, mapa, lista). Uma classe comum sem `equals` gera entrada mesmo sem mudança.
- **Máscara da trilha** (`src/main/kotlin/com/zeny/hotel/audit/infrastructure/AuditValues.kt`), em qualquer nível do JSON, como `"***"`:
  - propriedade com `@AuditMasked`;
  - propriedade cujo nome tem uma das palavras de `SENSITIVE_WORDS` (`AuditValues.kt:89`: `password`, `pin`, `token`, `secret`, `hash`, `salt`, `credential`, `cipher`, `encrypted`, entre outras), separando camelCase, snake_case e kebab-case; booleanos e nulos não são mascarados (`hasPin`, `secretSet` continuam);
  - texto com formato de segredo (`AuditValues.kt:110`): valor do `FieldCipher` (`v1:<chave>:…`), token do `TokenSealer` (`t1:<chave>:…`, ao menos 38 caracteres depois da chave), hash Argon2 ou bcrypt, JWT.
- **Armadilha da máscara por nome:** um id inofensivo cujo nome tem uma dessas palavras (`cardTokenId`, `tokenGeneration`, `pinLockedUntil`) sai como `"***"`. Escolha outro nome no retrato quando o valor precisa ficar legível.
- A máscara é a rede de segurança, não o controle: o retrato é que não deve levar o segredo.

## Recusas

- `@Audited(…, recordRejections = true)` grava também a recusa por `DomainException`: resultado `REJECTED` com o `code`, uma entrada por entidade já descrita (mesmo sem mudança). Ela só fica se a transação confirmar, então o método precisa de `noRollbackFor` (como a falha de login, que conta para o bloqueio).
- Recusa sem entidade descrita (login inexistente, refresh desconhecido) não gera entrada.

## Aninhamento e chamadas internas

- Cada invocação de um método `@Audited` tem o seu escopo, numa pilha por thread (`AuditScopes.kt:117`). Um `@Audited` de outro bean chamado de dentro de outro grava as **próprias** entradas: um pedido que passa por dois módulos pode gerar duas ou três entradas, cada uma da sua entidade (o reembolso integrado grava `billing.refund-request.request`, `payments.refund.request` e `payments.refund.order`; custo aceito).
- `approval(id)` marca só o escopo corrente: as entradas do método em que `requireOrApproval` é chamado levam o `approval_id`; um `@Audited` aninhado que abre depois não o herda.
- Chamada a um método `@Audited` do **mesmo** bean não passa pelo proxy: nem aspecto nem `@Transactional` rodam. Separe o passo em outro bean.

## Trilha e consulta

- Tabela `audit.audit_entry` (`src/main/resources/db/migration/audit/V2026_10_14_1742__create_audit_entry.sql`): usuário e sessão (nulos = sistema), instante, ação, resultado e código, tipo e id da entidade, `before_state` e `after_state` em `jsonb` e `approval_id`. O papel da aplicação só tem `SELECT, INSERT`, e a partida recusa um papel que possa alterá-la.
- Outras tabelas *append-only* de um módulo declaram um bean `AppendOnlyTables` (`src/main/kotlin/com/zeny/hotel/shared/Auditing.kt:137`); a partida confere que o papel conectado não consegue `UPDATE`, `DELETE` nem `TRUNCATE` nelas (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/DatabaseRoleGuard.kt`).
- `GET /api/v1/audit-entries` (`userId`, `entityType`, `entityId`, `from` inclusivo, `to` exclusivo; cursor, das mais recentes para as mais antigas) exige `audit.read`, que só o Administrador recebe.

## Padrões dos módulos

- Comando offline: uma entrada por comando, com ação própria (`<módulo>.<entidade>.<verbo>-offline`), para distinguir da ação online que reaproveita o mesmo caso de uso. Um conflito RN-22 ganha entrada própria (`housekeeping.task-conflict`): sem ela, do segundo conflito na mesma tarefa em diante não sobrava registro, porque a linha da tarefa não muda.
- Job que age sobre dado de negócio: uma entrada por item (ou uma por execução, só com modo e contagens, quando o item é dado sensível, como o expurgo da FNRH), sempre com ator sistema.

## Testes

- `src/test/kotlin/auditexample/` (`AuditProbeConfiguration`) exercita o aspecto; `AuditTrailTest` e `AuditValuesTest` (em `src/test/kotlin/com/zeny/hotel/audit/`) cobrem a gravação e a máscara; `IamAuditTest` confere cada escrita do `iam`; `RollbackOnAllExceptionsTest` prova que uma *checked* não deixa nem a escrita nem a entrada.
- Ao contar entradas num teste, filtre pela entidade do próprio teste: o banco é compartilhado entre contextos.
