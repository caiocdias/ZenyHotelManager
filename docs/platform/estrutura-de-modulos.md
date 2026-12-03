# Estrutura de módulos

Como um módulo do servidor é montado, como declara as dependências e quais testes guardam os limites. O código fica em `src/main/kotlin/com/zeny/hotel/<módulo>/`; os testes de arquitetura, em `src/test/kotlin/com/zeny/hotel/ModularityTest.kt` e `src/test/kotlin/com/zeny/hotel/architecture/`. O mapa de módulos, a regra por camadas e a árvore do projeto estão em `docs/ARCHITECTURE.md` §3 e §4; o fluxo de uma requisição, em §5.

## Anatomia de um módulo

```
com/zeny/hotel/<módulo>/
├── <Módulo>Module.kt               # @PackageInfo + @ApplicationModule(allowedDependencies = [...])
├── <Módulo>Api.kt, <Módulo>Events.kt, ...   # raiz = API pública: interfaces, DTOs, ids, eventos, portas
├── domain/          # agregados e regras; sem Spring; de JPA só anotações (e os enums delas)
├── application/     # casos de uso, transação, autorização, @Audited
├── infrastructure/  # JPA, JdbcClient, adaptadores de provedor, jobs, beans de configuração
└── web/             # controllers e DTOs de API; fala só com application (e com a raiz)
```

- **Tudo o que fica na raiz do pacote é API pública**: outro módulo pode importar. Não ponha na raiz um tipo que só o próprio módulo deve ver; ponha-o num subpacote. O que é da raiz entra nos contratos que o `ModularityTest` confere (`publicApis`).
- **Ids tipados, eventos, códigos de erro, códigos de permissão e portas invertidas** que outros módulos usam ficam na raiz (ex.: `src/main/kotlin/com/zeny/hotel/billing/BillingDocuments.kt:12`, `FolioOwnerDescriber`; `src/main/kotlin/com/zeny/hotel/frontdesk/RegistrationCardLabels.kt:8`).
- **`domain` sem Spring e sem a API JPA/Hibernate**: só anotações (`@Entity`, `@Column`…) e os enums que elas recebem. Repositório, `EntityManager`, `JdbcClient` e consultas ficam em `infrastructure`, atrás de uma porta definida em `application`.
- **`web` nunca importa `domain` nem `infrastructure`**: o controller converte o DTO em comando de `application` e traduz o resultado. Se o controller "precisa" de um tipo de domínio, crie o DTO ou o resultado em `application`.
- **`shared` não tem `domain`**: é o kernel (`docs/modules/shared.md`), com API na raiz e implementação em `application/`, `infrastructure/` e `web/`.
- Os plugins `kotlin-spring`, `kotlin-jpa` e `allopen` estão ligados (`build.gradle.kts:65`): `@Entity`, `@MappedSuperclass` e `@Embeddable` ficam abertas e com construtor sem argumentos. Não escreva `open` nem construtor vazio à mão.

## Declaração do módulo

- Cada módulo tem um `<Módulo>Module.kt` com `@PackageInfo` e `@ApplicationModule(displayName = ..., allowedDependencies = [...])`, o equivalente Kotlin do `package-info.java` (modelo: `src/main/kotlin/com/zeny/hotel/shared/SharedModule.kt:28`).
- `allowedDependencies` é a lista **exata** de módulos usados; o `ApplicationModules.verify()` barra qualquer outro. A tabela de `docs/ARCHITECTURE.md` §3.1 é o que a arquitetura permite; o `allowedDependencies` é o que o código usa (pode ser subconjunto).
- `shared` é declarado módulo compartilhado em `@Modulithic(sharedModules = ["shared"])` (`src/main/kotlin/com/zeny/hotel/ZenyHotelApplication.kt:13`) e tem `allowedDependencies = []`: nunca dependa de um módulo de negócio a partir do `shared`. Todo módulo o enxerga sem declará-lo, mas a convenção é listá-lo no `allowedDependencies` mesmo assim.

