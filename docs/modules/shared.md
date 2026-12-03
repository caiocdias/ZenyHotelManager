# shared (kernel)

Kernel compartilhado: tipos de valor, cifragem, ator corrente, relógio e as portas e infraestruturas transversais que todo módulo reusa. Código em `src/main/kotlin/com/zeny/hotel/shared/`: a API pública na raiz, as regras em `application/`, as implementações em `infrastructure/` e as da API HTTP em `web/`. Não tem `domain` e não depende de nenhum módulo (`allowedDependencies = []`, `src/main/kotlin/com/zeny/hotel/shared/SharedModule.kt:28`).

**Regra geral:** nenhum módulo cria tipo, detecção ou infraestrutura própria para um conceito que o `shared` já tem. Se o kernel não serve, mude o kernel (com teste) em vez de contornar no módulo. As convenções HTTP (`ApiV1Controller`, erros, paginação, ETag, idempotência) estão em `docs/platform/api.md`; as de banco, em `docs/platform/persistencia.md`.

## Tipos de valor

- **Dinheiro: `Money`** (`src/main/kotlin/com/zeny/hotel/shared/Money.kt:25`), BRL, `BigDecimal` com 2 casas; nunca `Double`/`Float` nem `BigDecimal` solto num DTO, entidade ou cálculo.
  - `Money.of("12.50")` é exato e recusa mais de 2 casas significativas (`"12.500"` passa, `"12.505"` não).
  - Arredondar só por `Money.round(...)` (`Money.kt:129`), a regra única (`Money.ROUNDING_MODE` = `HALF_EVEN`, `Money.kt:119`). `money * fator` e `money * percent` já passam por ela; `money * Int/Long` é exato.
  - Repartir só com `split(n)` ou `allocate(pesos)` (`Money.kt:62` e `:78`): método do maior resto, as partes somam exatamente o total. Nunca divida e arredonde parte a parte.
  - Coluna `numeric(14,2)`, `MoneyConverter` com `autoApply`; em JSON, string `"123.45"`. `Iterable<Money>.sum()` existe (`Money.kt:166`).
- **Percentual: `Percent`** (`src/main/kotlin/com/zeny/hotel/shared/Percent.kt:16`), pontos percentuais com 4 casas (`12.5` = 12,5%), coluna `numeric(7,4)`, string em JSON; `percent.of(money)` arredonda pela regra de `Money`.
- **Ids: `TypedId` e `UuidV7`** (`src/main/kotlin/com/zeny/hotel/shared/Ids.kt:25` e `:44`).
  - Cada agregado declara `@JvmInline value class XId(override val value: UUID) : TypedId` e gera com `UuidV7.generate()`; coluna `uuid`. O gerador é monotônico no processo: ids em ordem estrita de geração, inclusive na ordem do `uuid` do PostgreSQL, o que torna o id o desempate natural de cursor.
  - Na entidade o id fica desembrulhado e o Hibernate o mapeia direto: busque com `em.find(X::class.java, id.value)` e declare `JpaRepository<X, UUID>`.
  - Numa coleção (`Set<XId>`) ou tipo genérico, o id chega embrulhado: `@Convert` com uma subclasse de `TypedIdConverter` (`Ids.kt:35`). Sem ela, o contexto não sobe.
  - `UUID.isVersion7()` e `UUID.v7Instant()` validam e extraem o instante de um UUIDv7 vindo do cliente (ids offline).
- **Números legíveis: `DocumentNumber`** (`src/main/kotlin/com/zeny/hotel/shared/DocumentNumbers.kt`). `DocumentNumberGenerator.next(DocumentNumberType("R", "<módulo>.<sequence>"), ano)` devolve `R-2026-000123`.
  - O módulo cria a sequence na própria migração, qualificada com o schema; o ano vem da data operacional (`HotelApi`), nunca do relógio.
  - A sequência não reinicia por ano e tem buracos (rollback): **não serve para numeração fiscal** (`DocumentNumbers.kt:72`).
  - Prefixo de 1 a 5 letras maiúsculas, ano de 2000 a 9999; coluna `varchar` com conversor automático. Um `CHECK` de formato no banco deve repetir essa regra: um valor gravado por SQL fora dela faz a leitura dar 500 (`docs/platform/persistencia.md`).
