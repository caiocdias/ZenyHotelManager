# Persistência

Schemas por módulo, migrações Flyway, privilégios do banco, tabelas só de inserção e views `report_*`. As migrações ficam em `src/main/resources/db/migration/<módulo>/`; a configuração do Flyway em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/`; os testes de convenção em `src/test/kotlin/com/zeny/hotel/persistence/`. As decisões (um schema por módulo, sem FK entre schemas, tipos, garantias no banco, três papéis, modo do Flyway, `lock_timeout`, views de relatório) estão em `docs/ARCHITECTURE.md` §11 e o container `migrate` em §15.1; este documento traz a receita e as armadilhas.

## Escrita e leitura

- JPA para os agregados (escrita); `JdbcClient` para consultas, listagens, relatórios e tabelas só de inserção. Nas entidades, `@Table(name = "...", schema = "<módulo>")`; no SQL, qualifique sempre a tabela com o schema.
- Instantes em `timestamptz`, datas de negócio em `date`, horário do dia em `time`, dinheiro em `numeric(14,2)`, percentual em `numeric(7,4)`, ids em `uuid` (tipos do kernel em `docs/modules/shared.md`).
- Referência a outro módulo é só o id (`uuid`), sem FK. Dentro do schema, FK normal. Quem precisa de dado de outro módulo chama a API pública dele ou, no `reporting`, junta as views `report_*` pelo id.
- Exclusão física só para dado transitório; entidade de negócio muda de status.

## Migrações

- **Nome:** `src/main/resources/db/migration/<módulo>/V<aaaa>_<mm>_<dd>_<hhmm>__<descricao>.sql`, descrição em inglês e `snake_case` (ex.: `V2026_10_14_0930__create_room.sql`). A pasta tem o nome do pacote do módulo e é o nome do schema. Só migrações versionadas (`V…`).
- **Um histórico só** (`shared.flyway_schema_history`) e versões globais: a ordem de aplicação é a do timestamp, nunca a das pastas. Duas migrações com a mesma versão, em qualquer pasta (inclusive as de teste), impedem o boot.
- O `ModuleSchemasFlywayCustomizer` e o `MigrationMain` (container `migrate`) usam a mesma configuração (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/ZenyFlywayConfiguration.kt`): schemas descobertos nas pastas (o Flyway cria os que faltarem), histórico no `shared`, placeholder `${app_role}` com o nome do papel da aplicação.
- **Arquivo aplicado nunca muda.** Corrija com uma migração nova. Em produção a `api` sobe em `validate` e recusa checksum diferente. Para trocar um `CHECK` de uma migração aplicada, `DROP CONSTRAINT` + `ADD CONSTRAINT` na migração nova. Editar uma migração que só existiu em bancos locais obriga a recriar esses bancos (ou `flyway repair`); o Testcontainers sobe sempre limpo e não acusa.
- **`outOfOrder` desligado.** Uma migração com timestamp anterior à última aplicada impede a validação ("Detected resolved migration not applied to database"). Nunca ligue `outOfOrder`; renomeie para um timestamp novo antes do merge.
  - **Branch longa:** toda migração nova da branch precisa de versão acima da maior da `main`. Antes do gate e antes do merge final, confira com `git diff --name-only main...HEAD -- src/main/resources/db/migration` e renomeie (sem mudar o conteúdo) o que ficou abaixo.
  - Um timestamp "do futuro" é aceitável para ficar acima das migrações de uma branch paralela ainda não integrada (foi o caso da `fnrh/V2026_11_27_1800`).
- **Migração compatível com a versão anterior da `api`.** O `validate` tolera migração mais nova já aplicada (`*:future`) para permitir o rollback da imagem; isso só funciona se a migração for aditiva (coluna nova anulável, `CHECK` alargado, tabela nova). Valor novo num `CHECK` que a versão anterior não sabe ler precisa de nota no handoff e no plano de rollback.
- **Timestamp atual em UTC:** `date -u +%Y_%m_%d_%H%M`. Padrão de pares: `…_1000__create_x.sql` e `…_1001__grant_x_to_app_role.sql`.
- Migrações só de teste ficam em `src/test/resources/db/testmigration/` (schema `test_support`), entram pelo `TEST_MIGRATIONS` de `src/test/kotlin/com/zeny/hotel/testsupport/IntegrationTest.kt` e seguem as mesmas regras.

