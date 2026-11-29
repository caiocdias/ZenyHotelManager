# M8 E14 — Migrações fora da `api` — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** aplicar as migrações Flyway num container de uso único, com um dono dos schemas que não é superusuário, e deixar a `api` sem `ZENY_DB_MIGRATION_*`, só conferindo (sem migrar) que o banco está em dia.

**Architecture:** três papéis no banco: o superusuário do cluster (`ZENY_DB_ADMIN_*`, só `db`, `backup` e restauração), o dono dos schemas (`ZENY_DB_MIGRATION_*`, `NOSUPERUSER`, só o container `migrate`) e o papel da aplicação (`ZENY_DB_*`, só a `api`). O container `migrate` usa a mesma imagem da `api` com outro ponto de entrada (uma `main` sem contexto Spring, que monta o Flyway com a mesma configuração da aplicação) e termina; a `api` depende dele com `service_completed_successfully`. Na `api`, o Flyway passa a ter dois modos (`zeny.flyway.mode`): `migrate` (profile `local` e testes, como hoje) e `validate` (padrão, e no compose sempre), em que o Flyway conecta com o papel da aplicação e só chama `validate()`: migração pendente impede a partida e migração mais nova já aplicada (versão anterior da `api`, rollback) é tolerada.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Flyway 12, PostgreSQL 18, Testcontainers 2, Docker Compose, Bash.

**Spec:** seção "E14 — Migrações fora da `api`" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace) + ARCHITECTURE §11 e §15.1; nota do brain `ZenyHotelManager - Ambiente, banco, chaves e build` (dois papéis e a dívida).

**Riscos:** dado pessoal ou segredo (credenciais do banco: qual container recebe qual senha, senha em log ou em `docker inspect`); autenticação ou autorização (papéis e privilégios do banco: dono não superusuário, `SELECT` do papel da aplicação no histórico do Flyway, a `api` só com o papel restrito).

## Global Constraints

- A `api` nunca recebe `ZENY_DB_MIGRATION_*` (nem nome nem senha) em nenhum compose (`docker/compose.yaml`, `docker/compose.prod.yaml`, `docker/prod/compose.tls-local.yaml`); por isso a variável do modo é `ZENY_FLYWAY_MODE`, não `ZENY_DB_MIGRATION_MODE`.
- O dono dos schemas é `LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS`, com `CONNECT, CREATE, TEMPORARY` no banco e `CREATE` no schema `public` (as extensões confiáveis `pg_trgm` e `btree_gist` das migrações `shared` e `fnrh` são criadas por ele); não é dono do banco.
- O superusuário do cluster (`POSTGRES_USER`) passa a vir de `ZENY_DB_ADMIN_USERNAME`/`ZENY_DB_ADMIN_PASSWORD`; só `db`, `backup` (`PGBACKREST_PG1_USER`) e `docker/backup/compose.restore.yaml` o recebem. Os três nomes de papel são distintos dois a dois (o pré-voo e o script de inicialização recusam nomes iguais).
- Migração nova só aditiva (restrição de produção do recorte), versão `V2026_11_28_1900` (acima de toda migração da `main`; o M7 renumera as dele acima da maior da `main` no merge).
- Nenhuma senha em log, mensagem de erro, trilha nem no repositório; mensagens de variável ausente nomeiam a variável, nunca o valor.
- Contrato da API inalterado: `api/openapi.yaml` não muda.
- Mensagens, comentários e documentação em pt-BR; código e nomes em inglês (D17). Biblioteca nova não entra.
- `./gradlew build` verde; comandos de teste com limite de tempo (`timeout`), sem laço de espera.

## Review Focus

