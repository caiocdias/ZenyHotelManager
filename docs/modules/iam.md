# iam

Autenticação (login, sessões de dispositivo, JWT), catálogo de permissões, roles e usuários, e aprovação de superior (step-up). O código fica em `src/main/kotlin/com/zeny/hotel/iam`; as portas que os outros módulos usam ficam na raiz do `shared` (`Permissions.kt`, `Authorization.kt`, `Approvals.kt`, `ServiceCredentials.kt`, `Actors.kt`), e as cadeias HTTP em `src/main/kotlin/com/zeny/hotel/shared/web/SecurityConfiguration.kt`. O desenho está em `docs/ARCHITECTURE.md` §8.1, §8.2 e §6.3; aqui ficam as regras de uso, os porquês e as armadilhas.

## Cadeias de segurança

- Todo `/api/**` exige `Authorization: Bearer <access token>`. Os únicos abertos são os de `SecurityConfiguration.PUBLIC_API_ENDPOINTS` (`src/main/kotlin/com/zeny/hotel/shared/web/SecurityConfiguration.kt:226`): login, refresh, `GET /meta/version` e `GET /files/{id}/content` (autorizado pelo token da URL assinada). Nesses, o cabeçalho `Authorization` é ignorado, para um token vencido enviado por hábito não transformar o refresh em `401`.
- Endpoint público novo exige três mudanças juntas: a lista do `SecurityConfiguration`, a lista do `ApiSecurityTest` (`src/test/kotlin/com/zeny/hotel/shared/web/ApiSecurityTest.kt:325`) e `@SecurityRequirements` vazio na operação. O teste chama todo endpoint sem token e confere que só os públicos saem com `security: []` no contrato.
- Token com troca de senha pendente (claim `pwd_chg`) só alcança `POST /auth/password` e `POST /auth/logout`; o resto responde `403 PASSWORD_CHANGE_REQUIRED`.
- Não há usuário em memória, HTTP Basic nem formulário: o `UserDetailsServiceAutoConfiguration` está excluído em `src/main/resources/application.yaml:11`. Swagger UI e `/v3/api-docs` só fora de `prod`.
- Recusas da cadeia: `401 UNAUTHENTICATED` (com `WWW-Authenticate: Bearer`, sem dizer o motivo), `403 ACCESS_DENIED`, `403 PASSWORD_CHANGE_REQUIRED`.
- **HSTS é do proxy:** as duas cadeias desligam o HSTS do Spring Security (`SecurityConfiguration.kt:183`). Com `forward-headers-strategy: native`, o Spring emitiria um segundo `Strict-Transport-Security`, com `includeSubDomains`, ao lado do do Caddy (`docker/caddy/Caddyfile.prod`). Teste: `HstsOwnedByProxyTest`.
- O despacho `ASYNC` é liberado (`SecurityConfiguration.kt:108`): é o fim de uma resposta assíncrona (SSE) cuja requisição original já foi autorizada.

### Credenciais de serviço (realms)

- **Regra (decisão do usuário, 2026-11-11):** toda credencial de máquina (agente de impressão, webhook de provedor, channel manager) entra como um `ServiceCredentialRealm` do módulo dono, nunca como mais um caso na cadeia de usuário. Mecânica em `docs/ARCHITECTURE.md` §8.1.
- Realms hoje: `print-agent` e `payments-webhook`. O `ApiSecurityTest` (`ApiSecurityTest.kt:179`) fixa a lista e os controllers que cada prefixo cobre: realm ou controller novo de realm entra nesse mapa. A rota de realm **não** é pública (não vai para `PUBLIC_API_ENDPOINTS`); leva o esquema do realm no contrato.
- O `CurrentActor` não reconhece o `ServicePrincipal`: as escritas feitas por um realm são do ator sistema na trilha, e o caso de uso não pode chamar `Authorization` (não há usuário).
- Segredo de realm: gerado pelo servidor com prefixo próprio (`zpa_`, `zpw_`), guardado só como SHA-256, devolvido uma vez com `201` e `Cache-Control: no-store`, **sem `@Idempotent`** (a resposta guardada por 24 h teria o segredo em claro).
- O transporte por `Authorization: Bearer` é a hipótese frágil do padrão: antes de copiar para uma integração nova, confira o esquema de autenticação do terceiro. mTLS ou assinatura de corpo mexem na cadeia do `shared`.

## Autenticação: o que o código não diz sozinho