### O que o `MigrationConventionTest` barra

Sem banco, por expressões regulares (`src/test/kotlin/com/zeny/hotel/persistence/MigrationConventions.kt`; cobrem as formas usuais, não são um parser SQL):

- arquivo fora de uma pasta de módulo, pasta que não é módulo do Modulith, nome fora do padrão ou com data inválida, versão repetida entre pastas (inclusive as de teste);
- `CREATE SCHEMA` (o Flyway cria);
- SQL que crie, altere, remova (inclusive cada nome de `DROP TABLE a, b`), referencie por FK (`REFERENCES`) ou trigger (`CREATE TRIGGER … ON`), popule (`INSERT INTO`) ou conceda (`GRANT`/`REVOKE … ON`, inclusive `ON FUNCTION f(...)`) sobre objeto fora do schema do módulo ou sem schema;
- `ALTER DEFAULT PRIVILEGES` sem `IN SCHEMA` ou noutro schema.

A convenção não confere `EXECUTE FUNCTION`. O único uso de função de outro schema é `shared.mark_offline_change()`, o gatilho das tabelas sincronizáveis offline (com as colunas `change_seq` e `change_xid` e o índice `(change_xid, change_seq)`; modelo `src/main/resources/db/migration/housekeeping/V2026_11_19_1103__add_task_offline_change.sql`). As demais funções de trigger são do próprio schema (cada módulo tem a sua `<schema>.refuse_delete()`).

## Privilégios do papel da aplicação

Toda pasta de módulo concede ao papel da aplicação, numa migração `grant_*_to_app_role`, `USAGE` no schema, DML nas tabelas e `USAGE, SELECT` nas sequences, para as existentes e as futuras (modelo: `src/main/resources/db/migration/iam/V2026_10_14_1741__grant_iam_to_app_role.sql`):

```sql
GRANT USAGE ON SCHEMA <módulo> TO "${app_role}";
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA <módulo> TO "${app_role}";
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA <módulo> TO "${app_role}";
ALTER DEFAULT PRIVILEGES IN SCHEMA <módulo> GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO "${app_role}";
ALTER DEFAULT PRIVILEGES IN SCHEMA <módulo> GRANT USAGE, SELECT ON SEQUENCES TO "${app_role}";
```

Sem isso, a aplicação recebe `permission denied` (`42501`). O `ALTER DEFAULT PRIVILEGES` vale para toda tabela e view criada depois na pasta: **confira o que a pasta concede por padrão antes de criar uma tabela** e ajuste por tabela na migração dela (`REVOKE` do que sobra, `GRANT` do que falta). `endofday`, `housekeeping` e `maintenance` concedem por padrão sem `DELETE` e dão `DELETE` por tabela onde cabe (ex.: `housekeeping.cleaning_type_credit`). Há três níveis, conferidos pelo `DatabaseRolesTest`:

| Nível | Privilégio | Como declarar | Exemplos |
|---|---|---|---|
| Normal | `SELECT, INSERT, UPDATE, DELETE` | grant padrão | a maioria |
| Nunca apagada pelo papel | `SELECT, INSERT, UPDATE` | grant sem `DELETE` (padrão da pasta ou por tabela); acrescentar a tabela em `NO_DELETE_TABLES` do `DatabaseRolesTest` | `endofday.run`, `housekeeping.housekeeping_task`, `maintenance.work_order` |
| Só de inserção (*append-only*) | `SELECT, INSERT` | `REVOKE UPDATE, DELETE, TRUNCATE` (modelo `checklists/V2026_10_16_0341`) e declarar a tabela num bean `AppendOnlyTables` do módulo | `audit.audit_entry`, `billing.posting`, `billing.payment`, `payments.confirmation_discrepancy`, `reporting.daily_statistics` |