1. **Compose reaplicado numa atualização** (`docker compose ... up -d` com o `migrate` já `Exited (0)` da subida anterior): o `migrate` roda de novo com a imagem nova antes da `api`, e a `api` nova não sobe com a migração dela pendente. Teste: Task 2, passo da validação do compose (segundo `up -d` com a mesma pilha).
2. **Log do container de migração com DEBUG padrão do logback** (a `main` roda sem Spring, sem `logback-spring`): sem configuração, o logback imprime DEBUG e pode despejar URL e propriedades; o esperado é INFO, sem senha. Teste: Task 1, `MigrationMainTest` `the failure log names the error and never the password`.
3. **Banco antigo, criado com o dono = superusuário** (o `docker/.env` de desenvolvimento ou a VPS de ensaio): os scripts de inicialização não rodam com volume existente, e o `migrate` conectaria como o antigo superusuário; o esperado é falhar cedo com mensagem que aponta o caminho (README). Teste: Task 1, `MigrationMainTest` `a superuser owner is refused before migrating`; caminho (`down -v` ou recriar o banco) documentado na Task 3.
4. **Papel da aplicação lendo o histórico do Flyway**: o `validate()` precisa de `SELECT` em `shared.flyway_schema_history`, e só isso; com `INSERT`/`UPDATE`/`DELETE` a `api` poderia forjar o histórico. Teste: Task 1, `DatabaseRolesTest` ganha o caso `the application role only reads the flyway history`.
5. **Profile `local` com o compose** (`ZENY_PROFILE=local` no `docker/.env`): o `local` liga o modo `migrate`, e a `api` tentaria migrar com o dono padrão `zeny`/`zeny`; o esperado é o compose fixar `ZENY_FLYWAY_MODE=validate` na `api`, valendo por cima do profile. Teste: Task 1, `FlywayModeTest` `an explicit validate mode wins over the local profile`; Task 2 confere a variável no compose.

## Revisão de arquitetura

- **Veredito:** aprovado com notas (rodada 0, `revisor-arquitetura` em `opus`, id `a57f74d605414f997`, 2026-11-28). Sem Crítico; 7 Importantes e 2 Menores, todos aplicados neste plano, sem re-revisão.
- **Correções feitas:** (1) em `validate`, o Flyway usa sempre o DataSource da aplicação, inclusive no `local`, com teste; (2) `ZenyFlywayConfiguration.apply` não mexe em `locations` (preserva o `db/testmigration` dos testes); (3) inicializadores de teste fixam `zeny.flyway.mode=migrate` (testes com `@ActiveProfiles("prod")`); (4) a `MigrationMain` recusa dono superusuário (banco antigo), com teste, e o Review Focus 3 passa a ele; (5) README só com `down -v`/recriar o banco para o banco antigo; (6) `Riscos:` com "autenticação ou autorização" e a Task 1 como fatia crítica; (7) a Task 3 registra na ARCHITECTURE as decisões do `SELECT` no histórico e da `main` sem Spring, com as alternativas. Menores: parte estática do teste TLS obrigatória; rollback do lado do `migrate` testado; `pull_policy: never` no `migrate`.
- **Notas não verificadas pelo revisor (ficam para a execução):** comportamento do `validate()` do Flyway 12 (`*:future` e travas), resolução do `Class-Path` com `-cp /app/app.jar` no jar extraído e regras do ArchUnit/detekt sobre `main` e `exitProcess` em `shared`. Sem ADRs no repositório: julgado contra a ARCHITECTURE, a spec e o código.

---

### Task 1: Modo do Flyway na `api`, ponto de entrada de migração e dono não superusuário

**Objetivo:** a aplicação ganha o modo `validate` (padrão, sem credencial de migração) e um ponto de entrada de migração sem Spring, com a mesma configuração do Flyway da aplicação; o script de inicialização do banco cria o dono dos schemas não superusuário; as migrações inteiras rodam com esse dono.

**Tamanho:** ~55 min; 8 arquivos de produção.

**Depende de:** nenhuma.