## Dependências entre módulos

A regra (camadas, ordem interna da Hospedagem, exceções registradas) está em `docs/ARCHITECTURE.md` §3.1 e §3.2. O que costuma dar errado:

- **Dependência nova que segue a regra por camadas**: acrescente-a na mesma mudança ao `allowedDependencies`, ao teste do módulo no `ModularityTest` (conjunto `allowed` e, se houver, `publicApis`), à linha do módulo na tabela da §3.1 e ao KDoc do `<Módulo>Module.kt`. Sem os quatro, o build falha ou a documentação mente.
- **Dependência de mesma camada fora da ordem interna, ou para cima**: não crie. Inverta com evento (o de cima publica) ou com porta (o de baixo define a interface na raiz, o de cima implementa). Exemplos vivos: `FolioOwnerDescriber` (definida no `billing`, implementada pelo `reservations`) e `RegistrationCardLabels` (definida no `frontdesk`, implementada pelo `fnrh`).
- **Aresta restrita a uma parte da API**: quando a §3.1 diz "só a `XApi`" ou "só a porta Y", o `ModularityTest` prende isso por tipo (ex.: o teste `fnrh uses only the registration card labels port from frontdesk`). Ampliar o alcance exige decisão.
- `notifications` e `printing` nunca escutam eventos de módulos de negócio: quem gera o aviso ou é dono do documento chama esses módulos.
- `iam` só é importado por `staff` e `notifications`, e só pela raiz (`IamApi`). Os demais referenciam usuários por `UserId` do kernel e pegam o ator corrente pela porta `CurrentActor` (`docs/modules/shared.md`).
- `reporting` não importa classe de nenhum módulo além de `shared` e das raízes de `hotel`, `printing` e `files`; lê os outros só pelas views `report_*` (`docs/platform/persistencia.md`). Uma regra ArchUnit própria prende isso (`src/test/kotlin/com/zeny/hotel/architecture/LayerArchitectureTest.kt:56`).
- **Integrações de saída**: cada módulo integrador (`fnrh`, `payments`) tem a sua porta, o seu adaptador por provedor, a sua tabela de log de chamadas e a sua configuração. Não existe infraestrutura de integração no `shared`: a extração só se discute na terceira integração (regra de três). O `payments` não ecoa texto do provedor no log nem na exceção, nem saneado; siga o `payments`, não o `fnrh`, num módulo novo.

## Testes de arquitetura

| Teste | O que prende |
|---|---|
| `ModularityTest` | `ApplicationModules.verify()` (sem ciclo, sem acesso a interno de outro módulo) e, por módulo, o conjunto **exato** de dependências, igual ao `allowedDependencies` e, quando há alcance restrito, só às raízes ou a tipos específicos. Gera a documentação em `build/spring-modulith-docs/`. |
| `LayerArchitectureTest` | Aplica as regras de `src/test/kotlin/com/zeny/hotel/architecture/LayerRules.kt` ao código de produção, mais a regra própria do `reporting`. |
| `LayerRulesTest` | Prova que cada regra de `LayerRules` falha diante de uma violação, com as classes de exemplo de `src/test/kotlin/archfixtures/` (uma pasta por violação: `domainspring`, `webdomain`, `crossmodule`, `unaudited`, `offlinehandlers`…). |
| `CardNumberGuardArchitectureTest` | Todo texto de corpo de request de `billing.web`, `payments.web` e dos tipos listados de `frontdesk.web` e `reservations.web` leva `@NoCardNumber` e `@Valid` em cascata (`docs/platform/api.md`). |
| `ListCascadeValidationTest` | Nenhum DTO usa `@field:Valid` num `List`; o item inválido de `List<@Valid T>` é recusado com o caminho. |
| `ReportingWebAuthorizationTest` | Nada em `reporting.web` chama os `loadWithoutAuthorization` (reservados ao arquivo do fechamento). |
| `MigrationConventionTest`, `DatabaseRolesTest` | Convenções de migração e privilégios do banco (`docs/platform/persistencia.md`). |