- O `DatabaseRoleGuard` recusa, na partida, um papel que possa alterar uma tabela declarada em `AppendOnlyTables`: esquecer o `REVOKE` derruba a aplicação, não só o teste.
- O privilégio vale só para o papel da aplicação. Onde a imutabilidade precisa valer também para o dono dos schemas, o módulo acrescenta um trigger que recusa `UPDATE`/`DELETE` (lançamentos, pagamentos, movimentos de caixa, chamadas de integração) ou um `refuse_delete` (tabelas que nunca se apagam mas têm DML completo, como as do `billing` e do `payments` com transições). Triggers de transição conferem que colunas fixas não mudam e que o estado só segue transições válidas.
- **Coluna nova numa tabela só de inserção** com linhas: anulável e sem valor padrão, com `CHECK` que a amarra ao tipo da linha (obrigatória nos tipos novos, nula nos antigos). Nunca preencha por `UPDATE`: o trigger recusa e a imutabilidade se perde. Um índice único que passa a valer só para parte das linhas vira parcial (`WHERE coluna IS NULL` / `IS NOT NULL`).
- **Lista de valores num `CHECK`** que espelha um `enum` Kotlin é amarrada por um teste de migração do módulo (ex.: `src/test/kotlin/com/zeny/hotel/billing/RefundRequestMigrationTest.kt`). Teste de migração sobre linhas existentes cria um banco temporário migrado até a versão anterior (`Flyway…target(version)`), grava, migra e confere que nenhuma linha foi reescrita (modelo `src/test/kotlin/com/zeny/hotel/payments/SmartPosMigrationOverExistingRowsTest.kt`).
- O histórico do Flyway só é lido pelo papel da aplicação (`SELECT`, para o `validate`); escrever nele é só do dono.
- O papel da aplicação não executa DDL nem cria tabela temporária: nada de `CREATE TEMP TABLE` no código.

## Views de relatório `report_*`

São a API de leitura do módulo para relatórios (`docs/ARCHITECTURE.md` §11): os endpoints de relatório do próprio módulo e o `reporting` leem só elas, nunca as tabelas internas. Modelo: `src/main/resources/db/migration/checklists/V2026_10_16_1700__create_checklist_report_views.sql`.

- **Nome e forma:** `<módulo>.report_<assunto>`, criada por `CREATE VIEW` numa migração do módulo, só sobre tabelas do próprio schema. Toda view de módulo é `report_*` (o `DatabaseRolesTest` confere).
- **Uma linha por fato** (uma execução, um pedido, uma resposta), **sem filtro de situação**: ids opacos, situações, horários, valores e contagens. Quem consulta filtra e agrega.
- **Sem dado de hóspede e sem texto livre digitado por quem opera** (RN-13): motivo, observação e nome de pessoa ficam fora; nome de configuração (modelo, item, ponto de caixa) pode ir. Também ficam fora `version`, dados do provedor e qualquer coisa cifrada.
- **Contrato:** o comentário da migração descreve cada coluna e as regras (ex.: "não se aplica" fora do denominador). Coluna publicada não muda de nome nem de sentido; mudança incompatível cria `report_x_v2`, e a antiga só sai quando ninguém a lê. Quando uma coluna publicada **ganha valores** (uma situação, uma operação nova), a migração que alarga o `CHECK` repete a nota do contrato no próprio cabeçalho: quem lê o contrato lê os cabeçalhos das duas migrações (o teste da view do `fnrh` lê os dois).
- **Privilégios:** o `ALTER DEFAULT PRIVILEGES … ON TABLES` da pasta também vale para views e daria `INSERT, UPDATE, DELETE`. Na mesma migração, por view:
  ```sql
  GRANT SELECT ON <módulo>.report_x TO "${app_role}";
  REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON <módulo>.report_x FROM "${app_role}";
  ```
  A view roda com os privilégios do dono (sem `security_invoker`): quem só tem `SELECT` nela não precisa de nada nas tabelas.
