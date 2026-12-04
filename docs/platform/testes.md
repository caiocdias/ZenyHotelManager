# Testes

Como os testes de integração sobem, o que o banco e os jobs compartilhados exigem de cada teste e as armadilhas que já derrubaram o build. Apoio comum em `src/test/kotlin/com/zeny/hotel/testsupport/`; testes de arquitetura em `src/test/kotlin/com/zeny/hotel/architecture/` e `ModularityTest.kt`. Níveis e ferramentas: `docs/ARCHITECTURE.md` §17.

## Rodar

- Tudo: `./gradlew test` (ou `build`, que soma lint, contrato e cobertura). Uma classe: `./gradlew test --tests 'com.zeny.hotel.ModularityTest'`. Um método com nome entre crases: `--tests 'com.zeny.hotel.iam.AuthorizationTest.<começo do nome>*'` (curinga no fim, para não brigar com espaços e caracteres especiais).
- Docker precisa estar no ar (Testcontainers). Com DNS lento no WSL, rode com `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" ./gradlew --no-daemon …` (detalhes em `docs/platform/ambiente-e-build.md`).
- A JVM dos testes roda em `America/Sao_Paulo` de propósito (`build.gradle.kts:209`), para pegar código que dependa do fuso da JVM; heap de 3 GB (`:206`); cache de no máximo 16 contextos Spring (`src/test/resources/spring.properties`; o menos usado é fechado).
- O teste com a tag `openapi-contract` (`src/test/kotlin/com/zeny/hotel/shared/web/OpenApiContractExport.kt:43`) não roda no `test`: só em `generateOpenApi`/`checkOpenApi` (`build.gradle.kts:220-238`).
- Cobertura: o plugin Kover está aplicado, mas **não há regra de cobertura mínima** (nenhum bloco `kover {}` no `build.gradle.kts`): o `koverVerify` não barra nada. Relatório: `./gradlew koverHtmlReport`.

## `@IntegrationTest` e o contexto

- `src/test/kotlin/com/zeny/hotel/testsupport/IntegrationTest.kt:29-55`: contexto web completo (servlet simulado, `MockMvc` com a cadeia do Spring Security), profile `local`, métricas ligadas como em produção (`@AutoConfigureMetrics`, o `/actuator/prometheus` responde), migrações de teste (`db/testmigration`, schema `test_support`), jobs adiados e quatro inicializadores:
  - `PostgresInitializer`: datasource no papel da aplicação, Flyway no dono, `zeny.flyway.mode=migrate` em qualquer profile;
  - `TestEncryptionKeysInitializer`: chave ativa e uma anterior, sorteadas por JVM;
  - `TestAuthInitializer`: duas chaves JWT (ativa e anterior), o `TestAdmin` com senha sorteada e Argon2id barato (só nos testes);
  - `TestStorageInitializer`: o `MinioContainer`, preparado pelo mesmo `docker/storage/init-storage.sh` do compose, com o usuário de serviço.
- Toda configuração extra (`@Import`, `@MockitoBean`, propriedade) cria **outro contexto** (~80 MB, com pool do Hikari e cliente S3 próprios). Prefira reaproveitar as combinações existentes: `@Import(MutableClockConfiguration::class)`, `@Import(IamTestConfiguration::class)` (`IamTestSupport`: criar usuário, login, refresh), `@Import(TransactionAndLockProbesConfiguration::class)`. Para provar que uma leitura não consulta por linha, `QueryCountConfiguration` (`src/test/kotlin/com/zeny/hotel/testsupport/QueryCount.kt`) conta os comandos JDBC da thread dentro de `QueryCount.count { }`; ele embrulha o `DataSource`, então fica num contexto próprio (hoje só o de `FolioListsQueryCountTest`): acrescente testes de contagem a esse contexto em vez de criar outro.
- Contexto montado à mão (`SpringApplicationBuilder`) precisa dos mesmos inicializadores e das propriedades de adiamento; no profile `prod` (sem padrão para o armazenamento) o `TestStorageInitializer` é obrigatório.
- Contexto com profile `prod` na mesma JVM reconfigura o logback **da JVM inteira** (ECS, `root: INFO`) até o próximo contexto, e grava `CONSOLE_LOG_STRUCTURED_FORMAT`: uma asserção negativa sobre linha DEBUG pode passar à toa conforme a ordem. Modelo de isolamento: `withoutSpringLogging` em `persistence/FlywayModeTest.kt:173-200`.

