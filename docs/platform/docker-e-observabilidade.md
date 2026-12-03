# Docker, observabilidade e CI

Imagem, composições do Docker, logs, métricas, alertas, tracing e a CI. Arquivos em `docker/`, `.github/workflows/`, `.github/scripts/`; observabilidade da aplicação em `src/main/resources/application.yaml` (`management`, `logging`) e `src/main/kotlin/com/zeny/hotel/shared/infrastructure/`.

Já documentado em outro lugar: topologia, override de produção, migrações no `migrate`, backup e decisões de alertas (`docs/ARCHITECTURE.md` §15 e §16); procedimento de implantação, atualização, rollback, alertas por e-mail, monitor externo e limpeza depois do ensaio geral (`docs/operacao/implantacao.md`); backup, restauração e chaves fora do servidor (`docs/operacao/backup-e-restauracao.md`); roteiros de gate (`docker/gate/README.md`); uso do compose de desenvolvimento (`README.md`).

## Imagem (`docker/Dockerfile`)

- O `.dockerignore` da raiz é **lista de permissão**: só `gradlew`, `gradle/`, os dois `*.gradle.kts`, `gradle.lockfile`, `buildscript-gradle.lockfile` e `src/main/`. Arquivo novo necessário ao `bootJar` precisa entrar nela, senão a imagem falha (ou compila diferente) só no `docker build`.
- Os lockfiles são copiados antes do `./gradlew --version` (`Dockerfile:29`): sem eles o `COPY` falha; defasados, o modo estrito falha. O cache de dependências do BuildKit é refeito quando o catálogo ou um lockfile muda. Os checksums (`gradle/verification-metadata.xml`) também valem no build da imagem.
- O heap do Gradle vem de `GRADLE_OPTS` (`Dockerfile:23`), porque o `gradle.properties` não entra no contexto. Construir na VPS pede ≥ 4 GB de RAM.
- Opções da JVM só no `ENTRYPOINT` (`Dockerfile:64`): **não use `JAVA_TOOL_OPTIONS` nem `JDK_JAVA_OPTIONS`**, que fazem a JVM escrever "Picked up…" fora do JSON do log. Para mudar, sobrescreva o entrypoint (o `migrate` faz isso, `docker/compose.yaml:109`).
- A imagem não define profile nem segredo; roda como `zeny` (10001), arquivos do root só leitura, `HEALTHCHECK` na readiness com `wget`.
- O openhtmltopdf (PDF do `printing`) é **LGPL-2.1+**: se a imagem for distribuída a terceiros, é preciso avisar a licença e permitir trocar a biblioteca (o fat jar a mantém como jar separado). O aviso foi decidido pelo usuário para a documentação de implantação e ainda não está em `docs/operacao/`.

## Composição (`docker/compose.yaml` e `docker/compose.prod.yaml`)

- Projeto `name: zeny`; volumes `zeny_<nome>`. O projeto `zeny` é o do usuário: harnesses e gates rodam sempre em projeto próprio e recusam `zeny`.
- Invariantes que os testes de composição (`docker/prod/run-tls-test.sh`) conferem e uma mudança não pode quebrar:
  - só o `proxy` publica porta (80 e 443 em produção, por `ports: !override`, que exige Compose ≥ 2.24.4; em desenvolvimento `127.0.0.1:80`);
  - a `api` nunca recebe `ZENY_DB_MIGRATION_*` nem `ZENY_DB_ADMIN_*`; só o `migrate` recebe o dono, e só `db`, `backup` e a restauração recebem o superusuário;
  - o `alertmanager` fica só na rede `alerting`, com o `prometheus`: a `api` não o alcança;
  - nenhuma credencial tem valor padrão (`${VAR:?…}`); só os destinos de desenvolvimento têm padrão.
- O `migrate` usa a imagem da `api` com `pull_policy: never`; a `api` espera `migrate` com `service_completed_successfully`. Atualização em produção: migrar primeiro (`$DC run --rm --no-deps migrate`), porque `up -d` recria a `api` nova antes de esperar o `migrate`.
- **Bind mount de arquivo único fica no inode antigo** depois de `git checkout`: `proxy`, `storage-mirror`, `storage-init`, `prometheus` e `alertmanager` precisam de `up -d --no-build --force-recreate` depois de trocar de commit (o Compose não olha o conteúdo dos arquivos montados). Sempre `--no-build` na VPS: sem ele, uma tag ausente é reconstruída da árvore atual com o nome antigo.
- `db`: `log_error_verbosity=terse` e `log_min_error_statement=panic` (`compose.yaml:140` e `:142`), para o log do servidor não levar DETAIL nem o STATEMENT com parâmetros. Imagem própria `zeny-postgres` (`docker/postgres/Dockerfile`, `postgres:18` + pgBackRest fixado por versão do PGDG).
- MinIO pela imagem comunitária `pgsty/minio` (a `minio/minio` deixou de ser publicada). A tag do compose e a do `MinioContainer` dos testes (`src/test/kotlin/com/zeny/hotel/testsupport/MinioContainer.kt:23`) andam juntas. O `storage-init` (`docker/storage/init-storage.sh`, o mesmo dos testes) é idempotente e recusa bucket chamado `api` ou `actuator` (colidiria com as rotas do proxy).
- Imagens de terceiros fixadas por tag (não por digest), exceto o WireMock do gate. Troca de tag de `prom/*`, `caddy`, `pgsty/minio`: varra a imagem nova à mão.