- **Consultas:** num adaptador `JdbcClient` em `infrastructure` (porta em `application`), só `FROM <módulo>.report_*`. O filtro de período em datas é convertido em instantes no fuso do hotel (`HotelApi.timezone()`), limitado ao `StorableRange` (`StorableRange.startOfDay`).
- **Prova de "só as views":** teste de integração que roda o adaptador numa conexão do dono com `SET ROLE` para um papel novo, sem login, que só tem `USAGE` no schema e `SELECT` nas views; tocar uma tabela dá `42501` (modelo `src/test/kotlin/com/zeny/hotel/checklists/ChecklistReportsTest.kt`).
- Publicadas hoje: `billing` (`report_folios`, `report_postings`, `report_payments`, `report_cashier_shifts`, `report_cashier_counts`, `report_receipt_requests`, `report_refund_requests`), `checklists` (`report_execution_compliance`, `report_check_item_outcome`, `report_location_history`), `fnrh` (`report_submissions`, `report_integration_status`), `guests.report_guests`, `housekeeping` (`report_tasks`, `report_inspections`), `maintenance.report_work_orders`, `rates` (`report_rate_plans`, `report_rate_prices`), `reservations` (`report_reservations`, `report_room_nights`, `report_inventory`, `report_room_assignments`, `report_block_allocations`) e `rooms` (`report_room_status`, `report_out_of_order`). Conferir com `grep -rn "CREATE VIEW" src/main/resources/db/migration`.

## Schema `shared`

Infraestrutura comum, sem regra de negócio: as extensões `btree_gist` e `pg_trgm` (no schema `public`; busca por trecho com índice GIN `public.gin_trgm_ops`), `shared.event_publication` (outbox do Modulith, estrutura v2 do `spring-modulith-events-jdbc`), `shared.shedlock`, `shared.idempotency_key`, a sincronização offline (`shared.change_seq`, `shared.mark_offline_change()`, `shared.sync_tombstone` só de inserção e `shared.offline_command`) e o histórico do Flyway.

## Passo a passo: um módulo novo persiste dados

1. Crie `src/main/resources/db/migration/<módulo>/`, com o nome do pacote do módulo.
2. Primeira migração com o timestamp atual em UTC, maior que a maior versão existente em qualquer pasta. Qualifique todo objeto com o schema (`CREATE TABLE <módulo>.<tabela>`, `CREATE INDEX … ON <módulo>.<tabela>`). Não crie o schema. Sem FK para outro schema.
3. Na migração seguinte, os grants do papel da aplicação (acima). Tabela só de inserção ou nunca apagada: `REVOKE` na migração dela, bean `AppendOnlyTables` ou entrada em `NO_DELETE_TABLES`.
4. Entidades com `@Table(schema = "<módulo>")`; consultas `JdbcClient` com nomes qualificados.
5. Relatório: view `report_*` com comentário de contrato, grants da view e teste de "só as views".
6. `./gradlew test`: `MigrationConventionTest` confere a convenção, `DatabaseMigrationsTest` aplica tudo do zero num PostgreSQL 18, `DatabaseRolesTest` confere privilégios e views.

## Armadilhas

- Funções de trigger não fixam `SET search_path` (só as do `shared` fixam). Uma função nova deve qualificar todo objeto que usa com o schema.
- Coluna lida por um conversor que valida (`DocumentNumber`, `Cpf`, `Money`…) precisa de `CHECK` com a mesma regra: um valor gravado por SQL fora do formato faz a leitura e a listagem darem `500`. O número da OS do `maintenance` tem o `CHECK` do `DocumentNumber` por isso.
- Data ou instante abaixo de `-4712-01-01` vira `-infinity` no pgjdbc sem erro, e `LocalDate.MAX` volta como `infinity`; o kernel recusa os dois antes do banco (`StorableRange`, `docs/ARCHITECTURE.md` §11).
- O Flyway do container `migrate` não herda o `lock_timeout` da aplicação; uma migração que trava tabela movimentada espera sem limite.