## Banco nos testes

- `PostgresContainer` (`src/test/kotlin/com/zeny/hotel/testsupport/PostgresContainer.kt:26`): um `postgres:18` puro por JVM (não a imagem `zeny-postgres`), com `max_connections=400` (cada contexto em cache guarda o seu pool) e `fsync=off`. O papel `zeny_app` é criado pelo `docker/postgres/initdb/10-create-app-role.sh` com senha sorteada; o dono dos schemas é o usuário padrão do Testcontainers, **que é superusuário** (diferente da produção). Os testes rodam sem DDL e sem `UPDATE`/`DELETE` nas tabelas append-only; o que precisa do dono (desligar trigger, ler o histórico do Flyway, `DROP INDEX`) usa `flyway.configuration.dataSource`.
- `SchemaOwnerPostgresContainer` (mesmo arquivo, `:73`): segundo container com os **três** papéis da produção (dono não superusuário), só para `MigrationMain` e modo do Flyway; `freshDatabase()` dá um banco limpo por teste.
- Banco isolado do fechamento: `@EndOfDayIntegrationTest` (`src/test/kotlin/com/zeny/hotel/testsupport/EndOfDayIntegrationTest.kt:28-57`) liga ao banco `zeny_endofday` no mesmo container, criado uma vez por JVM com as permissões por banco do `10-create-app-role.sh`. A única diferença de propriedades permitida em relação ao `@IntegrationTest` é `zeny.endofday.trigger.wait=PT1S` (`EndOfDayIsolationTest` confere).

## Regras do banco compartilhado

O banco dos `@IntegrationTest` acumula o que todos os testes deixaram, em qualquer ordem. Por isso:

- **Afirme só sobre os próprios dados**: filtre por id, UH, setor, reserva ou referência criados no teste. Nunca conte de forma global `audit.audit_entry`, tarefas, notificações, recados, pendências nem o resultado de uma geração "para o hotel inteiro". Sobram no banco, de propósito ou não: recados com setor inexistente (`TraceStoreTest`), pedidos `UNALLOCATED`, uma linha `-infinity` permanente numa UH que um trigger impede de limpar.
- **Nunca avance a data operacional** nem publique `BusinessDateAdvanced` no banco compartilhado, e **nunca execute o fechamento** ali: os contextos compartilhados registram as etapas reais, inertes só pelo `initial-delay PT24H` do gatilho (um `POST /api/v1/end-of-day/runs` recusado por 403 é permitido). Para "data passada", recue as datas da própria reserva; para avanço real, use `@EndOfDayIntegrationTest`.
- A data operacional só avança e outros testes a avançam: não compare datas exibidas com `currentBusinessDate()` lido depois; use o valor gravado (ex.: `checked_in_at` no fuso do hotel) ou as datas da própria reserva. Tarefas de teste nascem na data operacional corrente.
- **Devolva no `finally`** o que mudou de global, conferindo o `.ok()` da restauração: perfil do hotel, política de early/late, configuração da FNRH, rótulos em `fnrh.domain_value`, configurações operacionais, `MutableClock`.
- O `InitialAdminTest` troca a senha do `TestAdmin`: teste que faz login real cria o próprio administrador (`IamTestSupport`).
- Para provar algo com a descrição de uma permissão trocada, rode `PermissionCatalogSynchronizer.synchronize(...)` com a **lista inteira** de `ModulePermissions` do contexto e o `synchronize()` real num `finally` (passar um módulo só tornaria obsoletas as permissões de todos os outros). Precedente: `src/test/kotlin/com/zeny/hotel/iam/AuthorizationTest.kt`.
- Governança: modelos gerais HOUSEKEEPING não são duráveis (o `start` pega qualquer um ativo): use `HousekeepingExecutionTestSupport.neutralizeGeneralHousekeepingTemplates()`. Nunca altere os seis tipos de limpeza da carga; faxinas programadas criadas pelo teste ficam inativas.
- Planos de distribuição existentes: faça `GET` e mande `If-Match`; restrinja camareiras por `employeeIds` do teste; criar plano numa data sem plano só no banco isolado.

## Jobs agendados