- **Documentos fiscais e endereço:** `Cpf` e `Cnpj` (`src/main/kotlin/com/zeny/hotel/shared/TaxIds.kt:16` e `:70`; o CNPJ alfanumérico incluso) validam o dígito verificador e guardam só dígitos e letras (`varchar(11)`/`varchar(14)`, conversores automáticos). `Address` (`src/main/kotlin/com/zeny/hotel/shared/Address.kt:20`) é `@Embeddable`, endereço no Brasil com o código IBGE do município (7 dígitos, coerente com a UF; se o município existe, não é conferido). CPF a cifrar: grave `cpf.digits` numa coluna cifrada.
- **Número de cartão: `CardNumbers` e `@NoCardNumber`** (`src/main/kotlin/com/zeny/hotel/shared/CardNumbers.kt:26`, `src/main/kotlin/com/zeny/hotel/shared/NoCardNumber.kt:19`). `looksLikeCardNumber` é a regra da recusa e `mask` a do log (só os 4 últimos). Nenhum módulo cria detecção própria de PAN; tipo de domínio com dado de cartão chama a regra no `init`. A máscara do log está em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/logging/CardNumberLogMasking.kt` (não é API pública). Regra, custos e cobertura em `docs/ARCHITECTURE.md` §7 ("Erros").
- **Alcance guardável: `StorableRange`** (`src/main/kotlin/com/zeny/hotel/shared/StorableRange.kt:16`): o que o PostgreSQL e o pgjdbc guardam (`docs/ARCHITECTURE.md` §11). Use `StorableRange.startOfDay(data, fuso)` ao converter um período de datas em instantes para uma consulta: uma data válida no `date` pode passar do teto do `timestamptz`, e a consulta daria 500.
- **`@UnboundedInstant`** (`src/main/kotlin/com/zeny/hotel/shared/UnboundedInstant.kt:11`): tira um `Instant` do corpo da checagem de faixa, mantendo o formato. Só para o que a aplicação julga por regra própria (o `occurredAt` e o `deviceClock` do envelope offline); não use para fugir de um 400.
- **`@ExtensibleEnum`**: enum de resposta que cresce (`docs/platform/api.md`).

## Cifragem e segredos

Tudo sobre o mesmo anel de chaves (`EncryptionKeyRing`, `shared/infrastructure/crypto/`); o id da chave vai no valor, então a rotação é por anel. Interfaces em `src/main/kotlin/com/zeny/hotel/shared/FieldEncryption.kt`.

| Necessidade | Use | Formato | Não serve para |
|---|---|---|---|
| Coluna de texto sensível (credencial de integração, dado sensível da FNRH, número de documento) | `@Convert(converter = EncryptedStringConverter::class)` num `String` com coluna `text`, ou `FieldCipher` injetado (`FieldEncryption.kt:17`, `:149`) | `v1:<id da chave>:<base64url>`, nonce aleatório por valor | busca, índice, igualdade |
| Conteúdo binário (anexo, PDF da fila de impressão) | `ContentCipher` (`FieldEncryption.kt:46`), com dado associado de quem chama (o `files` usa o id do anexo: um conteúdo não decifra como outro) | `ZNC1` ‖ id ‖ nonce ‖ cifra ‖ tag, em memória | arquivo sem limite de tamanho |
| Token que o servidor emite e depois aceita (download, link) | `TokenSealer` (`FieldEncryption.kt:78`), chave derivada por HKDF por finalidade | `t1:<id da chave>:<base64url>` | — |
| Buscar por valor cifrado | `BlindIndex` (`FieldEncryption.kt:105`), HMAC-SHA256 com chave derivada por finalidade | id da chave + hash base64url (43 caracteres) em duas colunas ao lado da cifrada | valor curto de domínio pequeno |

- **Nunca use o `FieldCipher` para token** que o servidor emite e aceita: ele cifra colunas com texto escolhido pelo usuário, e um valor de coluna viraria token válido.
- **Índice cego:** normalize antes (dígitos, maiúsculas, tipo, país) e grave `compute(finalidade, valor)`; busque por `hash IN (:candidates)` com `candidates(finalidade, valor)` (um hash por chave do anel, a ativa primeiro), nunca lendo a coluna cifrada. Antes de retirar uma chave do anel, reindexe as linhas cujo id de chave não é `BlindIndex.activeKeyId` (modelo: `src/main/kotlin/com/zeny/hotel/guests/infrastructure/GuestDocumentRekeyJob.kt:43`). Único uso hoje: o documento do hóspede (`IdDocuments.INDEX_PURPOSE`, `src/main/kotlin/com/zeny/hotel/guests/domain/IdDocuments.kt:35`); `fnrh` e `reservations` buscam pela `GuestsApi.findByDocument`, nunca pelo índice.
- **Valor curto de domínio pequeno** (raça/cor, sim/não) não vai cifrado sozinho: o AES-GCM preserva o tamanho e o texto cifrado revela o valor. Junte os campos e complete até um tamanho fixo antes de cifrar (modelo: `src/main/kotlin/com/zeny/hotel/guests/domain/SensitiveGuestData.kt:35`).
- Falha ao decifrar é `FieldDecryptionException`.
- **Rotação:** só o documento do hóspede tem job que re-cifra e reindexa antes de a chave sair do anel; os demais valores cifrados ainda não (lista em `docs/ARCHITECTURE.md` §8.3). Uma coluna cifrada nova entra nessa lista na mesma mudança, senão retirar a chave antiga do anel a torna ilegível.

## Ator, autorização e auditoria

- **Ator corrente** (`src/main/kotlin/com/zeny/hotel/shared/Actors.kt`): `UserId` e `DeviceSessionId` são do kernel; todo módulo referencia usuário sem depender de `iam`. Injete `CurrentActor` e chame `current()` (sem token, `401 UNAUTHENTICATED`) ou `currentOrNull()`. A implementação (`iam`) lê o access token validado (`sub` e `sid`).
- **Sessão revogada:** a porta `DeviceSessionStatus.isRevoked(sessionId)` existe porque o access token de uma sessão revogada ainda vale até vencer; quem mantém conexão longa (SSE) confere. O evento `DeviceSessionsRevoked(userId, sessionIds)` sai na transação de toda revogação.
- **Autorização** (`src/main/kotlin/com/zeny/hotel/shared/Authorization.kt`, `Permissions.kt`, `Approvals.kt`): o módulo declara o catálogo num bean `ModulePermissions` e o caso de uso chama `Authorization.require`, `grantOrNull`, `scopeFilter`, `limit` ou `requireOrApproval` (aprovação de superior pelo cabeçalho `X-Approval-Token`). Regras em `docs/ARCHITECTURE.md` §8.2 e §6.3.
- **Auditoria** (`src/main/kotlin/com/zeny/hotel/shared/Auditing.kt`): `@Audited(action)` em todo caso de uso de escrita (regra ArchUnit, `docs/platform/estrutura-de-modulos.md`); a porta `AuditContext` descreve as entidades mudadas; `@AuditMasked` esconde um campo do retrato; `recordRejections` grava a recusa (exige `noRollbackFor`). Tabela só de inserção é declarada num bean `AppendOnlyTables` (`Auditing.kt:137`). Fluxo em `docs/ARCHITECTURE.md` §5.

## Tempo

- Injete `java.time.Clock` (bean UTC em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/time/ClockConfiguration.kt`) em vez de `Instant.now()`/`LocalDate.now()`; um teste fixa o tempo declarando o próprio bean `Clock` (`@ConditionalOnMissingBean`).
- A **data de negócio não sai do relógio**: vem da data operacional do `hotel` (`HotelApi`), que só avança no fechamento do dia. Para carimbar uma escrita financeira, `HotelApi.lockBusinessDate()` (`docs/ARCHITECTURE.md` §11).
- `LocalTime` em coluna `time` e `LocalDate` em `date`: o Hibernate os entrega ao driver como `java.time` (`hibernate.type.java_time_use_direct_jdbc`, `src/main/resources/application.yaml:79`). Sem isso, o `hibernate.jdbc.time_zone: UTC` deslocaria um `time` pelo fuso da JVM.