### Proxy (Caddy)

- Rotas num só arquivo, `docker/caddy/routes.caddy`, importado pelo `Caddyfile` local (HTTP) e pelo `Caddyfile.prod` (HTTPS). Regras:
  - `/actuator/prometheus` responde 404 (o Prometheus raspa `http://api:8080` na rede interna);
  - ao MinIO só vai a URL pré-assinada de objeto: `GET`/`HEAD`, `/<bucket>/<chave não vazia>`, `X-Amz-Signature` na query e **sem** `Authorization`, com o `Host` original (a assinatura SigV4 o inclui). Listagem, raiz do bucket e assinatura por cabeçalho caem na `api` (401). Anexo sensível nunca passa por aqui: a `api` o decifra;
  - `/api/v1/stream` (SSE) com `flush_interval -1`, sem tempo limite no proxy;
  - a rota geral manda `X-Forwarded-Port {http.request.port}`: o Caddy manda `X-Forwarded-Host` com porta mas não `X-Forwarded-Port`, e sem ele o `RemoteIpValve` montava a URL do anexo sensível sem a porta.
- Produção: o `prod` usa `server.forward-headers-strategy: native` (confia nos `X-Forwarded-*` só de IP privado), o que depende de o Caddy **sobrescrever** os cabeçalhos do cliente (padrão sem `trusted_proxies`). Não configure `trusted_proxies` no Caddy sem rever isso.
- O HSTS é só do Caddy (`max-age` de 1 ano, sem `includeSubDomains` nem `preload`); o do Spring Security está desligado nas duas cadeias (`SecurityConfiguration.kt:93` e `:165`, `proxyOwnsHsts`), senão sairiam dois cabeçalhos, um com `includeSubDomains` (`HstsOwnedByProxyTest`). HTTP/3 desligado (nenhuma porta UDP).
- Log de acesso em JSON, sem query string (a busca de hóspede leva nome e e-mail nela; a URL pré-assinada leva a assinatura) e sem cabeçalhos; o mesmo filtro vale para `http.log.error` e para o log do `reverse_proxy`. A aplicação não tem log de acesso do Tomcat.

## Actuator e health

- Só `GET /actuator/health/liveness`, `/actuator/health/readiness` e `/actuator/prometheus` existem na web, abertos e sem detalhes (`{"status":"UP"}`); os demais endpoints nem são criados (`management.endpoints.access.default: none`), e o `/actuator/health` agregado cai no `denyAll`. Abrir outro exige mudar `application.yaml`, a `SecurityConfiguration` e o `ActuatorExposureTest` juntos.
- A readiness inclui o banco (`db`); a liveness, não (banco fora não é motivo para reiniciar). Integrações (FNRH, pagamentos, impressão) **não** têm `HealthIndicator`: a saúde delas sai por endpoint de status e métricas, e a readiness não depende de provedor externo.

## Logs

- `prod`: ECS em JSON, uma linha por evento, com `traceId`/`spanId` e, nas requisições autenticadas, `userId` e `deviceSessionId` do MDC (`ActorMdcFilter`, `src/main/kotlin/com/zeny/hotel/shared/web/ActorLogging.kt:20`; só ids, nunca login ou token). `local`: texto com os mesmos campos em `logging.pattern.correlation`.
- **Chave de MDC nunca usa raiz reservada do ECS** (`service`, `process`, ou com esses prefixos e ponto): o escritor ECS do Boot falha e a linha de log some. As chaves atuais não colidem; não há teste de produção que pegue uma chave nova.
- PAN mascarado no log estruturado e no texto (`CardNumberJsonMembersCustomizer` em `logging.structured.json.customizer`; `CardNumberLogMaskingInstaller` e `ShedLockLogFilterInstaller` registrados em `src/main/resources/META-INF/spring.factories`). Sem `logback-spring.xml`: ele faria perder o ECS do Boot. Custos aceitos na ARCHITECTURE §16. Um UUID que passa no Luhn sai mascarado (efeito colateral conhecido).
- **Mensagem do banco fora do log:** além do DETAIL (driver e `db`), a mensagem do JDBC ainda pode trazer valores. Jobs, agendador, tratador do `409`, FCM e ShedLock logam só a cadeia de classes (`src/main/kotlin/com/zeny/hotel/shared/ExceptionClasses.kt:19`); o logger do ShedLock tem um filtro que descarta só os eventos com exceção. `org.hibernate.orm.jdbc.error` fica em `ERROR` (registraria cada `SQLException` em WARN).
  - Ainda logam a exceção inteira (texto do PostgreSQL sem o DETAIL): `src/main/kotlin/com/zeny/hotel/shared/application/sync/OfflineCommands.kt:305` (`COMMAND_FAILED`, mais frequente com o `lock_timeout`), `src/main/kotlin/com/zeny/hotel/shared/web/IdempotencyFilter.kt:202` e `:217`, e o caminho 500 de `src/main/kotlin/com/zeny/hotel/shared/web/ApiExceptionHandler.kt:99` e `:205`. Código novo segue o padrão das classes, não estes.