- Nenhum job pode rodar sozinho no meio da suíte: um job solto age sobre os dados de outros testes (ou com o relógio adiantado de um contexto) e gasta respostas do WireMock compartilhado. O teste chama o job ou o serviço diretamente.
- **Todo job novo ganha adiamento**, de um destes dois jeitos:
  - entrada em `src/test/resources/config/application.yaml` (vale para todos os contextos de teste, inclusive os montados à mão; é onde estão o gatilho do fechamento e os jobs do `payments`) — o caminho preferido;
  - ou uma constante `*_DEFERRED` em `src/test/kotlin/com/zeny/hotel/testsupport/IntegrationTest.kt` acrescentada a **todos** os contextos com banco compartilhado (hoje 13 arquivos: `git grep -l LOST_FOUND_EXPIRY_DEFERRED src/test`).
- Esquecer isso já fez um job correr no meio da suíte e deixou o gate vermelho.

## Relógio e fuso

- `MutableClock` (`src/test/kotlin/com/zeny/hotel/testsupport/MutableClock.kt:13`), sempre UTC, `@Primary` pelo `MutableClockConfiguration`. Quem adianta devolve: `MutableClock.ahead(by) { … }` (`src/test/kotlin/com/zeny/hotel/payments/CardAuthorizationTestSupport.kt:15`) ou `finally`.
- Teste de prazo parte de `ClockProvider.now()`, nunca de hora fixa.
- Contexto com relógio adiantado em cache continua vivo para os testes seguintes da mesma combinação.

## Integrações externas

- `FnrhTestServer` (`src/test/kotlin/com/zeny/hotel/testsupport/FnrhTestServer.kt:30`): **um WireMock por JVM** para todos os contextos. Cada teste chama `reset()` no início e no fim, filtra as requisições pelos próprios ids ou pelo código da própria reserva e só envia as submissões dela (`sendDueFor`). `FnrhTestConfiguration` aponta as URLs de homologação e produção para ele. Os provedores de pagamento seguem o mesmo modelo.
- Para esperar o WireMock, espere a requisição chegar; não use `sleep`.
- Testes com host `.invalid` dependem do resolvedor: prazo curto falha com DNS lento. Ao mexer neles, mantenha a asserção e use prazo folgado (o `FakePspGatewayEdgeTest` usa 30 s).
- `InventoryListenersQuiescence` espera os ouvintes do inventário e da FNRH antes de ler `/api/v1/sync/changes`; ao criar ouvinte que altere fontes offline, inclua-o.
- `TefSwitchTestSupport` (`src/test/kotlin/com/zeny/hotel/payments/TefSwitchTestSupport.kt`) troca `zeny.payments.tef.enabled` por reflexão num campo `final` do contexto compartilhado: frágil (JEP 500, leitura assíncrona). Não copie o padrão; o caminho certo é um interruptor de teste ou contexto próprio.

## Concorrência e travas

- Ordem forçada por `pg_blocking_pids` (espera provada numa trava de fato não concedida) ou latch/barreira; nunca `sleep` cego. Um teste "corrida" sem ordem forçada é só fumaça: prove as duas ordens.
- Laço potencialmente infinito: `@Timeout(threadMode = SEPARATE_THREAD)` (o timeout na thread do teste não interrompe um laço que não responde).
- Sondas: `CheckInRendezvousProbe` (`@Aspect` que sincroniza check-in, check-out e troca de UH), `TransactionAndLockProbes.kt` (`TransactionProbe`, `FailingLockProvider` que falha só o nome armado: **quem arma desarma no `finally`**), sondas do fechamento em `endofday/` (`BillingPostProbe`, `RoomsMarkProbe`, `PrintingRenderProbe`).
- Testes de `EXPLAIN`: use `src/test/kotlin/com/zeny/hotel/reservations/ReservationPlanAssertions.kt` (conta só as linhas do próprio nó). A guarda dos índices parciais do `ReservationSearchApiTest` roda numa conexão do dono, com `SET LOCAL lock_timeout = '2s'`, e termina sempre em `ROLLBACK`; não reaproveite o `explain()` da conexão da aplicação dentro dela (esperaria a própria trava).

## Fechamento do dia nos testes

