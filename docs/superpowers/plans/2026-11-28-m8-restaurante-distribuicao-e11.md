# M8 E11 — Ambiente de produção na nuvem (VPS) — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** deixar pronto o ambiente de produção da VPS (D2) para a inauguração de 03/12: override do compose com o Caddy em HTTPS por Let's Encrypt e o SSE pelo proxy, segredos só no host, integrações não homologadas desligadas no `prod`, `idle_in_transaction_session_timeout` nas sessões da aplicação, backup e espelho da E10 apontáveis para o S3 da nuvem, smoke test por TLS e os documentos de implantação e do checklist mínimo de inauguração.

**Architecture:** nenhuma peça nova de runtime: o `proxy` (Caddy) já existe e ganha, só no override `docker/compose.prod.yaml`, um Caddyfile de produção com o domínio do hotel e TLS automático; as rotas do proxy (métricas 404, URLs pré-assinadas do MinIO, SSE sem buffer, resto para a `api`) passam a um trecho único importado pelo Caddyfile local e pelo de produção. O ambiente de produção é `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml up -d`, com o `docker/.env` do host (modo 600) como única fonte de segredos. Um harness local sobe a mesma composição com a CA interna do Caddy, num projeto Compose próprio, e roda o smoke test e as conferências de log e de portas. A ARCHITECTURE §15.2 e §18 e a SPEC §10 (Q-06) passam a registrar a D2 (VPS na nuvem).

**Tech Stack:** Docker Compose v2 (≥ 2.24, para `!override`), Caddy 2.11 (`caddy:2.11-alpine`, já no compose), PostgreSQL 18, Spring Boot 4.1 (Kotlin 2.4, JDK 25), bash/sh com `curl`/`jq`/`openssl`; reaproveita `docker/gate/gate-env.sh` e `docker/gate/lib-roteiro.sh`.

**Spec:** seção "E11 — Ambiente de produção na nuvem (VPS)" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace), com o handoff da E10 (mesmo arquivo), a seção "Recorte de inauguração (03/12/2026)" e as "Notas herdadas do M2"; SPEC §7 (RNF-08) e §10 (Q-06); ARCHITECTURE §15.1–§15.3, §16 e §18; notas do brain `ZenyHotelManager - Docker, observabilidade e CI`, `ZenyHotelManager - Ambiente, banco, chaves e build`, `ZenyHotelManager - Tempo real (SSE)` e `ZenyHotelManager - Sincronização offline` ("Cursor sem perda").

**Riscos:** dado pessoal ou segredo (segredos da composição de produção, logs de acesso com a query string da busca de hóspedes por nome e e-mail e com a assinatura das URLs pré-assinadas, credenciais do destino do backup); autenticação ou autorização (superfície pública na VPS: portas, Swagger, `/v3/api-docs`, actuator, MinIO pelo proxy, SSE autenticado).

## Global Constraints