- Log de teste: a prova "o log não contém dado sensível" usa `messagesOf` (`docs/platform/testes.md`).

## Métricas

- Micrometer no formato Prometheus, com a tag `application`. Técnicas (JVM, HTTP, Hikari) vêm do Boot.
- Métrica nova de módulo: um `MeterBinder` em `infrastructure`, nome `zeny.<módulo>.<coisa>` (vira `zeny_<módulo>_<coisa>` no Prometheus). Regras do padrão (`OutboxMetrics`, `EndOfDayMetrics`):
  - leitura do banco que falha dá `NaN`, com log só da classe da exceção, e **nunca derruba a raspagem**; gauge caro é recalculado num intervalo (`zeny.events.metrics.refresh-interval`, 30 s), não a cada raspagem;
  - antes de o hotel existir (banco novo, primeiro boot) a ausência de dado não é falha: `NaN` sem WARN (os gates exigem log limpo);
  - nada de dado pessoal em tag: só contagens, durações e nomes técnicos.
- Famílias: `zeny_outbox_*`, `zeny_realtime_connections`, `zeny_endofday_*`, `zeny_guests_documents_rekey_pending`, `zeny_guests_sensitive_data_purge_*`, `zeny_api_concurrent_updates_total`, `zeny_fnrh_*`, `zeny_printing_jobs`, `zeny_payments_provider_*`; o `backup` expõe `zeny_backup_*` em `backup:9188` (coletor em shell, `docker/postgres/backup-metrics.sh`). FNRH, impressão e pagamentos **não** têm regra no Prometheus: as falhas da FNRH e dos pagamentos avisam pelo `notifications` (aviso interno); a fila de impressão não avisa ninguém.

## Alertas

- Regras em `docker/prometheus/alerts.yaml` (grupos `zeny-outbox`, `zeny-end-of-day`, `zeny-backup`, `zeny-api`, `zeny-guests`), avaliadas pelo `prometheus` e entregues por e-mail pelo `alertmanager`. Rótulos e anotações sem dado pessoal.
- Regra nova: acrescente o teste de unidade em `docker/prometheus/test/alerts-test.yaml` e rode `docker/prometheus/test/run-rules-test.sh` (`promtool check rules` + `test rules`).
- `ZenyBackupMetricsStale` aparece duas vezes, distinguido pelo rótulo `cause` (`collection_stalled`, `read_failing`): não "corrija" a duplicata.
- Configuração do Alertmanager é gerada na partida (`docker/alertmanager/alertmanager-entrypoint.sh`), porque ele não expande variáveis: o entrypoint recusa valor com aspas, quebra de linha, `#` ou `{{` e grava a senha SMTP só num tmpfs de modo 600. Fora do override de produção, sem `ZENY_ALERT_EMAIL_TO` ele sobe sem entrega (só desenvolvimento).
- Entrega de ponta a ponta: `docker/alertmanager/run-alert-test.sh` (compose isolado com Mailpit; recusa rodar entre 00:00 e 01:15 de São Paulo, porque o cenário do fechamento cairia no dia anterior). A autenticação SMTP real só se prova pelo alerta de teste na VPS.

## Tracing

- Ponte OpenTelemetry do Micrometer, sem exportador: aceita e propaga `traceparent` W3C e põe `traceId`/`spanId` no MDC. A família `io.opentelemetry` precisa ficar ≥ 1.67.0 (o `tracestate` hostil é alcançável sem autenticação; `TracingPropagationTest` e `TracingPropagationAttackTest` guardam versão e propagação). O `traceId` que o cliente manda sai sem máscara no ECS.
- Lacuna: o caminho real do Boot (filtro de observação e MDC nos logs) não tem teste de integração.