Regras de `LayerRules` (`src/test/kotlin/com/zeny/hotel/architecture/LayerRules.kt`):

- `domainMustNotDependOnSpring`, `domainMayUseOnlyPersistenceAnnotations`, `domainMustNotDependOnOuterLayers`: `domain` sem Spring, sem API JPA/Hibernate além de anotações e enums, sem `application`/`infrastructure`/`web`.
- `webTalksOnlyToApplication`: `web` sem `domain` e `infrastructure`.
- `modulesUseOnlyPublicApiOfOtherModules` (`LayerRules.kt:89`): nenhum módulo usa `domain`/`application`/`infrastructure`/`web` de outro.
- `writeUseCasesAreAudited` (`LayerRules.kt:97`): todo método público `@Transactional` sem `readOnly` (no método ou na classe; Spring ou `jakarta.transaction`) de `application` leva `@Audited`. Uma classe `@Transactional` sem `readOnly` torna **todo** método público dela escrita: marque `readOnly = true` nos de leitura ou anote cada um.
- `offlineCommandHandlersAreAudited`: todo `handle` de um `OfflineCommandHandler` é `@Audited` e `@Transactional` sem `readOnly`, em qualquer pacote.

Ao mudar uma regra, mantenha ou acrescente em `archfixtures/` o exemplo que a viola e o caso no `LayerRulesTest`.

## Criar um módulo novo

1. Confirme na `docs/ARCHITECTURE.md` §3.1 o nome do pacote (minúsculo, sem hífen), a camada e as dependências permitidas. O nome do pacote é também o nome do schema e da pasta de migrações.
2. Crie `src/main/kotlin/com/zeny/hotel/<módulo>/<Módulo>Module.kt` com `@PackageInfo`, `@ApplicationModule(displayName = "...", allowedDependencies = ["shared", ...])` e o KDoc das arestas e do porquê de cada alcance restrito.
3. Crie os subpacotes que o módulo precisar (`domain`, `application`, `infrastructure`, `web`) e a API pública na raiz (`<Módulo>Api.kt` com interface e DTOs; eventos; ids tipados; `<Módulo>Permissions` se tiver permissões; códigos de erro).
4. Acrescente ao `ModularityTest` um teste que prenda o conjunto exato de dependências e o `allowedDependencies` (modelo: o teste do `endofday` ou do `payments`, com `publicApis`).
5. Persistência: siga o passo a passo de `docs/platform/persistencia.md` (pasta de migração, grants, `AppendOnlyTables`, views `report_*`).
6. API: controllers em `web/` pelas convenções de `docs/platform/api.md`; rode `./gradlew updateOpenApi` e versione `api/openapi.yaml`.
7. Atualize a linha do módulo na tabela da §3.1 se o conjunto real divergir do previsto.

## Divergências conhecidas entre a §3.1 e o código

A tabela da §3.1 é superconjunto do `allowedDependencies` em alguns módulos (aresta prevista e ainda não usada). Hoje:

- `fnrh`: a tabela lista `hotel`; `src/main/kotlin/com/zeny/hotel/fnrh/FnrhModule.kt` não declara.
- `billing`: a tabela lista `fiscal`, que ainda não existe; o código tem `printing`, que a tabela também lista.
- `frontdesk`: a tabela lista `payments` e `fiscal`; `src/main/kotlin/com/zeny/hotel/frontdesk/FrontdeskModule.kt` não declara nenhum dos dois.

Os módulos `fiscal`, `distribution`, `inventory`, `linen`, `pos` e `events` da tabela ainda não têm pacote. Antes de usar uma aresta prevista, confira o `allowedDependencies` e o `ModularityTest`; não presuma que ela existe porque está na tabela.