- Todo teste em `@EndOfDayIntegrationTest` termina com a data corrente sem execução ou `COMPLETED` (`EndOfDayTestRuns.settle(context)` no `finally`), devolve relógio e configuração do hotel e afirma só sobre os próprios dados (o banco isolado tem execuções `RUNNING`/`FAILED` em datas a +50 anos e antigas).
- Formas de contexto: etapas falsas (`EndOfDayTestConfiguration`, com as reais excluídas por `EndOfDayProductionStepsExcluded`); etapas reais (`EndOfDayRealStepsTestConfiguration`); sem etapas (`EndOfDayNoStepsProductionTest`); persistência pura.
- Fechamento real renderiza o PDF e levanta as pendências que outros testes deixaram (contas com saldo, turnos abertos, FNRH `PENDING`): filtre por `step_name` ou pelas próprias referências (`step_name <> …` descarta nulos).
- Limpeza do teste de marco (`MilestoneM6EndToEndTest`): cada passo num `runCatching` próprio, para a falha de um não impedir os outros.

## Logs nos testes

- Prova "o log não contém dado sensível" com valor curto usa `messagesOf(log)` (`src/test/kotlin/com/zeny/hotel/testsupport/LogMessages.kt:25`): o PID da JVM e os milissegundos do prefixo contêm números curtos e variam por execução. Na linha ECS, só saem `@timestamp`, `process`, `ecs`, `service` e `log.level`; todo o resto fica visível às asserções.
- `CapturedOutput` precisa vir depois do `LoggingApplicationListener` (modelo: `src/test/kotlin/com/zeny/hotel/shared/CardNumberLogMaskingTest.kt`).

## Listas exatas que um teste novo precisa atualizar

- Tipos de aviso: `notifications/NotificationsApiTest` e `housekeeping/HousekeepingTaskConflictTest`.
- Permissões: `housekeeping/HousekeepingPermissionsTest` e `iam/AuthorizationTest` (inclui a lista exata do Gerente).
- Operações da FNRH: `fnrh/FnrhReportViewsAttackTest`, `fnrh/domain/FnrhSubmissionTest`, `fnrh/FnrhFailureAlertAttackTest`.
- Chaves `card*` no contrato (PCI): `src/test/kotlin/com/zeny/hotel/billing/PaymentsApiTest.kt:711`. Schema novo com chave começando por `card` entra ali; a verificação de uma fatia que não roda o `billing` não pega.
- Asserção sobre texto do `api/openapi.yaml` decodifica o escalar YAML com `yamlScalarText` (`src/test/kotlin/com/zeny/hotel/guests/GuestGenderDescriptionApiTest.kt`): uma normalização ingênua come espaços e deixa a asserção negativa passar à toa.

## Arquitetura

- `ModularityTest`: `ApplicationModules.verify()` e um teste por módulo com as dependências permitidas (ao criar uma aresta, o teste do módulo muda junto com a ARCHITECTURE §3); gera `build/spring-modulith-docs` (artefato da CI).
- ArchUnit em `architecture/` (camadas, guarda de número de cartão, validação em cascata de listas, autorização dos controllers do `reporting`) e contratos em `shared/web/` (`ExtensibleEnumContractTest`, `RequiredRequestPropertiesContractTest`).
- `ExtensibleEnumContractTest` importa todas as classes de `com.zeny.hotel` (~0,5 GB perto do fim da suíte, com o cache de contextos cheio): foi o que levou o heap de 2 para 3 GB. Ao mexer nele, prefira descobrir os campos por reflexão ou rodá-lo num `Test` sem contextos Spring.

## Testes de marco

- `MilestoneMxEndToEndTest` na raiz do pacote de testes: operadores pelos modelos de role do boot (Administrador só onde não há modelo), só as submissões FNRH da própria reserva, relógio devolvido no `finally`, varredura de dado de hóspede no banco inteiro, nunca avanço da data operacional no banco compartilhado.

## Armadilhas e instabilidades conhecidas

- `./gradlew ktlintFormat` converte `\uXXXX` em caractere cru: para invisível em teste, `0x200B.toChar()`.
- Instáveis sob carga: `FnrhIntegrationLogAttackTest` ("each outcome leaves exactly one table row and one log line", 403 sem a linha capturada) e `SerproFnrhGatewayAttackTest` (`readTimeout` de 100 ms ao WireMock local). Repetidos isolados, passam; com outro Gradle na máquina, o OOM do executor e a recusa de conexão do Testcontainers também aparecem.
- `GuestSensitiveDataPurgeTest` (`@IntegrationTest`, banco compartilhado) zera o dado sensível e a descrição de gênero de todos os perfis no `@BeforeEach` (`src/test/kotlin/com/zeny/hotel/guests/GuestSensitiveDataPurgeTest.kt:76-81`): um teste que dependa de dado sensível gravado por outro, em outra classe, pode perdê-lo.
