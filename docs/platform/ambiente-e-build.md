# Ambiente e build

Profiles, banco e sessão, chaves, administrador inicial, variáveis de ambiente, Gradle (versões, lockfiles, checksums, scanner) e armadilhas do ambiente de desenvolvimento. Configuração em `src/main/resources/application.yaml`, build em `build.gradle.kts` e `gradle/`, persistência de plataforma em `src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/`.

Já documentado em outro lugar (não repetir aqui): os três papéis do banco e o modo do Flyway (`docs/ARCHITECTURE.md` §11 e §15.1, `README.md` "Banco de dados"); geração das chaves JWT e de cifragem e comandos do `docker/.env` (`README.md`); cada variável do compose (`docker/.env.example` e `docker/.env.prod.example`, comentados); implantação, backup e chaves fora do servidor (`docs/operacao/`).

## Profiles

- Só `local` e `prod`; **não há profile padrão**: sem `--spring.profiles.active` a aplicação sobe só com a configuração base, que exige todas as variáveis sem padrão (`ZENY_DB_*`, `ZENY_STORAGE_*`, chaves). O compose usa `prod` por padrão (`ZENY_PROFILE`); o override de produção fixa `prod`.
- Diferenças do `local` que pegam quem testa à mão (`application.yaml:553-590`):
  - migra no boot (`zeny.flyway.mode: migrate`, `:558`) com o dono `zeny`/`zeny`; o `prod` só valida;
  - expurgo dos dados sensíveis em `PURGE` (`:561`): um `bootRun` com o relógio ou dados antigos **apaga** raça/cor, deficiência e descrição de gênero; o `prod` nasce em `SIMULATE` (`:613`);
  - cartão TEF ligado (`:564`); no `prod` fica desligado;
  - `com.zeny.hotel: DEBUG` e log em texto; o `prod` loga ECS (`:604`), sem banner, sem springdoc e com `server.forward-headers-strategy: native` (`:589`).
- Testes: `src/test/resources/config/application.yaml` vale para **todo** contexto de teste (o Boot lê `classpath:/config/` depois da raiz) e adia os jobs agendados (detalhes em `docs/platform/testes.md`).

## Banco: sessão e partida

- Toda conexão do pool abre em UTC (`connection-init-sql`, `application.yaml:49`) e o Hibernate grava em UTC (`:74`); `LocalDate`/`LocalTime` vão ao driver como `java.time` (`:79`), senão um `time` seria deslocado pelo fuso da JVM. `open-in-view: false`, `ddl-auto: validate`: o schema é só do Flyway.
- Parâmetros de partida da sessão (`options` em `data-source-properties`, `application.yaml:66`): `lock_timeout=10s` e `idle_in_transaction_session_timeout=60s`. Sobrevivem a `RESET ALL`; um `SET LOCAL` vale por cima. Exceção: a transação de cada etapa do fechamento sobe o ocioso para 30 min (ARCHITECTURE §15.1). `55P03` vira `409 CONCURRENT_UPDATE` (§11).
  - O Flyway que **aplica** migrações (container `migrate`, ou `local` com `migrate`) usa conexão própria do dono e **não herda** o `options` (sem `lock_timeout` nem ocioso) nem o `SET TIME ZONE`; o `MigrationMain` desliga o `logServerErrorDetail` por conta própria (`MigrationMain.kt:143`), o Flyway do `local`, não. Em `validate`, o Flyway usa o pool e herda tudo (`ConcurrentUpdateApiTest` confere os dois lados).
  - Um pooler na frente do banco (PgBouncer em modo transação, proxy gerenciado) pode ignorar o `options`: os dois prazos sumiriam em silêncio. Hoje não há pooler e nenhum guarda de partida confere `SHOW lock_timeout`.