- As recusas de login, refresh e aprovação confirmam a transação (`noRollbackFor`, `src/main/kotlin/com/zeny/hotel/iam/application/Authentication.kt:80` e `:124`, `TokenRefreshService.kt:43`, `Approvals.kt:117`), para a falha contada e a revogação por reuso ficarem gravadas. Com o rollback em toda exceção (ARCHITECTURE §5, item 6), esses são os únicos pontos do `iam` que confirmam em erro.
- Dois bloqueios progressivos independentes (`application.yaml`, `zeny.iam.login.*` e `zeny.iam.approval.pin-*`): login a partir da 5ª falha seguida, PIN do aprovador a partir da 3ª; os dois começam em 1 min e dobram até 1 h. O bloqueio do PIN (`user_account.failed_pin_count`, `pin_locked_until`) não afeta o login, e o bloqueio vale mesmo com a senha certa.
- Toda revogação de sessão passa pela `SessionRevocations` (`src/main/kotlin/com/zeny/hotel/iam/application/SessionRevocations.kt:17`), que publica `DeviceSessionsRevoked`; o canal de tempo real fecha as conexões da sessão depois do commit. O `SessionRevocationEventsTest` (ArchUnit) barra outro caminho de revogação.
- Usuário desativado: as sessões caem na hora e as permissões somem na requisição seguinte, mas o access token já emitido continua autenticando até vencer (até 15 min), sem permissão nenhuma.
- Senha, PIN, refresh token e o próprio login não vão para log nem `toString` (veja `IamProperties.InitialAdmin.toString`).
- Códigos estáveis em `src/main/kotlin/com/zeny/hotel/iam/IamErrorCodes.kt`.

## Declarar permissões num módulo

- Na raiz do pacote: `object XPermissions : ModulePermissions` com `module = "x"`, as constantes `PermissionCode` e a lista de `PermissionDefinition(code, descrição pt-BR, escopos, sensitive, limits, templates)`. Publique como bean numa `@Configuration` de `application` (`@Bean fun xPermissions(): ModulePermissions = XPermissions`; o do `iam` está em `src/main/kotlin/com/zeny/hotel/iam/application/PermissionCatalogSynchronizer.kt:149`).
- **Formato do código** (`src/main/kotlin/com/zeny/hotel/shared/Permissions.kt:28`): o primeiro segmento é o módulo em minúsculas e dígitos; os seguintes começam por minúscula e aceitam camelCase, **sem hífen** (`payments.heldIntents.resolve`). É diferente do código de ação do `@Audited` e da `SensitiveAction`, que é kebab-case (`payments.held-intent.confirm`).
- `templates` sugere a concessão aos modelos da SPEC §3.1; `RoleTemplate.ADMINISTRATOR` não pode constar (`Permissions.kt:193`): o Administrador recebe todas sozinho, no escopo mais amplo e sem teto. Permissão só do Administrador (configuração de integração, como `fnrh.settings.manage` e `payments.settings.manage`) fica sem template.
- Limites: `LimitDefinition(key, unit, descrição)` com `MONEY` (2 casas), `PERCENT` (0 a 100, 4 casas) ou `QUANTITY`. Concessão sem valor para a chave vale `LimitValue.NONE`, teto zero.
- O boot falha com código fora do módulo, código repetido ou módulo repetido.
- **Código publicado não muda.** Renomear é remover um e criar outro: o antigo fica obsoleto em `iam.permission` (`obsolete_at`, nunca apagado), deixa de conceder acesso e volta a valer se o código voltar.
- Mudar só a descrição troca a versão das autorizações, mas não derruba sessões nem muda concessões.
- **Permissão nova e roles já editadas:** os modelos só ganham concessões novas enquanto `customized` for falso; qualquer edição do administrador o liga (H5). Em produção, uma permissão nova sugerida ao Gerente não chega a um modelo Gerente já editado: quem o editou concede à mão (descreva o passo em `docs/operacao/implantacao.md`, como foi feito com `guests.purge.simulate`).
- O `AuthorizationTest` (`src/test/kotlin/com/zeny/hotel/iam/AuthorizationTest.kt:183`) confere a lista **exata** do modelo Gerente: toda permissão sugerida a ele entra ali.

## Checar permissão num caso de uso