## Outras portas e infraestruturas do kernel

- **Tempo real** (`Realtime.kt`): o módulo declara um `RealtimeTopic` como bean e publica pelo `RealtimePublisher`; o boot recusa nome repetido ou permissão inexistente (`docs/ARCHITECTURE.md` §10).
- **Sincronização offline** (`OfflineSync.kt`): `OfflineChangeSource`, `OfflineTombstones`, `OfflineCommandHandler` e os códigos de `OfflineSyncCodes` (`docs/ARCHITECTURE.md` §9). Uma tabela sincronizável usa o gatilho `shared.mark_offline_change()` (`docs/platform/persistencia.md`).
- **Credenciais de serviço** (`ServiceCredentials.kt`): um cliente máquina-a-máquina implementa `ServiceCredentialRealm` com um prefixo exclusivo sob `/api/v1/` (`docs/platform/api.md`).
- **Jobs agendados** (`shared/infrastructure/scheduling/`): `@Scheduled` com `@SchedulerLock(name = ...)` de nome único (trava na hora do banco, `shared.shedlock`). Toda falha de job é logada pelo agendador do `shared` só com as classes da cadeia, sem mensagem; um `Future` avulso tem a falha engolida (use `submit(Callable)` se precisar do resultado). Detalhes em `docs/platform/eventos-e-jobs.md`.
- **Log de falha sem vazar dados:** `ExceptionClasses.chain(e)` (`src/main/kotlin/com/zeny/hotel/shared/ExceptionClasses.kt:11`) dá `A <- B <- C` só com as classes. Use-o ao logar exceção de banco, de assinatura ou de provedor; a mensagem pode trazer valores e nomes de tabela.
- **Outbox e eventos:** o *Event Publication Registry* do Modulith vive em `shared.event_publication`, com reprocessamento, expurgo e métricas em `shared/infrastructure/events/` (`docs/ARCHITECTURE.md` §5 e §13, `docs/platform/eventos-e-jobs.md`).

## Armadilhas

- `Money.of(BigDecimal)` com mais de 2 casas lança `IllegalArgumentException`, não `DomainException`: valide a entrada no DTO (o `Money` do corpo JSON já é recusado na leitura) ou arredonde antes com `Money.round` quando o cálculo é seu.
- Um id tipado num `Set`/`List` de entidade sem `TypedIdConverter` derruba o contexto na partida, não no teste do módulo.
- A sequence de `DocumentNumberType` precisa do nome qualificado (`schema.nome`); sem o schema, o construtor recusa.
- Cifrar duas vezes o mesmo texto dá valores diferentes: nunca compare nem indexe coluna cifrada; para isso existe o `BlindIndex`.
- `ContentCipher` trabalha em memória: só para conteúdo com limite de tamanho conhecido.