- `connection-timeout: 5000` (`:52`): com o banco fora, a readiness cai em ~5 s, dentro do timeout do `HEALTHCHECK` (10 s).
- `logServerErrorDetail: false` (`:57`): o DETAIL do PostgreSQL (valores da linha, "Key (login)=(…)") não entra na mensagem da exceção; `serverErrorMessage.constraint` continua legível.
- `DatabaseRoleGuard` (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/persistence/DatabaseRoleGuard.kt:29`, `ApplicationRunner` de maior precedência) recusa a partida se o papel da aplicação for superusuário ou tiver `CREATEROLE`/`CREATEDB`/`BYPASSRLS`; puder criar schema ou tabela temporária no banco; puder criar objeto num schema de módulo; for dono (ou membro do dono) de schema ou tabela de módulo; ou tiver `UPDATE` (inclusive de coluna), `DELETE` ou `TRUNCATE` numa tabela declarada por um bean `AppendOnlyTables` (`src/main/kotlin/com/zeny/hotel/shared/Auditing.kt:137`).
- `MigrationMain` (mesmo pacote) recusa dono superusuário (`MigrationMain.kt:85`) e aponta o README. Volume criado quando o dono era o superusuário: só recriar (`down -v` ou `docker rm -f zeny-db`); `REASSIGN OWNED` não resolve.
- **Trocar o nome do papel da aplicação** depois de migrado exige reconceder à mão: as migrações já aplicadas não rodam de novo com o `${app_role}` novo.
- Os scripts de `docker/postgres/initdb/` só rodam com o volume vazio. Banco para `bootRun` (o `db` do compose não publica porta): comando `docker run` no `README.md`, "Banco de dados".
- `springBoot.mainClass` está fixado (`build.gradle.kts:190`) porque há duas `main` (aplicação e `MigrationMain`); o `migrate` chama `MigrationMain` por `java -cp` (`docker/compose.yaml:109`).

## Chaves e administrador inicial

- `ZENY_JWT_KEYS`/`ZENY_JWT_ACTIVE_KEY_ID` e `ZENY_ENCRYPTION_KEYS`/`ZENY_ENCRYPTION_ACTIVE_KEY_ID` são obrigatórias em **todo** profile, inclusive `local`, sem padrão no código nem no YAML. JWT: RSA ≥ 2048 bits em PKCS#8 DER base64; o `openssl genpkey -outform DER` do OpenSSL 3 grava PKCS#1, por isso o comando do README passa por `pkcs8 -topk8`.
- Em desenvolvimento, guarde a chave de cifragem enquanto usar o mesmo banco: o que ela cifrou só se lê com ela.
- **Rotação JWT:** acrescente a chave nova, aponte a ativa para ela e retire a antiga só depois de 15 min (validade do access token).
- **Rotação da cifragem** (o mesmo anel deriva as chaves dos índices cegos, ARCHITECTURE §8.3):
  1. acrescente a chave nova e aponte `ZENY_ENCRYPTION_ACTIVE_KEY_ID` para ela (valores novos já saem nela; os antigos seguem legíveis e encontráveis);
  2. espere o `GuestDocumentRekeyJob` (`guests`, de hora em hora) re-cifrar e reindexar os documentos de hóspede: acabou quando `zeny_guests_documents_rekey_pending` é `0`, ou quando `SELECT count(*) FROM guests.guest_document WHERE number_index_key <> '<ativa>' OR left(number, length('v1:<ativa>:')) <> 'v1:<ativa>:'` dá zero;
  3. os demais valores cifrados **não têm job** (lista na ARCHITECTURE §8.3; inclui credenciais de provedores, configuração da FNRH, token de push, nome original e conteúdo de anexos sensíveis, token de cartão, conteúdo de impressão): enquanto existirem, a chave antiga não pode sair (`FieldCipher.isEncryptedWithActiveKey` diz qual valor ainda está nela). As respostas guardadas de `shared.idempotency_key` vencem sozinhas em 24 h;
  4. só então retire a chave antiga: um valor nela deixaria de decifrar, e um índice nela, de ser encontrado.
- Administrador inicial (`src/main/kotlin/com/zeny/hotel/iam/application/InitialAdmin.kt`): `ZENY_ADMIN_LOGIN`/`ZENY_ADMIN_PASSWORD` (12 a 128 caracteres) criam o admin só se **não houver nenhum usuário**, com troca de senha obrigatória. Sem usuários e sem elas, a aplicação não sobe (`:46`); com usuários, são ignoradas e a senha preenchida gera WARN (`:41`). Banco recriado = primeiro boot de novo (`docs/operacao/implantacao.md`).

## Variáveis de ambiente: armadilhas de binding

- **Chave de mapa por variável de ambiente perde a forma original:** o Spring minuscula a chave e tira `_` e `-`.
  - `zeny.payments.smart-pos.terminals` (apelido → id): o apelido chega minúsculo e o boot falha (o apelido exige `[A-Z0-9_-]`, `application.yaml:415-424`). Configure por arquivo ou `SPRING_APPLICATION_JSON`.
  - Provedores de pagamento: `ZENY_PAYMENTS_PROVIDERS_FAKEPSP_HOMOLOGATIONURL` liga a chave `fakepsp` (sem o `_` de `FAKE_PSP`), `ZENY_PAYMENTS_ALLOWFAKEPROVIDER`, `ZENY_PAYMENTS_PIXPROVIDER` (comentário em `application.yaml:349-358`).
  - PSP Pix do Itaú (M7 E09, ADR 0028): `ZENY_PAYMENTS_PIXPROVIDER=ITAU`; as URLs de API e de token por ambiente já vêm do `application.yaml` (`zeny.payments.providers.itau.*`, `zeny.payments.itau.*-token-url`). O certificado de cliente e a chave do mTLS vêm do SSL bundle `itau` (`zeny.payments.itau.ssl-bundle`), lido de arquivos montados como Docker secret: `SPRING_SSL_BUNDLE_PEM_ITAU_KEYSTORE_CERTIFICATE=file:/run/secrets/itau_pix_certificate` e `SPRING_SSL_BUNDLE_PEM_ITAU_KEYSTORE_PRIVATEKEY=file:/run/secrets/itau_pix_private_key` (o nome do bundle não tem `-` nem `_` justamente para sobreviver à variável). Sem o bundle, o `ITAU` responde `NOT_CONFIGURED` e não chama nada. O `clientId` e o segredo não vão a variável: entram pela API `PUT /api/v1/payment-providers/ITAU/settings`, cifrados no banco. O Itaú não tem webhook aqui: deixe `zeny.payments.pix.polling-enabled=true` (o boot recusa o contrário) e use `ZENY_PAYMENTS_PIX_MINCHECKDELAY=PT10S` com `ZENY_PAYMENTS_PIX_CHECKS_INTERVAL=PT10S`. Nenhum certificado ou chave fica no repositório: os testes geram os deles pelo `keytool` (`src/test/kotlin/com/zeny/hotel/payments/infrastructure/ItauTestServer.kt`).
- Compose: credenciais com `${VAR:?…}` param o `up`/`config` nomeando a variável; **nunca** rode `docker compose config` sem `-q` (imprime segredos). A senha SMTP vai entre aspas simples no `.env` (o Compose interpreta `$`), e o Alertmanager apara espaços das pontas.
- `ZENY_STORAGE_PUBLIC_ENDPOINT` entra na assinatura das URLs dos anexos comuns: com o proxy fora da porta 80, inclua a porta, senão a URL assinada dá 403.
- `docker/prod/preflight.sh docker/.env` recusa no `.env` de produção modo ≠ 600, segredo de desenvolvimento ou curto, CA interna, destino de backup de teste e qualquer `ZENY_PAYMENTS_*`/`ZENY_FNRH_*`; autoteste sem Docker em `docker/prod/test/preflight-selftest.sh`.

## Gradle: versões e dependências

- Versões só em `gradle/libs.versions.toml`; nunca versão literal no `build.gradle.kts`. BOMs (Spring Boot, Modulith, AWS SDK) entram como `platform(...)` nativo, **sem** o plugin `io.spring.dependency-management`: propriedades de versão do BOM do Boot (`tomcat.version` etc.) não têm efeito. Para fixar uma versão, use restrição (`constraints`) ou outra plataforma.
- detekt na linha 2.0 alpha (única que entende Kotlin 2.4), sobre os padrões, config em `config/detekt/detekt.yml`; ktlint `ktlint_official` com 120 colunas (`.editorconfig`).
- Heap: `gradle.properties` fixa `org.gradle.jvmargs=-Xmx2g` (o compilador Kotlin roda no daemon; com 512 MB o `compileKotlin` do zero dá OOM). O `.dockerignore` não leva o `gradle.properties`, por isso a imagem repete o heap no `GRADLE_OPTS` (`docker/Dockerfile:23`).

### Lockfiles estritos

- `dependencyLocking { lockAllConfigurations(); lockMode = STRICT }` no projeto e no `buildscript` (`build.gradle.kts:7-10`, `:89-92`). Arquivos: `gradle.lockfile` (todas as configurações, inclusive detekt, ktlint, kover e o compilador), `buildscript-gradle.lockfile` (plugins) e `settings-gradle.lockfile` (só `empty=…`, versionado para a regeneração não sujar a árvore). Nunca edite à mão.
- Falham o build: versão maior que a travada, dependência nova fora do lockfile, configuração sem lock state. **Versão menor no catálogo é ignorada em silêncio** (a travada vira `strictly`); quem pega é o passo da CI que regrava e faz `git diff --exit-code` (`.github/workflows/ci.yml:59-65`).
- Convenção: toda mudança de catálogo ou plugin regrava, **no mesmo commit**: `./gradlew dependencies --write-locks` e os checksums (abaixo). Revisores conferem catálogo, `build.gradle.kts`, lockfiles e `verification-metadata.xml` juntos.

### Checksums

- `gradle/verification-metadata.xml`: sha256 de cada artefato, sem PGP; só `-sources.jar` e `-javadoc.jar` são confiados sem checagem. A imagem também verifica (o contexto leva `gradle/`).
- Regerar em **home limpa**: `GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --write-verification-metadata sha256 help`. Com cache quente faltam `.module`/`.pom` e só o `docker build` quebra.
- Revise o diff: entrada nova = artefato novo; **sha256 diferente para a mesma versão é alerta**, não atualização; o modo de escrita não remove entradas velhas. Testar uma versão antiga localmente falha na verificação (esperado).

### Restrições de versão (pisos de segurança)

Cada uma tem no catálogo o motivo, os advisories e a condição de saída; numa subida do Boot, do kover, do springdoc ou do ktlint, confira se ainda é preciso.

| Restrição | Onde | Sai quando |
|---|---|---|
| Jackson 2 2.22.4 (`jackson2-bom`) | `implementation(platform(...))`, `build.gradle.kts:100` | springdoc ou BOM do Boot trouxer ≥ 2.22.3 |
| OpenTelemetry 1.67.0 (`opentelemetry-bom`) | plataforma, `:102` (alinha toda a família) | Boot trouxer ≥ 1.67.0 |
| freemarker 2.3.35 | `buildscript` `constraints`, `:15` (vem do kover) | kover trouxer ≥ 2.3.35 |
| commons-lang3 3.20.0 | `buildscript` `constraints`, `:21` (vem do plugin do Boot) | plugin trouxer ≥ 3.18.0 |
| logback 1.5.38 (core e classic juntos) | configuração `ktlint`, `:288-297` | ktlint-cli trouxer ≥ 1.5.34 |

- A restrição é piso: uma que sobrou depois do BOM passar dela não falha nada; **removê-la** sim (o lockfile volta à versão vulnerável e a CI acusa). `TracingPropagationTest` tem guarda de versão do OpenTelemetry em runtime (exige ≥ 1.67.0 e família alinhada).
- O acessor `libs` funciona dentro do `buildscript {}`.

### Scanner de vulnerabilidades

- `osv-scanner scan source --config osv-scanner.toml -L gradle.lockfile -L buildscript-gradle.lockfile` (o mesmo da CI). Use `-L` explícito: o osv-scanner não tem extrator para o `settings-gradle.lockfile`.
- Exceção só como `[[IgnoredVulns]]` com `id`, `reason` (quem aceitou e por quê) e `ignoreUntil` em `osv-scanner.toml`; hoje não há nenhuma. O arquivo é carregado sozinho quando está ao lado dos lockfiles.
- Dentro de um worktree em `.worktrees/` ou `.claude/worktrees/`, `scan source -r .` não vê os lockfiles (o `.gitignore` do checkout principal ignora a pasta): use `-L` ou rode numa cópia (`git archive`).
- Imagens Docker não são varridas pela CI; ao trocar a tag de uma imagem de terceiros, varra-a à mão (um falso positivo conhecido: `prom/prometheus` aparece como pseudo-versão `0.0.0-…+dirty`).

## Ambiente local (WSL e máquina de desenvolvimento)

- Docker é obrigatório para `build`/`test`. No WSL com Docker Desktop, confira `docker info` antes; sem `/mnt/wsl/docker-desktop` o `docker` do WSL não existe. Falha intermitente do Testcontainers (`RyukResourceReaper`, conexão recusada) costuma ser o Docker indisponível: repita antes de investigar.
- **DNS lento do WSL:** com `search` contendo um IP (ex.: `search Home 8.8.8.8` no `resolv.conf`), recusar um nome inexistente leva ~40 s, e testes com host `.invalid` e prazo curto falham (`SerproFnrhGatewayAttackTest`). Contorno só no processo: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" ./gradlew --no-daemon build`. A correção é o resolvedor da distro.
- **Relógio:** com `systemd-timesyncd` ligado no WSL, o relógio salta dezenas de segundos (NTP contra a hora do Windows) e os testes de prazo do `endofday` e o ShedLock (`usingDbTime`, `SchedulingConfiguration.kt:37`) caem em cascata. Mantenha-o desligado (`sudo systemctl disable --now systemd-timesyncd`).
- **Memória:** um Gradle com Testcontainers por vez (mais o daemon do Kotlin); dois builds completos simultâneos (este repositório e o front) já derrubaram sessões. Antes de execução longa, `free -g` e confira se há outro `./gradlew` ou `docker build`.
- **Nunca rode `./gradlew --stop`:** derruba os daemons de outras sessões do usuário.
- O `./gradlew build` completo leva de ~25 a ~55 min nesta classe de máquina (mais com outra sessão ativa): use limite de tempo ≥ 45 min (`timeout 3600`).
- Laço `while pgrep -f '<trecho de comando>'` nunca termina: o padrão casa com a linha do próprio laço.
- `./gradlew ktlintFormat` converte escapes `\uXXXX` de literais em caractere cru; para caractere invisível em teste use `0x200B.toChar()` (ou equivalente) em vez do escape.