- Na camada `application`, dentro da transação: injete `Authorization` (porta do `shared`, `src/main/kotlin/com/zeny/hotel/shared/Authorization.kt:71`), nunca o `iam`. As permissões nunca vão ao JWT nem viram autoridades do Spring Security.
- `require(p)` devolve a `GrantedPermission` (escopo e limites); `require(p, recurso)` num comando sobre um registro (agregado implementa `OwnedResource` ou usa `OwnedResource.of(atribuídoA, criadoPor)`); `grantOrNull(p)` decide sem recusar; `scopeFilter(p)` para consultas; `limit(p, chave)` devolve o `LimitValue`, e quem valida o valor é o domínio.
- **Filtro `OWN` na SQL, antes de paginar:** `val owner = authorization.scopeFilter(P).ownerId` e `WHERE CAST(:owner AS uuid) IS NULL OR assignee_id = CAST(:owner AS uuid) OR created_by = CAST(:owner AS uuid)`. Nunca filtre a lista depois de paginar.
- Sem a permissão, a consulta é recusada (`403`), não esvaziada. Ler por id um registro fora do escopo pode dar `404` (não revela que existe); um comando sobre ele dá `403 RESOURCE_OUT_OF_SCOPE`.
- **Mesmo `403` para alheio e inexistente** num comando com `OWN`: quando o registro não existe, chame `authorization.require(P, OwnedResource.of(emptyList()))`, que recusa como alheio (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingTaskExecution.kt:303`, `src/main/kotlin/com/zeny/hotel/maintenance/application/WorkOrdersService.kt:610`). Ressalva aceita: se outra transação segura a linha além do `lock_timeout`, o `403` vira `409 CONCURRENT_UPDATE`.
- **Ordem das recusas:** `400` de forma (Jackson e Bean Validation, antes do caso de uso) → `428` sem `If-Match` → `403` → `404`, `409`, `412`, `422` e os `400 …_UNKNOWN_…` de referência. A autorização vem antes de qualquer checagem que revele estado (existência de um registro, de um tipo, de uma referência).
- As próprias sessões, a troca da própria senha e `GET /auth/me` não exigem permissão.
- Corpo de resposta que depende da permissão: `grantOrNull` depois do `require` da escrita, na mesma transação, e sem a permissão não se monta (nem decifra) o objeto completo. Contrato em `docs/ARCHITECTURE.md` §7, "Resposta que varia com a permissão".
- Listener, job e realm não têm usuário: `Authorization` responde `401`. Eles agem como ator sistema e não checam permissão; quem recebe um alerta é decidido por uma permissão (`NotificationsApi`), não pelo ator.

## Permissões efetivas, cache e travas

- Regras da união e da invalidação por `iam.authorization_version` em `docs/ARCHITECTURE.md` §8.2. Os triggers trocam a versão também em SQL manual nessas tabelas.
- Toda escrita de autorização da aplicação começa por `AuthorizationLock.acquire()` (`SELECT … FOR UPDATE` da linha da versão, `src/main/kotlin/com/zeny/hotel/iam/infrastructure/AuthorizationPersistence.kt:73`): as travas saem sempre na mesma ordem (sem deadlock) e as regras de delegação veem o que a transação anterior gravou. Reset de senha e de PIN também a tomam, para uma edição de role simultânea não ampliar o alvo entre a conferência e a gravação.

## Usuários e roles

- Nada é apagado: não há `DELETE` em `/api/**`, e o `UserManagementTest` (`src/test/kotlin/com/zeny/hotel/iam/UserManagementTest.kt:349`) barra qualquer mapeamento `DELETE` ou sem método declarado em toda a API. Item que "sai" é desativado (e, se tiver dado sensível, o apaga mantendo a linha).
- `If-Match` só nos `PUT`; as ações (`deactivate`, `reactivate`, `reset-password`…) são idempotentes.
- Delegação (RF-ACS-09) e "só administrador gere administrador": regras em §8.2, implementadas em `src/main/kotlin/com/zeny/hotel/iam/application/DelegationRules.kt:115` (`requireResultingUnionsHeld`, com `RolesChange` antes e depois) e `src/main/kotlin/com/zeny/hotel/iam/domain/EffectivePermissions.kt:35` (`covers`). A união é calculada como se o usuário estivesse ativo e só com as roles ativas: reativar uma role é ampliação.
- Unicidade (login, nome de role) fica no banco: o adaptador grava com `saveAndFlush`, reconhece a violação pelo nome da restrição (`23505` e `serverErrorMessage.constraint`, procurado na cadeia de causas; `UniqueConstraints` em `src/main/kotlin/com/zeny/hotel/iam/infrastructure/ManagementPersistence.kt:31`) e devolve `false`, que o caso de uso transforma em `409`. Por isso o driver `postgresql` é `implementation`. Nenhum `DataIntegrityViolationException` vira `500`.

## Aprovação de superior (step-up)

- **Marcar uma ação como sensível:** declare a permissão com `sensitive = true` e, no caso de uso de escrita (`@Audited` + `@Transactional`), troque `require` por `authorization.requireOrApproval(SensitiveAction(action, permissão, resourceRef, resource?, limit?), approvalToken)` (`src/main/kotlin/com/zeny/hotel/shared/Authorization.kt:116`).
  - `action` é o código do `@Audited` do caso de uso; `resourceRef` é `<tipo>:<id>` (numa criação, a chave natural: `iam.user:new:<login>`), sem dado pessoal, porque vai ao cliente no problema; `resource` aplica o `OWN` ao solicitante e ao aprovador; `limit = LimitAmount(chave, valor)` precisa de chave declarada na permissão.
  - O controller recebe `@RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?` e repassa; o contrato ganha sozinho o parâmetro `ApprovalToken` e a resposta `403` (`OpenApiConfiguration`).
- Com a permissão (escopo e limite cobrindo o valor), passa e ignora o token, que continua valendo. Permissão não sensível recusa como sempre (`403` ou `422 LIMIT_EXCEEDED`). Sensível sem token: `403 APPROVAL_REQUIRED` com `action`, `permission`, `resourceRef` e `limit` no problema, que o cliente copia para `POST /auth/approvals`.
- **Emissão** (`src/main/kotlin/com/zeny/hotel/iam/application/Approvals.kt:118`), nesta ordem: permissão vigente, sensível e com o limite declarado (`422 APPROVAL_NOT_APPLICABLE`); aprovador existe; aprovador ≠ solicitante; aprovador não bloqueado (antes de conferir o PIN); PIN certo (`APPROVAL_CREDENTIALS_INVALID`, sem dizer se foi o login ou o PIN); aprovador ativo com permissão e limite (`APPROVER_NOT_ALLOWED`). O `OWN` do aprovador só é conferido no uso, quando o registro é conhecido.
- **Token:** 256 bits, só o SHA-256 no banco, **uma vez**, **2 min** fixos (`src/main/kotlin/com/zeny/hotel/iam/domain/Approval.kt:128`; o banco recusa validade maior), vinculado ao solicitante **na mesma sessão de dispositivo**, à ação, permissão, `resourceRef` e valor do limite (comparado pelo número). O uso único é a chave primária de `iam.approval_use` com `ON CONFLICT DO NOTHING` (`src/main/kotlin/com/zeny/hotel/iam/infrastructure/ApprovalPersistence.kt:88`): duas requisições simultâneas executam a ação uma vez. Se a transação do caso de uso desfizer, o uso desfaz junto e o token volta a valer até vencer.
- A aprovação só supre a permissão que falta: delegação e "só administrador gere administrador" continuam conferidas contra o solicitante.
- **Ação com efeito externo ou leitura de prova:** recuse cedo, antes de consultar o provedor, e consuma o token no fim, depois das recusas de regra. Padrão em `src/main/kotlin/com/zeny/hotel/payments/application/HeldIntentResolutions.kt:613`: sem token e sem `grantOrNull` da permissão sensível, `ApprovalRequiredException` já na entrada; `requireOrApproval` por último.
- Com `@Idempotent`, o `403 APPROVAL_REQUIRED` fica guardado como qualquer resposta: a repetição com `X-Approval-Token` usa outra `Idempotency-Key`.
- Trilha: a emissão é `iam.approval.grant` (com solicitante, sessão, aprovador, motivo, vínculo e validade; nunca o token nem o PIN), inclusive a recusa por PIN errado (`REJECTED`, com `failedApprovalAttempts`). No uso, as entradas do método `@Audited` em que a porta é chamada levam o `approval_id` e o solicitante como autor, e a `iam.approval` ganha uma entrada com o uso. `iam.approval` e `iam.approval_use` são *append-only* para o papel da aplicação.

## Testes

- `asUser(userId, sessionId)` (`src/test/kotlin/com/zeny/hotel/testsupport/TestAuth.kt:79`) emite um access token com id, e as permissões vêm do banco: o usuário precisa existir. Sem `sessionId` fixo, cada chamada sorteia uma sessão nova, e um token de aprovação (vinculado à sessão) falha com `APPROVAL_TOKEN_MISMATCH`. `@WithMockUser` só passa pela cadeia; não serve para código que usa o ator corrente ou a idempotência.
- `IamTestSupport` cria roles e concessões (`createRole(TestGrant(...))`, `createUserWith`, `assignRole`, `revokeGrant`, `deactivateRole`, `setPin`) e chama a API (`call(…, approvalToken = …)`, `asAdmin()`, `problem`).
- Contexto com permissões só de teste chama `PermissionCatalogSynchronizer.synchronize()` no `@BeforeEach`: o banco é compartilhado, e outro contexto que suba depois as marca obsoletas.
- Exemplos só de teste: `src/test/kotlin/authzexample/` (declaração, filtro `OWN`, posse, limite) e `src/test/kotlin/approvalexample/` (ação sensível com e sem limite).

## Pontos em aberto

- O `IdempotencyFilter` guarda por 24 h um SHA-256 **sem chave** do corpo (`src/main/kotlin/com/zeny/hotel/shared/web/IdempotencyFilter.kt:311`), calculado antes da recusa de PAN; o PCI-DSS pede hash com chave para PAN. Decisão pendente do usuário.