**Fatia crítica:** sim (autorização: papéis e privilégios do banco).

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/`, `src/main/resources/application.yaml`, `src/main/resources/db/migration/shared/`, `docker/postgres/initdb/`, `src/test/kotlin/com/zeny/hotel/persistence/`, `src/test/kotlin/com/zeny/hotel/testsupport/`.

**Files:**
- Create: `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/ZenyFlywayConfiguration.kt`
- Create: `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/FlywayModeStrategy.kt`
- Create: `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/MigrationMain.kt`
- Create: `src/main/resources/db/migration/shared/V2026_11_28_1900__grant_flyway_history_select_to_app_role.sql`
- Create: `docker/postgres/initdb/05-create-migration-role.sh`
- Modify: `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/ModuleSchemasFlywayCustomizer.kt` (passa a delegar a `ZenyFlywayConfiguration`)
- Modify: `src/main/resources/application.yaml` (base sem `spring.flyway.user/password`, com `zeny.flyway.mode: validate`; `local` com `zeny.flyway.mode: migrate` e o dono padrão `zeny`/`zeny`)
- Modify: `docker/postgres/initdb/10-create-app-role.sh` (comentário dos três papéis; recusa `ZENY_DB_USERNAME` igual a `ZENY_DB_MIGRATION_USERNAME`)
- Test: `src/test/kotlin/com/zeny/hotel/persistence/MigrationMainTest.kt`, `src/test/kotlin/com/zeny/hotel/persistence/FlywayModeTest.kt`, `src/test/kotlin/com/zeny/hotel/persistence/DatabaseRolesTest.kt`; ajuste em `src/test/kotlin/com/zeny/hotel/testsupport/PostgresContainer.kt` só se preciso para um segundo container com os dois scripts.

**Interfaces:**
- Produces:
  - `object ZenyFlywayConfiguration { const val DEFAULT_LOCATION = "classpath:db/migration"; fun apply(configuration: FluentConfiguration, appRole: String): FluentConfiguration }` — define `defaultSchema("shared")`, `schemas` (`ModuleSchemasFlywayCustomizer.moduleSchemas`, descobertos em `db/migration`) e o placeholder `app_role`; **não** mexe em `locations`, que na aplicação continuam vindo de `spring.flyway.locations` (os testes acrescentam `classpath:db/testmigration`, `IntegrationTest.kt:57`) e na `main` são parâmetro dela. A aplicação (pelo customizador) e a `main` usam a mesma função.
  - `enum class FlywayMode { MIGRATE, VALIDATE }`, ligado a `zeny.flyway.mode` (variável `ZENY_FLYWAY_MODE`), padrão `VALIDATE`; bean `FlywayMigrationStrategy` em `FlywayModeStrategy.kt` que chama `flyway.migrate()` em `MIGRATE` e `flyway.validate()` em `VALIDATE` (a partida falha com a exceção do Flyway, que nomeia a migração pendente). Em `VALIDATE`, o Flyway usa **sempre** o DataSource da aplicação, ignorando `spring.flyway.user`/`password`/`url` mesmo que um profile (o `local`) os defina (por exemplo, um `FlywayConfigurationCustomizer` que fixa `dataSource` no modo `VALIDATE`); `PostgresInitializer` e `EndOfDayDatabaseInitializer` fixam `zeny.flyway.mode=migrate`, porque testes com `@ActiveProfiles("prod")` (`ProductionProfileApiTest`) usam o mesmo banco e precisam continuar migrando; a lista de chaves do `EndOfDayDatabaseHardeningTest` (linha ~103) ganha `zeny.flyway.mode`.
  - `data class MigrationSettings(val url: String, val owner: String, val ownerPassword: String, val appRole: String) { companion object { fun fromEnv(env: Map<String, String>): MigrationSettings } }` — lê `ZENY_DB_URL`, `ZENY_DB_MIGRATION_USERNAME`, `ZENY_DB_MIGRATION_PASSWORD`, `ZENY_DB_USERNAME` (só o nome do papel); ausente ou vazia → `IllegalArgumentException` com o nome da variável; `toString()` sem a senha.
  - `object MigrationMain { fun migrate(settings: MigrationSettings, locations: List<String> = listOf(ZenyFlywayConfiguration.DEFAULT_LOCATION)): Int }` (0 aplicou ou nada pendente; 1 falhou, com o erro do Flyway no log em ERROR; **recusa com 1, antes de migrar, dono com `rolsuper`**, com mensagem que aponta o README — é o caso do banco antigo, cujo volume foi criado com o dono = superusuário e que os scripts de inicialização não tocam) e `@JvmStatic fun main(args: Array<String>)` = `exitProcess(...)`; variável ausente → 1 com a mensagem no log. Classe de entrada: `com.zeny.hotel.shared.infrastructure.persistence.MigrationMain`. Log em INFO (o logger raiz do logback ajustado na própria `main`, ou um `logback.xml` não serve porque colidiria com o do Spring: ajuste programático).
  - Script `05-create-migration-role.sh` lê `ZENY_DB_MIGRATION_USERNAME`/`ZENY_DB_MIGRATION_PASSWORD`; com as duas ausentes, não faz nada (Testcontainers e o banco de desenvolvimento antigo, em que o dono é o `POSTGRES_USER`); com só uma, ou com o nome igual ao `POSTGRES_USER`, sai com erro nomeando as variáveis.

- [ ] **Step 1: Testes que falham.** `MigrationMainTest` (Testcontainers próprio, com `05-…` e `10-…` em `/docker-entrypoint-initdb.d/` e os três papéis distintos):
  - `migrations apply with a non superuser schema owner`: `migrate(...)` → 0; `rolsuper` do dono `false`; todo schema de `moduleSchemas` existe e tem o dono como dono; `shared.flyway_schema_history` sem migração com `success = false`.
  - `a second run with nothing pending succeeds`: segunda chamada → 0, sem linha nova no histórico.
  - `a failing migration returns 1 and logs the error`: `locations` com `classpath:db/migration` + uma pasta de teste com SQL inválido de versão `V2099_01_01_0000` → 1; o log capturado (appender do logback) tem nível ERROR e o texto do erro do PostgreSQL.
  - `the failure log names the error and never the password`: nenhuma linha do log capturado contém a senha do dono; nada em DEBUG.
  - `a superuser owner is refused before migrating`: `migrate(...)` com o `POSTGRES_USER` do container como dono → 1, nenhuma linha nova no histórico, log cita o README.
  - `an older entry point succeeds over a newer additive migration`: banco migrado com `classpath:db/migration` + uma migração de teste aditiva `V2099_01_01_0001`; `migrate(...)` só com `classpath:db/migration` → 0 (rollback do lado do `migrate`).
  - `missing variables are named, never valued`: `fromEnv` sem `ZENY_DB_MIGRATION_PASSWORD` → `IllegalArgumentException` com o nome; `MigrationSettings(...).toString()` não contém a senha.
  `FlywayModeTest` (banco isolado por caso, padrão do `EndOfDayDatabaseInitializer`; contexto completo com `zeny.flyway.mode=validate` e sem `spring.flyway.user/password`, banco já migrado por `MigrationMain.migrate` com o dono não superusuário criado pelos scripts de inicialização, como no `MigrationMainTest`):
  - `validate mode boots with the application role and no migration credentials`: contexto sobe; `DatabaseRoleGuard.problems()` vazio; nenhuma propriedade `spring.flyway.user` no ambiente.
  - `validate mode refuses to boot with a pending migration`: banco migrado até a penúltima versão (`target`) → partida falha com exceção do Flyway que cita a versão pendente.
  - `validate mode tolerates a newer additive migration already applied`: banco com uma migração de teste aditiva `V2099_01_01_0001` a mais (rollback de versão) → contexto sobe.
  - `an explicit validate mode wins over the local profile`: profile `local` (com o `spring.flyway.user` padrão dele) + `zeny.flyway.mode=validate` → a estratégia é a de `VALIDATE` e o Flyway conecta como o papel da aplicação (`current_user` no DataSource do Flyway igual a `ZENY_DB_USERNAME`).
  - `the application flyway configuration matches the migration entry point`: no contexto, `schemas`, `defaultSchema`, `table`, placeholder `app_role` e as `locations` de `db/migration` iguais aos de `ZenyFlywayConfiguration.apply`.
  `DatabaseRolesTest`: `the application role only reads the flyway history` (`has_table_privilege` `SELECT` verdadeiro; `INSERT`, `UPDATE`, `DELETE`, `TRUNCATE` falsos em `shared.flyway_schema_history`).
- [ ] **Step 2: Rodar e ver falhar.** `timeout 20m ./gradlew test --tests 'com.zeny.hotel.persistence.MigrationMainTest' --tests 'com.zeny.hotel.persistence.FlywayModeTest' --tests 'com.zeny.hotel.persistence.DatabaseRolesTest'` → falha de compilação ou asserção.
- [ ] **Step 3: Implementar** os arquivos das Interfaces, a migração (`GRANT SELECT ON TABLE shared.flyway_schema_history TO "${app_role}";`, com comentário dizendo por quê) e o `application.yaml`. Atualizar os comentários e a mensagem do `DatabaseRoleGuard` que dizem "deixe o dono dos schemas para o Flyway" para citar o container de migração. Testes existentes que fixam a ausência de privilégio do papel no histórico mudam junto, com o motivo no commit.
- [ ] **Step 4: Verificação da tarefa.** O mesmo comando do Step 2 → PASS; e `timeout 25m ./gradlew test --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.testsupport.*' --tests 'com.zeny.hotel.shared.*'` → PASS; `timeout 10m ./gradlew lint` → sucesso.
- [ ] **Step 5: Commit** com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**
- A `api` no `prod` não executa `migrate` e conecta só com o papel restrito; o `DatabaseRoleGuard` passa → `FlywayModeTest` `validate mode boots…`.
- A `api` não sobe com migração pendente → `FlywayModeTest` `…refuses to boot with a pending migration`.
- A versão anterior sobe com migração aditiva mais nova aplicada → `FlywayModeTest` `…tolerates a newer additive migration…`.
- Migração com falha deixa o erro no log do ponto de entrada e sai com 1 → `MigrationMainTest` `a failing migration…`.
- As migrações rodam com o dono não superusuário → `MigrationMainTest` `migrations apply with a non superuser schema owner`.
- `bootRun` no `local` e os testes de integração seguem migrando como hoje → Step 4 (testes existentes do `testsupport` e `persistence`).