- Nenhum segredo no repositório nem no override: credenciais, chaves (`ZENY_ENCRYPTION_*`, `ZENY_JWT_*`), senhas do banco e do MinIO, `ZENY_BACKUP_*` secretas e `ZENY_FCM_CREDENTIALS` vêm só do `docker/.env` do host (ignorado pelo Git), com `${VAR:?…}` nas obrigatórias.
- Na VPS só ficam publicadas as portas 80/tcp e 443/tcp, ambas do `proxy`; `api`, `db`, `storage` e os serviços do backup ficam sem porta publicada; o SSH é do usuário, fora do compose.
- No profile `prod`: nenhum provedor falso (`zeny.payments.allow-fake-provider: false`), `pix-provider` e `card-provider` vazios, TEF desligado, FNRH não configurada (as submissões ficam paradas como sem integração configurada), Swagger UI e `/v3/api-docs` desligados, actuator só com liveness, readiness e prometheus (o proxy responde 404 ao prometheus).
- Log de acesso sem query string, no proxy e na aplicação (nota herdada do M3 E01, decisão do usuário em 2026-10-16); sem `Authorization` nem `Cookie` no log.
- SSE (`/api/v1/stream`) pelo proxy com TLS: `flush_interval -1`, sem tempo limite do proxy na conexão longa (a `api` a encerra no vencimento do access token; heartbeat de 15 s do M2).
- `idle_in_transaction_session_timeout` definido nas sessões da aplicação (nota `ZenyHotelManager - Sincronização offline`, "Cursor sem perda").
- O comportamento do `docker/compose.yaml` sem o override (desenvolvimento, gate do M5/M6, teste de backup da E10) não muda: o Caddyfile local adaptado (`caddy adapt`) dá o mesmo JSON de antes; um `docker/.env` existente continua válido sem variável nova obrigatória.
- Migrações continuam aplicadas pela `api` (dívida da E14); a `api` ainda recebe `ZENY_DB_MIGRATION_*` (risco aceito do recorte).
- Scripts: segredos só em variáveis e arquivos temporários modo 600, nunca em argumentos nem na saída; `docker compose config` só com `-q` ou filtrado por `jq` sem imprimir valores; todo projeto de teste derrubado por `trap` com `down -v --remove-orphans`; recusa do projeto `zeny` do usuário.
- Documentação e mensagens em pt-BR; nomes de variáveis, serviços e código em inglês (D17). Sem `DELETE` no contrato; `api/openapi.yaml` não muda nesta etapa.
- Comandos com limite de tempo (`timeout`) e sem laço de espera sem prazo; um build pesado por vez (nunca `./gradlew --stop`).

## Review Focus

- Override que soma em vez de substituir: a lista `ports` do `proxy` no override precisa de `!override`, senão a VPS publica também `127.0.0.1:80` da base e o harness não enxerga a diferença (Task 2 confere as portas da composição de produção sem o arquivo de teste).
- Query string vazando por outro caminho do log: busca de hóspede (`/api/v1/guests?name=…&email=…`), URL pré-assinada do MinIO (`X-Amz-Signature`) e o SSE; o harness procura o marcador nos logs de todos os serviços (Task 2).
- Variável de teste chegando à produção: CA interna do Caddy, staging do Let's Encrypt, profile `backup-target-local` ou CA do `backup-target` num `.env` de produção (Task 3, `preflight.sh`).
- `.env` de produção com chave de integração que liga provedor (`ZENY_PAYMENTS_*`, `ZENY_FNRH_*URL`) sem efeito visível: a composição de produção só passa à `api` as chaves da lista fixada (Task 2).
- Transação ociosa legítima derrubada pelo `idle_in_transaction_session_timeout` (chamada externa dentro de `@Transactional`, long-poll do agente de impressão); o valor fica acima do maior prazo externo e a Task 1 confere os fluxos.

## Revisão de arquitetura

(pendente: preenchida pelo orquestrador antes da execução)

### Task 1: Sessões da aplicação e configuração do profile `prod`

**Objetivo:** toda conexão do pool da aplicação abre com `idle_in_transaction_session_timeout` definido (além do `lock_timeout` de 10 s), e um teste confere, sem subir contexto, que o profile `prod` resolve as integrações desligadas e a superfície pública fechada.

**Áreas tocadas:** `src/main/resources/application.yaml` (`spring.datasource.hikari.data-source-properties.options`), testes em `src/test/kotlin/com/zeny/hotel/shared/` (persistência e configuração).

**Tamanho:** ~30 min; 1 arquivo de produção.

**Depende de:** nenhuma.

**Decisões fixadas:**