## CI (`.github/workflows/`)

- `ci.yml`: push na `main` e todo PR; três jobs em paralelo, nenhum passo ignora falha.
  - `build` (timeout de 30 min): JDK 25, cache do Gradle gravado só pela `main`, passo "Lockfiles em dia com o catálogo" (`--write-locks` + `git diff --exit-code` + `git status --porcelain`, dentro de `if` para a mensagem `::error::` sair sob `bash -e`), `./gradlew build` e `checkOpenApi`; artefatos `spring-modulith-docs`, `openapi` e, em falha, `test-reports`.
  - `api-compatibility`: `.github/scripts/check-api-breaking.sh <base>` (oasdiff, nível `ERR` em `/api/v1`). Base: num PR, a ponta da branch de destino; num push, `github.event.before` e, se faltar, for zeros ou não existir, `HEAD~1`, nunca o próprio `HEAD`. Exceção decidida pelo usuário: remover endpoint v1 que já estava `deprecated` na base (com `x-sunset`, só depois da data).
  - `image`: Buildx sem push, cache `gha`.
- `dependency-scan.yml`: osv-scanner 2.7.1 baixado do release com sha256 conferido (`sha256sum --check --strict`); push na `main`, PR, toda segunda 09:00 UTC e `workflow_dispatch`. Atualizar o scanner: versão e sha256 juntos. O GitHub desliga agendamento de repositório sem atividade por 60 dias.
- Actions fixadas por SHA com a versão em comentário; o Dependabot (`.github/dependabot.yml`) abre um PR mensal agrupado só das actions. Numa troca manual, SHA e comentário juntos. Nenhum segredo; `permissions: contents: read`; `persist-credentials: false`.
- **Push direto na `main` não é bloqueado:** a CI só fica vermelha depois. Antes de cada push: `./gradlew build` e `.github/scripts/check-api-breaking.sh`.
- Validar workflow: `docker run --rm -v "$PWD:/repo" -w /repo rhysd/actionlint:1.7.12 .github/workflows/ci.yml`.
- Risco: o `build` local leva 25 a 55 min; o timeout de 30 min do job pode estourar no runner do GitHub. Confira a duração real nos primeiros runs.

## Harnesses locais com Docker

| Script | O que prova |
|---|---|
| `docker/gate/run-gate.sh <workdir> <porta> [projeto] [m5\|m6]` | roteiro ponta a ponta de um marco, com WireMock no papel da FNRH (`docker/gate/README.md`) |
| `docker/prod/run-tls-test.sh` | composição de produção com a CA interna do Caddy, smoke, portas, ausência de query string e de credenciais do dono na `api` |
| `docker/backup/run-backup-test.sh <workdir> <porta> [projeto]` | base, WAL, espelho e restauração em ponto no tempo num segundo projeto |
| `docker/alertmanager/run-alert-test.sh` | alerta real chegando ao Mailpit |

- Regras comuns: workdir fora do repositório; projeto próprio (nunca `zeny`); `down -v --remove-orphans` por `trap` no fim, também em falha; segredos sorteados em arquivo de modo 600, nunca em argumento nem na saída; `config -q`, nunca sem `-q`. Um `docker build` ou Gradle pesado por vez.
- Rode antes os autotestes sem Docker: `docker/gate/lib-selftest.sh`, `docker/gate/test/*.sh`, `docker/prod/test/preflight-selftest.sh`, `docker/backup/test/*.sh`, `docker/alertmanager/test/*.sh`.
- Gate: o roteiro só roda em banco novo (troca a senha do admin). Exige 0 `ERROR` no log da `api` e reprova WARN fora de `WARN_ALLOWED` e linha fora do JSON fora de `NON_JSON_ALLOWED` (`docker/gate/lib-roteiro.sh:565` e `:579`); a varredura de segredos procura o valor cru e as formas escapadas pelo encoder JSON. Os WARN esperados (PDFBox "Using fallback font", queda simulada da FNRH) estão no `docker/gate/README.md`. `run-gate.sh` aceita só `m5` e `m6`; um roteiro novo entra na lista do script.
- `ensure_tokens` não pode fazer login em subshell: chame `poll`/`await_*` no nível de topo e leia o `GOT`.

## Pendências conhecidas

- Aviso da LGPL do openhtmltopdf na documentação de implantação (acima).
- Re-cifragem dos valores sem job na rotação de chave (ARCHITECTURE §8.3, risco aceito em `docs/operacao/implantacao.md`).
- Comentários desatualizados: `docker/compose.yaml:18` ainda diz que o TLS público fica para depois (já existe no override) e `docker/compose.prod.yaml:1` cita "D2" (a decisão de hospedagem é a D20).