---

### Task 2: Container `migrate` no compose, papel de administrador e procedimento de produção

**Objetivo:** o compose de desenvolvimento e o de produção aplicam as migrações no container `migrate` antes da `api`, com o superusuário separado do dono, e os scripts de `docker/prod/` e `docker/gate/` seguem o caminho novo.

**Tamanho:** ~50 min; 11 arquivos de produção (compose, `.env` de exemplo e scripts de shell).

**Depende de:** Task 1 (classe `MigrationMain`, `ZENY_FLYWAY_MODE`, script `05-create-migration-role.sh`).

**Áreas tocadas:** `docker/compose.yaml`, `docker/compose.prod.yaml`, `docker/prod/`, `docker/backup/compose.restore.yaml`, `docker/gate/`, `docker/.env.example`, `docker/.env.prod.example`.

**Files:**
- Modify: `docker/compose.yaml` (serviço `migrate`; `api` sem `ZENY_DB_MIGRATION_*`, com `ZENY_FLYWAY_MODE: validate` e `depends_on: migrate: condition: service_completed_successfully`; `db` com `POSTGRES_USER`/`POSTGRES_PASSWORD` de `ZENY_DB_ADMIN_*` e as variáveis de que os dois scripts de inicialização precisam; `PGBACKREST_PG1_USER` = `ZENY_DB_ADMIN_USERNAME`; comentários dos três papéis)
- Modify: `docker/compose.prod.yaml` (`migrate` com a imagem `zeny-hotel-manager:${ZENY_VERSION}` e o `logging` comum)
- Modify: `docker/prod/compose.tls-local.yaml`, `docker/prod/preflight.sh`, `docker/prod/run-tls-test.sh`, `docker/prod/smoke-test.sh` (se citar o Flyway ou o dono), `docker/backup/compose.restore.yaml`, `docker/gate/gate-env.sh`, `docker/gate/lib-roteiro.sh`, `docker/.env.example`, `docker/.env.prod.example`
- Test: `docker/prod/test/preflight-selftest.sh`