- Valor `idle_in_transaction_session_timeout=60s`, como parâmetro de partida na mesma `options` do `lock_timeout` (`"-c lock_timeout=10s -c idle_in_transaction_session_timeout=60s"`): vale em todos os profiles e nos testes; não vai ao `command` do `db` (sessões do pgBackRest, do Flyway e de manutenção manual ficam de fora). Antes de fixar, conferir que nenhum fluxo deixa transação aberta ociosa por mais de 60 s (chamadas HTTP da FNRH e de `payments` dentro de `@Transactional`, long-poll do `printing` de 30 s); achando um, registrar no relatório e propor o valor, sem mudar o fluxo.
- O teste do profile carrega o `application.yaml` pelo mecanismo de config data do Spring Boot com o profile `prod` ativo, num ambiente **sem** as fontes de variáveis de ambiente e de propriedades do sistema (o resultado não depende da máquina) e confere: `zeny.payments.allow-fake-provider` = `false`; `zeny.payments.pix-provider` e `card-provider` vazios; `zeny.payments.tef.enabled` = `false`; nenhuma propriedade `zeny.payments.smart-pos.terminals.*`; `springdoc.api-docs.enabled` e `springdoc.swagger-ui.enabled` = `false`; `management.endpoints.access.default` = `none` e a exposição web só com `health` e `prometheus`; `server.tomcat.accesslog.enabled` ausente ou `false`; `logging.structured.format.console` = `ecs`. A FNRH não tem chave de liga/desliga em configuração (a conexão vem da configuração gravada no banco, `FnrhConnectionSource`): o teste não a cobre, e o relatório registra isso.

**Critérios de aceite:**

- `./gradlew test --tests '*DatabaseSessionSettings*'` (nome livre, `@IntegrationTest`): uma conexão do `DataSource` da aplicação responde `SHOW idle_in_transaction_session_timeout` = `1min` e `SHOW lock_timeout` = `10s`.
- `./gradlew test --tests '*ProdProfileConfiguration*'`: as asserções acima passam; trocar um dos valores no YAML (conferido à mão, sem commit) faz o teste falhar.
- `./gradlew lint` verde.

### Task 2: Override de produção, Caddy com TLS e smoke test

**Objetivo:** `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml up -d` sobe o ambiente de produção com o Caddy em HTTPS automático para `ZENY_DOMAIN`, e um harness local, com a CA interna do Caddy, prova pelo smoke test: readiness `UP` via TLS, login, evento SSE pelo proxy, superfície sensível fechada, logs sem query string e só 80/443 publicadas.

**Áreas tocadas:** `docker/caddy/` (trecho de rotas compartilhado, `Caddyfile` local passando a importá-lo, `Caddyfile.prod` novo), `docker/compose.prod.yaml` (novo), `docker/compose.yaml` (estilo de URI do S3 e credencial do espelho no destino), `docker/backup/mirror-entrypoint.sh` (estilo de URI no `mc`), `docker/prod/` (novo: `smoke-test.sh`, override do teste local e `run-tls-test.sh`), `docker/backup/test/` (autoteste da E10, se a mudança de variáveis o tocar).

**Tamanho:** ~60 min; ~8 arquivos.

**Depende de:** nenhuma.

**Decisões fixadas:**