**Interfaces:**
- Consumes: classe de entrada `com.zeny.hotel.shared.infrastructure.persistence.MigrationMain` (dentro de `/app/app.jar` da imagem, com `/app/lib/` pelo `Class-Path` do manifesto); variáveis `ZENY_DB_URL`, `ZENY_DB_MIGRATION_USERNAME`, `ZENY_DB_MIGRATION_PASSWORD`, `ZENY_DB_USERNAME`; `ZENY_FLYWAY_MODE`; script `05-create-migration-role.sh`.
- Produces: serviço `migrate` (`restart: "no"`, `pull_policy: never` no compose de desenvolvimento, como o `backup`, `depends_on: db: service_healthy`, `entrypoint: ["java", "-XX:MaxRAMPercentage=75.0", "-cp", "/app/app.jar", "com.zeny.hotel.shared.infrastructure.persistence.MigrationMain"]`, ambiente só com as quatro variáveis acima, sem `ZENY_DB_PASSWORD`, chaves, JWT nem storage); variáveis novas `ZENY_DB_ADMIN_USERNAME` e `ZENY_DB_ADMIN_PASSWORD` nos dois `.env` de exemplo (desenvolvimento: `zeny_admin`, `zeny` como dono e `zeny_app` como aplicação; produção: senha gerada pelo mesmo `sed`/`openssl` das outras).

- [ ] **Step 1: Teste que falha.** `preflight-selftest.sh` ganha os casos: falta `ZENY_DB_ADMIN_USERNAME` ou `ZENY_DB_ADMIN_PASSWORD` → recusa nomeando a variável; `ZENY_DB_ADMIN_USERNAME` igual a `ZENY_DB_MIGRATION_USERNAME`, ou `ZENY_DB_MIGRATION_USERNAME` igual a `ZENY_DB_USERNAME` → recusa; `ZENY_DB_ADMIN_PASSWORD` entra na lista de segredos que o pré-voo nunca imprime. Rodar `timeout 5m bash docker/prod/test/preflight-selftest.sh` → falha.
- [ ] **Step 2: Implementar** os arquivos. O `run-tls-test.sh` passa a conferir que o ambiente da `api` (`docker inspect`) não tem nenhuma `ZENY_DB_MIGRATION_*` e que o `migrate` saiu com 0.
- [ ] **Step 3: Verificação da tarefa.**
  - `timeout 5m bash docker/prod/test/preflight-selftest.sh` → todos os casos passam.
  - `docker compose -f docker/compose.yaml config` e `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml config` (com um `.env` de teste fora do repositório) → sem erro; nenhum `ZENY_DB_MIGRATION_` sob `services.api.environment`.
  - Pilha isolada: `timeout 30m docker compose -p zeny-e14 --env-file <env de teste> -f docker/compose.yaml up -d --build --wait api` → `migrate` `Exited (0)` antes da `api` (`docker compose -p zeny-e14 ps -a`), readiness `UP`, `docker inspect` da `api` sem `ZENY_DB_MIGRATION_`, `rolsuper` do dono `f` (`psql` como admin no `db`); segundo `up -d --wait api` → `migrate` roda de novo e sai com 0 (Review Focus 1); com `ZENY_DB_MIGRATION_PASSWORD` errada num terceiro `up` (`--force-recreate migrate api`), `migrate` sai com 1, o erro aparece em `docker compose -p zeny-e14 logs migrate` sem a senha, e a `api` não é recriada/iniciada; `down -v` no fim, sempre.
  - Script de inicialização: o `05-create-migration-role.sh` com `ZENY_DB_MIGRATION_USERNAME` igual ao `POSTGRES_USER` sai com erro nomeando as variáveis (rodar contra um `postgres:18` descartável). O banco antigo (volume já existente) é coberto pela recusa do dono superusuário na `MigrationMain` (Task 1).
  - Parte estática do teste TLS obrigatória: a conferência do ambiente da `api` do `run-tls-test.sh` (sem `ZENY_DB_MIGRATION_*`) roda sobre o `docker compose ... -f docker/compose.prod.yaml -f docker/prod/compose.tls-local.yaml config`; o teste TLS completo roda se o tempo da tarefa permitir, senão o report diz que não rodou.
  - Saídas resumidas no report file.
- [ ] **Step 4: Commit** com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**
- `docker compose -f docker/compose.yaml up -d --build` aplica as migrações antes de a `api` subir → Step 3, pilha isolada (`ps -a` e readiness).
- O ambiente da `api` não tem `ZENY_DB_MIGRATION_*` → Step 3, `docker inspect`.
- No compose de produção, o dono não é o superusuário → Step 3, `rolsuper = f` e `compose ... -f compose.prod.yaml config`.
- Migração com falha impede a `api` de subir e deixa o erro no log do `migrate` → Step 3, terceiro `up`.
- Override de produção, pré-voo e teste TLS usam o `migrate` → `preflight-selftest.sh` e a parte estática do `run-tls-test.sh` (Step 3).