- **Caddy:** as rotas atuais do `:80` (métricas 404, `@storage` para `storage:9000`, `@stream` com `flush_interval -1`, resto para `api:8080`) vão para um trecho único (`docker/caddy/routes.caddy`, importado). `caddy adapt` do `Caddyfile` local antes e depois dá o mesmo JSON (mesma imagem `caddy:2.11-alpine`). O `Caddyfile.prod` tem o site `{$ZENY_DOMAIN}`, `email {$ZENY_ACME_EMAIL}`, `admin off`, HTTP/3 desligado (`servers { protocols h1 h2 }`: nenhuma porta UDP), redirecionamento HTTP→HTTPS automático (a porta 80 serve ao desafio HTTP-01), `Strict-Transport-Security: max-age=31536000` sem `includeSubDomains` nem `preload`, e o emissor escolhido só por variável: `ZENY_TLS_ISSUER` = `acme` (padrão; Let's Encrypt produção, ou o diretório de `ZENY_ACME_CA`, padrão `https://acme-v02.api.letsencrypt.org/directory`; staging `https://acme-staging-v02.api.letsencrypt.org/directory`) ou `internal` (só o harness local). O teste local e a produção usam o **mesmo** `Caddyfile.prod`.
- **Log de acesso no `prod`:** ligado, JSON no stdout do `proxy`, com o `request>uri` sem a query string (filtro do Caddy), sem os cabeçalhos da requisição (`request>headers` removido; o Caddy já redige `Authorization` e `Cookie`, mas o filtro tira todos) e sem cabeçalhos de resposta. Vale para todas as rotas, inclusive `@storage` e `@stream`. Na aplicação não há log de acesso (o Tomcat não liga; Task 1 confere) e nada passa a registrar a URL com a query.
- **Override `docker/compose.prod.yaml`:** `proxy` com `ports: !override` exatamente `"80:80/tcp"` e `"443:443/tcp"`, o `Caddyfile.prod` e o trecho de rotas montados só leitura, `ZENY_DOMAIN`, `ZENY_ACME_EMAIL` obrigatórias (`${VAR:?…}`), `ZENY_TLS_ISSUER` e `ZENY_ACME_CA` opcionais com os padrões acima, volumes `proxy-data`/`proxy-config` (certificados persistem); `api` com `SPRING_PROFILES_ACTIVE: prod` fixo e `ZENY_STORAGE_PUBLIC_ENDPOINT: https://${ZENY_DOMAIN}`. O override não liga o profile `backup-target-local` nem acrescenta variável de integração.
- **Lista de chaves da `api` na composição de produção** (conferida pelo harness por nome, sem imprimir valores): `SPRING_PROFILES_ACTIVE`, `ZENY_DB_URL`, `ZENY_DB_USERNAME`, `ZENY_DB_PASSWORD`, `ZENY_DB_MIGRATION_USERNAME`, `ZENY_DB_MIGRATION_PASSWORD`, `ZENY_ENCRYPTION_KEYS`, `ZENY_ENCRYPTION_ACTIVE_KEY_ID`, `ZENY_JWT_KEYS`, `ZENY_JWT_ACTIVE_KEY_ID`, `ZENY_ADMIN_LOGIN`, `ZENY_ADMIN_PASSWORD`, `ZENY_STORAGE_ENDPOINT`, `ZENY_STORAGE_PUBLIC_ENDPOINT`, `ZENY_STORAGE_BUCKET`, `ZENY_STORAGE_ACCESS_KEY`, `ZENY_STORAGE_SECRET_KEY`, `ZENY_FCM_CREDENTIALS`. Chave a mais ou a menos falha o harness.
- **Backup na nuvem (base, sem mudar o padrão):** `PGBACKREST_REPO1_S3_URI_STYLE: ${ZENY_BACKUP_S3_URI_STYLE:-path}` (valores `path` ou `host`), o mesmo estilo no `mc alias set` do espelho; credencial do espelho no destino separável por `ZENY_BACKUP_FILES_S3_ACCESS_KEY`/`ZENY_BACKUP_FILES_S3_SECRET_KEY`, que caem em `ZENY_BACKUP_S3_ACCESS_KEY`/`_SECRET_KEY` quando vazias (nenhum `.env` existente quebra). `docker/backup/test/run-backup-selftest.sh` continua verde.
- **`docker/prod/smoke-test.sh <base-url-https>`:** só leitura além do login; credenciais por `ZENY_SMOKE_LOGIN`/`ZENY_SMOKE_PASSWORD` no ambiente; opcionais `ZENY_SMOKE_CACERT` (arquivo da CA) e `ZENY_SMOKE_RESOLVE` (`host:443:ip`, repassado ao `--resolve` do `curl`); verificação TLS sempre ligada (nunca `-k`). Confere, com uma linha `ok`/`FALHA` por item e sem imprimir token nem senha: `http://` responde redirecionamento para `https://`; `/actuator/health/readiness` = `{"status":"UP"}`; cabeçalho HSTS; login devolve access token; `GET /api/v1/stream` com o token entrega `event: ready` em até 10 s e um `: heartbeat` em até 25 s; `/swagger-ui.html`, `/swagger-ui/index.html`, `/v3/api-docs`, `/actuator/prometheus`, `/actuator/health`, `/actuator/env` e `/actuator/heapdump` não respondem 200. Saída 0 só com tudo `ok`; com o token, encerra a sessão no fim se a API tiver logout.
- **Harness `docker/prod/run-tls-test.sh [projeto]`:** projeto Compose próprio (padrão `zeny-tls-test`; recusa `zeny`, nome inválido e projeto com sobras), env sorteado pelo `docker/gate/gate-env.sh` fora do repositório (modo 600) mais `ZENY_DOMAIN=zeny-tls.localhost`, `ZENY_ACME_EMAIL` de teste e `ZENY_TLS_ISSUER=internal`; composição `compose.yaml` + `compose.prod.yaml` + override de teste (`docker/prod/compose.tls-local.yaml`), que só troca as portas do `proxy` para `127.0.0.1` em portas livres, liga `backup-target-local` e usa tags próprias de imagem (nunca regrava `:dev`). Antes de subir, confere na composição de produção **sem** o override de teste: só o `proxy` publica porta, exatamente 80/tcp e 443/tcp, e a lista de chaves da `api` acima. Sobe (`up -d --build`), copia a raiz da CA interna do volume do Caddy, troca a senha do admin inicial como o gate faz, roda o `smoke-test.sh`, faz uma busca de hóspede `GET /api/v1/guests?name=<marcador>&email=<marcador>@…` e uma URL pré-assinada de anexo pelo proxy, e confere que o log do `proxy` tem a linha de `/api/v1/guests` e que o marcador e `X-Amz-Signature` não aparecem nos logs de nenhum serviço; varre os logs por segredos (`lib-roteiro.sh`); sempre derruba por `trap`.

**Critérios de aceite:**

- `docker run --rm` com `caddy:2.11-alpine` `caddy adapt` do `Caddyfile` local, antes (do `MERGE_BASE`) e depois: JSON igual; `caddy validate` do `Caddyfile.prod` com variáveis de exemplo: válido.
- `docker compose -f docker/compose.yaml config -q` com um `.env` de desenvolvimento existente (o do gate) passa sem variável nova.
- `timeout 1800 docker/prod/run-tls-test.sh` → saída 0, com todas as conferências `ok`, tempo e contagem no relatório; 0 contêineres, volumes e redes do projeto no fim.
- `docker/backup/test/run-backup-selftest.sh` e os autotestes de `docker/gate/test/` → verdes.
- Nenhum segredo nos arquivos novos (`grep` das chaves e senhas de exemplo).

### Task 3: Env de produção, conferência prévia e documentos de operação

**Objetivo:** o usuário implanta na VPS só pelo procedimento: modelo do `.env` de produção, script de conferência prévia que recusa configuração de teste, `docs/operacao/implantacao.md`, `docs/operacao/checklist-inauguracao-minima.md` e a D2 registrada na ARCHITECTURE e na SPEC.

**Áreas tocadas:** `docker/.env.prod.example` (novo), `docker/prod/preflight.sh` e `docker/prod/test/preflight-selftest.sh` (novos), `docs/operacao/implantacao.md` e `docs/operacao/checklist-inauguracao-minima.md` (novos), `docs/operacao/backup-e-restauracao.md` (destino na nuvem), `docs/ARCHITECTURE.md` (§15.1, §15.2, §16 se citar o log de acesso, §18), `docs/SPEC.md` (§10, Q-06), `README.md` (seção de produção).

**Tamanho:** ~50 min; 2 arquivos de produção (scripts) mais o modelo e os documentos.

**Depende de:** Task 1 (valor do `idle_in_transaction_session_timeout`) e Task 2 (variáveis do override, `smoke-test.sh`, `run-tls-test.sh`).

**Decisões fixadas:**

- `docker/.env.prod.example`: todas as variáveis da composição de produção, segredos vazios com o comando `openssl` de cada um, `COMPOSE_PROFILES` vazio, `ZENY_BACKUP_S3_*` e `ZENY_BACKUP_FILES_*` para o S3 da nuvem (sem `ZENY_BACKUP_S3_CA_FILE`), `ZENY_TLS_ISSUER=acme`, `ZENY_FCM_CREDENTIALS` vazia, sem `ZENY_PROFILE` (o override fixa `prod`) e sem nenhuma `ZENY_PAYMENTS_*`/`ZENY_FNRH_*`.
- `docker/prod/preflight.sh <env-file>`: lê o arquivo sem `source` (não executa conteúdo) e sem imprimir valores; falha (saída 1, uma linha por problema, nomeando só a variável) quando: o arquivo não é modo 600 ou não é do usuário; falta ou está vazia uma obrigatória da composição de produção ou `ZENY_DOMAIN`/`ZENY_ACME_EMAIL`; `ZENY_TLS_ISSUER` diferente de `acme`; `COMPOSE_PROFILES` contém `backup-target-local`; `ZENY_BACKUP_S3_ENDPOINT` é `backup-target`, `localhost` ou vazio; `ZENY_BACKUP_S3_CA_FILE` definida; um segredo é valor público de desenvolvimento (`zeny`, `zeny_app`, `zeny-app-dev-only`, `minioadmin`) ou tem menos de 16 caracteres; aparece `ZENY_PAYMENTS_*` ou `ZENY_FNRH_*`; `ZENY_ADMIN_PASSWORD` preenchida fora da primeira implantação vira aviso (não falha). `ZENY_ACME_CA` de staging é aviso. Saída 2 em erro de uso. O autoteste cobre cada recusa e o caso limpo, sem Docker.
- `docs/operacao/implantacao.md`: pré-requisitos (VPS com Docker e Compose ≥ 2.24, DNS do domínio apontando antes, firewall só 80, 443 e o SSH do usuário), instalação (clone, `.env` a partir do modelo, `preflight.sh`, primeiro `up` com `ZENY_ACME_CA` de staging, depois produção), primeiro boot com o admin inicial e a troca de senha, smoke test contra a VPS, conferência da primeira cópia no bucket real (base do pgBackRest e WAL: `pgbackrest info` no `backup`; espelho: objetos no bucket de espelho) e da idade da última cópia na verificação diária, atualização (nova versão com migrações só aditivas, aplicadas pela `api` até a E14; backup antes), verificação pós-implantação, rollback (imagem anterior; dados pelo backup da E10), monitor externo simples do host a cargo do usuário (readiness via HTTPS e idade da última cópia, até a E18), contingência 4G da recepção (ARCHITECTURE §15.2), guarda das chaves fora do servidor (remete ao documento de backup) e o risco aceito do recorte (E14, E15, E18).
- `docs/operacao/backup-e-restauracao.md`: no bucket do repositório na nuvem, versionamento com retenção ou Object Lock (ação do usuário no provedor), credenciais separadas do pgBackRest e do espelho, versionamento e expiração de 30 dias do bucket do espelho, `ZENY_BACKUP_S3_URI_STYLE` conforme o provedor, `run-backup-test.sh` na VPS antes de abrir.
- `docs/operacao/checklist-inauguracao-minima.md`: as duas listas da seção da etapa (ações do usuário; o que o sistema não faz em 03/12), com a taxa de serviço padrão em 0% (`PUT /api/v1/hotel/tax-settings`, `If-Match`, `hotel.settings.manage`) e o prazo-limite da E16 (2026-12-20); FNRH não configurada em 03/12. É a base do `docs/operacao/checklist-inauguracao.md` da E13.
- ARCHITECTURE §15.2 e §18 e SPEC §10 (Q-06): decisão D2 do usuário em 2026-11-27 (VPS na nuvem, HTTPS pelo Caddy com Let's Encrypt; o servidor no hotel fica sem uso); §15.1 cita o override de produção.

**Critérios de aceite:**

- `docker/prod/test/preflight-selftest.sh` → verde, com cada recusa e o caso limpo; `preflight.sh docker/.env.prod.example` (copiado para um temporário modo 600, segredos preenchidos pelo autoteste) passa; com o `.env` sorteado pelo `gate-env.sh` (desenvolvimento), falha nomeando `ZENY_TLS_ISSUER`/`COMPOSE_PROFILES`/`ZENY_BACKUP_S3_ENDPOINT`.
- Os documentos cobrem cada item das decisões acima (conferido item a item no relatório); os comandos citados existem no repositório.
- `python3 ~/.claude/skills/development-roadmap/scripts/check_roadmap.py docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` OK se o roadmap for tocado; nenhum segredo nos arquivos.