---

### Task 3: Documentação do caminho novo

**Objetivo:** README, procedimento de implantação, checklist mínimo, backup e restauração e ARCHITECTURE descrevem os três papéis e o container `migrate`, e deixam de listar a E14 como risco aceito.

**Tamanho:** ~30 min; 0 arquivos de produção (5 documentos).

**Depende de:** Task 2 (nomes de serviço e variáveis).

**Áreas tocadas:** `README.md`, `docs/operacao/`, `docs/ARCHITECTURE.md`.

**Files:**
- Modify: `README.md` (papéis do banco; `docker/.env`; `bootRun` no `local` continua migrando no boot com o dono padrão; **banco antigo**: o volume criado com o dono = superusuário só tem um caminho, `down -v` (ou recriar o banco), porque `REASSIGN OWNED` não sai do superusuário de bootstrap e os `ALTER DEFAULT PRIVILEGES` antigos não passam ao dono novo; vale para o desenvolvimento e para a VPS de ensaio, que não têm dado real)
- Modify: `docs/operacao/implantacao.md` (instalação, atualização: `up -d` roda o `migrate` antes da `api`; rollback: a versão anterior da `api` confere e tolera migração mais nova, sem rodar migração; riscos aceitos sem a E14; o item "Migrações só aditivas" sem "até a E14")
- Modify: `docs/operacao/checklist-inauguracao-minima.md` (tira a linha da E14 dos riscos aceitos; acrescenta conferir `migrate` `Exited (0)` e o `docker inspect` da `api`)
- Modify: `docs/operacao/backup-e-restauracao.md` (restauração com `ZENY_DB_ADMIN_*`; tabela de variáveis com os três papéis)
- Modify: `docs/ARCHITECTURE.md` (§11 "Dois papéis" → três papéis e o modo `validate`, com a frase sobre a conexão própria do Flyway corrigida: em `validate` ele usa o pool da aplicação; §11 registra a decisão do `SELECT` do papel da aplicação em `shared.flyway_schema_history` (necessário ao `validate()`; reverte o comentário de `V2026_10_14_1740`, que deixava o histórico só com o dono; alternativa descartada: conferir pendência sem ler o histórico, impossível); §15.1: o Flyway roda no container `migrate`, a pendência sai, e a decisão da `main` sem Spring fica com as alternativas descartadas (Flyway CLI: duplicaria locations, schemas e placeholders fora do código; a própria aplicação com outro profile e `web-application-type=none`: subiria o contexto inteiro, com chaves de cifragem e JWT no container de migração); §18, linha do recorte: a E14 sai da lista de riscos aceitos)

**Interfaces:**
- Consumes: nomes da Task 2 (`migrate`, `ZENY_DB_ADMIN_*`, `ZENY_FLYWAY_MODE`) e da Task 1 (`MigrationMain`, modo `validate`).

- [ ] **Step 1: Escrever** as mudanças acima, sem segredo nem valor de senha real nos exemplos.
- [ ] **Step 2: Verificação da tarefa.** `grep -rn "ZENY_DB_MIGRATION" README.md docs/operacao docs/ARCHITECTURE.md` → nenhuma linha diz que a `api` recebe essas variáveis; `grep -n "E14" docs/operacao/implantacao.md docs/operacao/checklist-inauguracao-minima.md` → nenhuma linha a lista como risco aceito ou pendente; `grep -n "Pendência (M8 E14" docs/ARCHITECTURE.md` → vazio.
- [ ] **Step 3: Commit** com o trailer `Soul: desenvolvedor`.

**Critérios de aceite:**
- `docs/operacao/implantacao.md` e o checklist mínimo descrevem o caminho novo e deixam de listar a E14 entre os riscos aceitos → Step 2.
- `README.md` documenta o caminho do banco antigo e o `bootRun` local → Step 2 e leitura na revisão final.
- A ARCHITECTURE §15.1 deixa de listar a pendência → Step 2.
