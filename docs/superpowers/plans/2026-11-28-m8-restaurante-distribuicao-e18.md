# E18 — Coleta e entrega de alertas — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical; o desenvolvedor escolhe os passos com TDD.

**Goal:** fazer os alertas de `docker/prometheus/alerts.yaml` (outbox, fechamento do dia e os novos de backup) chegarem a uma pessoa por e-mail, com Prometheus e Alertmanager no compose, sem porta pública, e com o destino obrigatório no override de produção (ARCHITECTURE D19, §16).

**Architecture:** o serviço `backup` passa a expor, na rede interna, um arquivo de métricas no formato texto do Prometheus (coletor em shell + `busybox httpd`), com o instante da última base completa e o estado do arquivamento do WAL (`pg_stat_archiver`). Dois serviços novos no `docker/compose.yaml`: `prometheus` (raspa `api:8080/actuator/prometheus` e `backup:9188`, avalia as regras) e `alertmanager` (entrega por SMTP; a configuração é gerada na partida a partir de variáveis validadas, com a senha só em arquivo). Sem destino, no desenvolvimento o Alertmanager sobe com um receptor vazio e avisa no log; no override de produção as variáveis do destino são `${VAR:?…}`.

**Tech Stack:** Docker Compose v2.24.4+, Prometheus e Alertmanager oficiais (`prom/prometheus`, `prom/alertmanager`, tag fixada), `promtool`/`amtool`, POSIX sh e bash dos harnesses existentes, `busybox` e `jq` do Debian na imagem `docker/postgres/Dockerfile`, Mailpit (só no harness de teste).

**Spec:** seção "E18 — Coleta e entrega de alertas" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace), ARCHITECTURE D19 e §16, `docker/prometheus/alerts.yaml`, `docs/operacao/implantacao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/operacao/backup-e-restauracao.md`; nota do brain `ZenyHotelManager - Docker, observabilidade e CI`.

**Riscos:** dado pessoal ou segredo (credencial SMTP do destino; corpo do e-mail de alerta); parsing de entrada externa não confiável (o cabeçalho `Host` do cliente vira `X-Forwarded-Port` no Caddy, correção da regressão da E20 acrescentada na Task 1 durante a execução).

## Global Constraints

- Prometheus e Alertmanager sem `ports:` em nenhuma composição (base, produção, teste da VPS); só `expose`. O `proxy` continua a única peça com porta publicada em produção: exatamente 80/tcp e 443/tcp.
- `/actuator/prometheus` continua respondendo 404 pelo proxy (`docker/caddy/routes.caddy` não muda nisso).
- Nenhum segredo no repositório: a credencial e o endereço reais do destino vêm do `docker/.env` do host (modo 600). A senha SMTP nunca aparece na configuração gerada, nos logs, na saída de `docker compose config` dos harnesses nem em métrica.
- Nenhum alerta leva dado pessoal (RN-13, ARCHITECTURE §16): rótulos e anotações só com contagens, durações e nomes técnicos.
- Variável obrigatória no override de produção é `${VAR:?defina VAR no docker/.env (…)}`, como as existentes; na base, as do destino são opcionais (`${VAR:-}`), para os harnesses de desenvolvimento (gate, backup) seguirem sem elas.
- Imagens com tag fixada (sem `latest`); `prom/prometheus` e `prom/alertmanager` na última versão estável publicada, conferida com `docker pull`, registrada no relatório.
- Todo serviço novo ganha a rotação de log `*logging` no `docker/compose.prod.yaml` (o `run-tls-test.sh` confere todos os serviços).
- Sem `HealthIndicator` novo; sem mudança de código Kotlin nem de contrato OpenAPI (se precisar, pare e devolva ao orquestrador).
- Migração de banco: nenhuma nesta etapa (restrição de produção do README: só aditiva).
- Documentação e mensagens em pt-BR; nomes de serviço, métrica e variável em inglês, prefixo `ZENY_ALERT_` para as variáveis do destino e `zeny_backup_` para as métricas do backup.
- Comandos com limite de tempo (`timeout`) e sem laço de espera sem teto; todo harness Compose roda num projeto próprio (`-p`), recusa `zeny` e `zeny-front`, e faz `down -v --remove-orphans` no `trap EXIT`, como `docker/prod/run-tls-test.sh`.
- `prometheus` e `alertmanager` sem `depends_on` com condição de saúde de `api` ou `backup` (no máximo `prometheus` → `alertmanager`, sem condição) e com `restart: unless-stopped`: um destino S3 fora na primeira subida não pode calar os alertas.
- O `alertmanager` fica numa rede interna só com o `prometheus` (e o `mailpit`, no teste); a `api` não alcança a API v2 do Alertmanager. Uma instância só: `--cluster.listen-address=` vazio.
- Arquivos novos: o que é do Alertmanager e do harness de alertas fica em `docker/alertmanager/` e `docker/alertmanager/test/`; o do Prometheus em `docker/prometheus/` e `docker/prometheus/test/` (padrão `docker/backup/` + `docker/backup/test/`). O coletor do backup entra na imagem por `COPY`, não por volume.

## Review Focus

1. Senha SMTP com `$`, `"`, `'`, `\`, `:` e espaço: chega byte a byte ao `auth_password_file` dentro do container, passando pela interpolação do Compose (no `docker/.env` entre aspas simples), e não aparece no arquivo gerado nem no log (teste na Task 2). A autenticação real só é provada pelo alerta de teste no destino real (checklist da Task 3), se o notificador do Alertmanager recusar AUTH sem TLS contra o Mailpit.
2. Variável do destino com aspas, quebra de linha, `#` ou `{{`: a partida recusa com mensagem que nomeia a variável (sem o valor), em vez de gerar YAML injetado (teste na Task 2).
3. `pgbackrest info` ou `psql` falhando (destino S3 fora, banco reiniciando): o coletor publica `zeny_backup_collect_success 0`, mantém o último instante bom da base completa (nunca o "agora") e não morre; o arquivo nunca fica pela metade (troca atômica) (teste na Task 1).
4. Banco ocioso: o alerta de WAL não dispara à toa, porque mede o segmento `.ready` pendente mais velho, não a idade do último arquivado (o harness da Task 2 registra os dois números ao fim).
5. Desenvolvimento sem destino: `docker compose up` sobe sem erro, o Alertmanager loga um aviso claro de que nada é entregue, e os harnesses existentes (`run-gate.sh`, `run-backup-test.sh`) seguem verdes (Task 1 e Task 2).

## Revisão de arquitetura

- **Veredito:** aprovado com notas (uma rodada, sem re-revisão), `revisor-arquitetura` em `opus` (agente `afc9727eb5248af46`), 2026-11-28. Obrigatória: Prometheus e Alertmanager são peças novas de runtime (já decididas na D19).
- **Sem Crítico.** As quatro decisões do plano (e-mail SMTP, coletor em shell no `backup`, configuração gerada com validação, Mailpit só no harness) foram julgadas corretas.
- **Importantes aplicados no plano:** I1 decisões registradas sob a D19 com as alternativas (Task 3) e o canal de e-mail como decisão revisável no handoff (sessão não interativa, sem entrevista); I2 `prometheus` e `alertmanager` no `--force-recreate`, na verificação e na restauração (Task 3); I3 alerta de WAL pelo `.ready` pendente (`pg_ls_archive_statusdir`), não pela idade do último arquivado (Task 1); I4 `ZenyApiDown` (Task 1); I5 mecanismo do fechamento impedido pela janela de catch-up reduzida só no override de teste (Task 2); I6 sem `depends_on` de saúde (Global Constraints, conferido no harness); I7 autenticação SMTP provada no destino real se o Alertmanager recusar AUTH sem TLS (Review Focus 1, Task 2); I8 senha entre aspas simples no env e hash conferido no container (Task 2, Task 3); I9 `backup-roteiro.sh` nas Áreas tocadas e `busybox wget` (Task 1); I10 `zeny_backup_wal_failed_count` removida; I11 comandos de conferência dos documentos e `./gradlew build` (Task 3).
- **Menores aplicadas:** M1 §15.1; M2 heartbeat do caminho do alerta ou risco aceito (Task 3); M3 `unset` e `tmpfs`; M4 espaços da senha; M5 `REQUIRE_TLS` fixo no prod e regra do `check_secret`; M6 rede interna do Alertmanager; M7 instância única e `--web.external-url`; M8 applet `httpd` conferido na build, `-f` e docroot dedicado; M9 diretórios `docker/alertmanager/` e `amtool silence`; M10 ordem de commits da Task 2.

---

### Task 1: Métricas do backup e regras de backup atrasado

**Objetivo:** o serviço `backup` expõe, só na rede interna, as métricas da última base completa e do arquivamento do WAL, e `docker/prometheus/alerts.yaml` ganha as regras de backup parado ou atrasado, com testes de unidade do `promtool`.

**Critérios de aceite:**
- `docker/backup/test/backup-metrics-selftest.sh` (novo; `pgbackrest` e `psql` falsos no `PATH`) passa: com leitura boa, o arquivo tem as 7 métricas abaixo com valores numéricos (sem `.ready` pendente, `zeny_backup_wal_ready_count 0` e o instante do mais velho ausente); com `pgbackrest info` falhando, `zeny_backup_collect_success 0` e o instante da base completa igual ao da leitura boa anterior; o arquivo é trocado por `mv` (nunca lido pela metade); nenhuma linha leva segredo (`PGBACKREST_REPO1_*` do ambiente falso não aparece).
- `docker/prometheus/test/run-rules-test.sh` (novo; roda `promtool check rules` e `promtool test rules` pela imagem `prom/prometheus` fixada, com `timeout`) passa, com casos que disparam e que não disparam cada regra nova do grupo `zeny-backup` e mantêm as regras existentes válidas.
- `docker/backup/run-backup-test.sh` (existente) passa com a imagem nova, e uma seção nova do `docker/backup/backup-roteiro.sh` confere, com `busybox wget -qO- http://127.0.0.1:9188/metrics` dentro do `backup` (o Debian não cria os links dos applets), que `zeny_backup_last_full_completion_timestamp_seconds` tem um instante de menos de 1 h e `zeny_backup_collect_success 1`.
- `docker/backup/test/run-backup-selftest.sh` e `docker/backup/test/roteiro-guard-selftest.sh` (existentes) seguem verdes.
- `docker build docker/postgres` falha se o `busybox` instalado não tiver o applet `httpd` (`busybox --list | grep -qx httpd` na build).

**Áreas tocadas:** `docker/postgres/Dockerfile` (pacotes `busybox` e `jq`; `COPY` do coletor), `docker/backup/backup-metrics.sh` (novo), `docker/backup/backup-entrypoint.sh` (sobe coletor e `busybox httpd -f` em segundo plano antes do preparo, com docroot dedicado só com o arquivo `metrics`, sem `cgi-bin`; o `trap` existente os encerra), `docker/backup/backup-roteiro.sh` (seção nova), `docker/compose.yaml` (só o serviço `backup`: `expose: ["9188"]`), `docker/prometheus/alerts.yaml`, `docker/prometheus/test/` (novos), `docker/backup/test/` (novo selftest).

**Tamanho:** ~50 min; 5 arquivos de produção (Dockerfile, coletor, entrypoint, roteiro, compose) + regras.

**Depende de:** nenhuma.

**Interfaces produzidas** (a Task 2 raspa e a Task 3 documenta):
- Endpoint: `http://backup:9188/metrics`, formato texto do Prometheus 0.0.4. Se o `busybox httpd` não mandar `Content-Type: text/plain`, a Task 2 usa `fallback_scrape_protocol: PrometheusText0.0.4` no job; diga no relatório qual vale.
- Métricas (gauges):
  - `zeny_backup_last_full_completion_timestamp_seconds` — `timestamp.stop` da base completa mais nova de `pgbackrest info --output=json` (lido com `jq`); ausente enquanto não houver nenhuma;
  - `zeny_backup_wal_last_archived_timestamp_seconds` e `zeny_backup_wal_last_failed_timestamp_seconds` — de `pg_stat_archiver` (`extract(epoch from …)`; ausentes se nulos);
  - `zeny_backup_wal_ready_count` e `zeny_backup_wal_oldest_ready_timestamp_seconds` — segmentos de WAL esperando arquivamento: `select count(*), extract(epoch from min(modification)) from pg_ls_archive_statusdir() where name like '%.ready'` (o instante fica ausente com contagem 0);
  - `zeny_backup_collect_success` — 1 se a última coleta leu as duas fontes, 0 se alguma falhou;
  - `zeny_backup_metrics_collected_timestamp_seconds` — instante da última coleta (boa ou não).
- Coleta: `pg_stat_archiver` a cada 60 s; `pgbackrest info` a cada 300 s (limita requisições ao S3 da nuvem) e logo depois de cada base completa do entrypoint. `psql` pelo socket `/var/run/postgresql`, com `PGBACKREST_PG1_USER` e `PGBACKREST_PG1_DATABASE`, como o pgBackRest já conecta.
- Regras de gravação no grupo `zeny-backup`: `zeny:backup_last_full_age_seconds` = `time() - zeny_backup_last_full_completion_timestamp_seconds` e `zeny:backup_wal_last_archived_age_seconds` = `time() - zeny_backup_wal_last_archived_timestamp_seconds` ("métrica de idade do último backup" do critério).
- Alertas no grupo `zeny-backup` (nomes fixos; a Task 2 depende de `ZenyBackupDown`):
  - `ZenyBackupDown` — `up{job="backup"} == 0` ou ausente, `for: 2m`, `critical`;
  - `ZenyBackupFullTooOld` — idade da base completa > 26 h (93600 s), `critical`; e base completa ausente com o `backup` de pé por 2 h, `critical`;
  - `ZenyBackupWalArchiveFailing` — último WAL com falha mais novo que o último arquivado, `for: 10m`, `critical`;
  - `ZenyBackupWalArchiveStuck` — segmento `.ready` mais velho que 3600 s (RPO, RNF-07), `for: 10m`, `critical` (não dispara com o banco ocioso, que não gera segmento);
  - `ZenyBackupMetricsStale` — coleta parada há mais de 15 min ou `zeny_backup_collect_success == 0` por 15 min, `warning`.
- Grupo novo `zeny-api`: `ZenyApiDown` — `up{job="api"} == 0` ou ausente, `for: 5m`, `critical` (sem raspagem da `api`, os alertas do outbox e do fechamento calam).
- A idade do último WAL arquivado (`zeny:backup_wal_last_archived_age_seconds`) é só informativa: nenhum alerta sobre ela.
- Os jobs do Prometheus se chamam `api` e `backup` (a Task 2 usa esses nomes).
- Anotações em pt-BR, sem dado pessoal, no estilo das existentes; o comentário do topo do `alerts.yaml` deixa de dizer que não há Prometheus no compose.

---

### Task 2: Prometheus e Alertmanager no compose, entrega por e-mail e harness de alertas

**Objetivo:** os serviços `prometheus` e `alertmanager` sobem com o compose, sem porta pública, e um harness isolado prova que parar o `backup` e impedir um fechamento fazem o e-mail de alerta chegar a um receptor de teste.

**Critérios de aceite:**
- `docker/alertmanager/test/alertmanager-entrypoint-selftest.sh` (novo; roda o entrypoint pela imagem `prom/alertmanager` fixada, com `timeout`) passa: (a) destino completo → config gerada passa em `amtool check-config`, a senha está só no arquivo do `auth_password_file` (modo 600, num `tmpfs` como `/run/zeny-alert`, nunca no volume `alertmanager-data`, gravada sem `\n` final) e não no YAML gerado, na saída nem no ambiente do processo do Alertmanager (`unset` antes do `exec`; conferido em `/proc/1/environ`); (b) senha com `$ " ' \ :` e espaço (também no início e no fim) preservada byte a byte no arquivo — confira se o Alertmanager apara espaços do arquivo e registre; (c) cada variável do destino com aspas, quebra de linha, `#` ou `{{` → saída ≠ 0 com mensagem que nomeia a variável sem o valor; (d) sem `ZENY_ALERT_EMAIL_TO` → config com receptor sem integração e aviso no log, saída 0.
- `docker/alertmanager/run-alert-test.sh` (novo; projeto Compose próprio, padrão `zeny-alert-test`; env sorteado pelo `docker/gate/gate-env.sh` mais as `ZENY_ALERT_*` apontando para o Mailpit (tag fixada, sem `ports`) do override de teste `docker/alertmanager/compose.alert-test.yaml`, com `ZENY_ALERT_SMTP_REQUIRE_TLS=false` só ali; a senha gravada no env **entre aspas simples** com `$`, e o harness confere o hash SHA-256 do arquivo de senha dentro do container contra o esperado, nunca o valor) sai 0, com: readiness da `api` e do `backup`; alvos `api` e `backup` `up` no Prometheus (consulta por `docker compose exec`, nunca por porta publicada); `config --format json` conferido com `jq`: `prometheus` e `alertmanager` sem `depends_on` com condição de saúde de `api`/`backup`, sem `ports`, e o `alertmanager` fora da rede da `api`; `docker stop` do `backup` → e-mail com `ZenyBackupDown` no Mailpit dentro de 5 min; um fechamento impedido → e-mail com `ZenyEndOfDayNotRun` no mesmo Mailpit dentro de 10 min, pela regra real: só no override de teste, a janela de catch-up do gatilho automático da `api` (`application.yaml`, `trigger.catch-up-window`, hoje `PT24H`) é reduzida por variável de ambiente (confira o nome pelo binding relaxado da `@ConfigurationProperties` e o mínimo aceito), para o automático não fechar a data, e a hora do fechamento do hotel fica mais de 1 h antes do relógio; o hotel precisa ter as etapas registradas (use o preparo do roteiro `m6` do gate, se servir); se nada disso fizer a regra real disparar, use regra de teste só no override e diga no relatório qual e por quê; se o Alertmanager recusar AUTH sem TLS contra o Mailpit, o harness usa o Mailpit sem autenticação e o relatório diz isso (a autenticação fica para o destino real, Task 3); o corpo dos e-mails sem o login e a senha do admin, sem as `ZENY_*` secretas do env e sem o marcador de dado pessoal que o harness grava (hóspede de teste); `docker compose ps --format json` sem porta publicada para `prometheus`, `alertmanager` e `mailpit` fora de `127.0.0.1` (o ideal é nenhuma); `/actuator/prometheus` pelo proxy → 404; registra no relatório a idade do último WAL arquivado e a contagem de `.ready` ao fim (Review Focus 4); `down -v --remove-orphans` e sobras zero, sempre.
- Se a fatia passar do tempo, o selftest do entrypoint vai como primeiro commit, antes do harness.
- `docker/gate/run-gate.sh` (existente, roteiro do M6 basta: `m6`, se o script aceitar o argumento) segue verde com os dois serviços novos na base e sem `ZENY_ALERT_*`.

**Áreas tocadas:** `docker/compose.yaml` (serviços `prometheus` e `alertmanager`, volumes `prometheus-data` e `alertmanager-data`, rede interna do Alertmanager, comentário do cabeçalho e o da `api` sobre a raspagem), `docker/prometheus/prometheus.yml` (novo), `docker/alertmanager/alertmanager-entrypoint.sh` (novo), `docker/alertmanager/` e `docker/alertmanager/test/` (novos: harness, override de teste, selftest), `docker/.env.example` (as `ZENY_ALERT_*` opcionais, comentadas).

**Tamanho:** ~60 min; 4 arquivos de produção (compose, prometheus.yml, entrypoint do Alertmanager, `.env.example`) + harness e testes.

**Depende de:** Task 1 (job `backup` em `backup:9188`, regra `ZenyBackupDown`).

**Interfaces consumidas:** as da Task 1. **Produzidas** (a Task 3 usa):
- Variáveis do destino, lidas só pelo `alertmanager`:
  - `ZENY_ALERT_EMAIL_TO` — destinatário (um endereço ou lista separada por vírgula); vazio = sem entrega (só desenvolvimento);
  - `ZENY_ALERT_EMAIL_FROM` — remetente;
  - `ZENY_ALERT_SMTP_HOST` — `host:porta` (ex.: `smtp.gmail.com:587`);
  - `ZENY_ALERT_SMTP_USERNAME` e `ZENY_ALERT_SMTP_PASSWORD` — credencial SMTP;
  - `ZENY_ALERT_SMTP_REQUIRE_TLS` — `true` (padrão) ou `false` (só o harness).
- Entrypoint do Alertmanager: valida cada variável (endereço, `host:porta` e usuário sem aspas, barra invertida, espaço, quebra de linha, `#` e `{{`), grava a senha num arquivo 600 em diretório só do processo e gera a config com os valores entre aspas; roda `amtool check-config` antes de `exec alertmanager` com `--cluster.listen-address=` (vazio) e `--web.external-url` coerente com os links do e-mail. Rota: `group_by: [alertname]`, `group_wait: 30s`, `group_interval: 5m`, `repeat_interval: 4h`, `send_resolved: true`. Assunto do e-mail com o nome do alerta e `[Zeny]`.
- Prometheus: `scrape_interval` e `evaluation_interval` de 30 s; jobs `api` (`api:8080`, `/actuator/prometheus`) e `backup` (`backup:9188`, `/metrics`); `rule_files` com `docker/prometheus/alerts.yaml` montado só leitura; `alerting` para `alertmanager:9093`; retenção `--storage.tsdb.retention.time=15d`.
- Comando de alerta de teste para o procedimento (a Task 3 documenta): `docker compose … exec alertmanager amtool alert add ZenyAlertTest severity=warning --annotation=summary="Alerta de teste do Zeny" --alertmanager.url=http://localhost:9093` (confirme a sintaxe com a versão fixada e devolva a que vale).

---

### Task 3: Destino no override de produção, pré-voo e procedimento

**Objetivo:** em produção o compose não sobe sem destino, o pré-voo e o teste TLS da VPS conhecem os serviços novos, e o procedimento e o checklist dizem como configurar e testar o destino na VPS, sem listar a E18 entre os riscos aceitos.

**Critérios de aceite:**
- `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml --env-file <env completo menos ZENY_ALERT_EMAIL_TO> config -q` sai ≠ 0 com a mensagem da variável; o mesmo para `ZENY_ALERT_EMAIL_FROM`, `ZENY_ALERT_SMTP_HOST`, `ZENY_ALERT_SMTP_USERNAME` e `ZENY_ALERT_SMTP_PASSWORD` — conferido dentro de `docker/prod/run-tls-test.sh` (passo de composição, só por nomes, sem imprimir valores).
- `docker/prod/run-tls-test.sh` sai 0: a composição de produção segue publicando só 80/tcp e 443/tcp do `proxy`, a lista de chaves da `api` não muda (18), todos os serviços (inclusive `prometheus` e `alertmanager`) têm a rotação do log, `ZENY_ALERT_SMTP_REQUIRE_TLS` do `alertmanager` é `"true"` fixo no `compose.prod.yaml` (como o `SPRING_PROFILES_ACTIVE: prod`), e o smoke segue verde.
- `docker/prod/test/preflight-selftest.sh` passa, com casos novos: `ZENY_ALERT_*` obrigatórias ausentes → pré-voo reprova nomeando a variável; `ZENY_ALERT_SMTP_REQUIRE_TLS=false` no `docker/.env` → reprova (segunda barreira). A senha SMTP não passa pelo `check_secret` de 16 caracteres (a senha de app do Gmail tem 16 letras, outras podem ter menos); só não pode ser vazia.
- `docs/operacao/implantacao.md`:
  - seção de alertas: as variáveis no `docker/.env` (exemplo do Gmail com senha de app, a senha **entre aspas simples**, a lista de `ZENY_ALERT_EMAIL_TO` sem espaço depois da vírgula), o comando de alerta de teste da Task 2 e o que conferir na caixa de entrada (é a prova da autenticação SMTP), `amtool silence add` para manutenção e restauração, e como ver o Prometheus e o Alertmanager sem porta pública (`docker compose exec` ou túnel SSH);
  - Atualização (passos 3 e 4) e Rollback: `prometheus` e `alertmanager` na lista de arquivos montados do checkout e no `--force-recreate` (o bind mount de arquivo único fica preso ao inode antigo); Verificação: os dois `running` e os alvos `api` e `backup` `up` por `$DC exec prometheus`;
  - Monitor externo: fica, para a VPS inteira fora do ar e a readiness por HTTPS, e ganha a conferência do caminho do alerta (heartbeat: `/-/ready` do Prometheus e do Alertmanager por `exec` e `alertmanager_notifications_failed_total` sem aumento), mais um alerta de teste mensal; se não couber, o risco "caminho do alerta não vigiado" fica escrito como aceito;
  - as frases "até a E18" e a E18 em "riscos aceitos" saem.
- `docs/operacao/backup-e-restauracao.md`: a "Verificação do backup (diária, manual, até a E18)" passa a dizer que os alertas `zeny-backup` avisam e a conferência manual fica semanal; "Depois de restaurar" (passo 1) e os `up -d api proxy` da restauração sobem também `prometheus` e `alertmanager`; de quebra, os `docker compose` sem `-f docker/compose.prod.yaml` da dívida da E20 (passo 4 de "Antes de começar", "Restauração só dos anexos" e o `MC=`) são corrigidos.
- `docs/operacao/checklist-inauguracao-minima.md` ganha "alerta de teste recebido no destino real" e tira a E18 dos riscos aceitos. `docker/.env.prod.example` traz as `ZENY_ALERT_*`.
- ARCHITECTURE: §15.1 (diagrama e lista de componentes) ganha `prometheus` e `alertmanager`; §16 cita as métricas `zeny_backup_*` e registra, sob a D19, as três decisões da etapa com as alternativas descartadas: e-mail SMTP como receptor (Telegram e webhook descartados: bot ou serviço a mais; revisável pelo usuário), coletor em shell com `busybox httpd` no `backup` (métrica na `api` daria a ela a credencial do repositório, contra a direção da E14; postgres_exporter não lê o `pgbackrest info`; pgbackrest_exporter e node-exporter são imagens de terceiros a mais; pushgateway tem a semântica de staleness errada) e configuração do Alertmanager gerada na partida com validação e senha em arquivo (o Alertmanager não expande variáveis).
- Conferência por comando: `grep -rn 'até a E18' docs/operacao` vazio; `grep -rn 'E18' docs/operacao | grep -i 'risco'` vazio; `grep -n 'ZENY_ALERT_EMAIL_TO' docs/operacao/implantacao.md docker/.env.prod.example docker/.env.example` com as três; `grep -n 'zeny_backup_' docs/ARCHITECTURE.md` não vazio; `grep -n 'alerta de teste' docs/operacao/checklist-inauguracao-minima.md` não vazio; `grep -n 'prometheus alertmanager\|alertmanager' docs/operacao/implantacao.md docs/operacao/backup-e-restauracao.md` mostra os `--force-recreate` e os `up -d`.
- `./gradlew build` verde (critério "build e testes oficiais passam" da etapa; o orquestrador roda de novo no gate).

**Áreas tocadas:** `docker/compose.prod.yaml` (`alertmanager.environment` com `${VAR:?…}` e `ZENY_ALERT_SMTP_REQUIRE_TLS: "true"` fixo, `logging` de `prometheus` e `alertmanager`, comentário do cabeçalho), `docker/prod/preflight.sh` e `docker/prod/test/preflight-selftest.sh`, `docker/prod/run-tls-test.sh` (env de teste com `ZENY_ALERT_*` falsas, conferências novas), `docker/.env.prod.example`, `docs/operacao/implantacao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/operacao/backup-e-restauracao.md`, `docs/ARCHITECTURE.md` (§16).

**Tamanho:** ~45 min; 5 arquivos de produção (override, pré-voo, teste TLS, `.env.prod.example`) + documentos.

**Depende de:** Task 2 (variáveis `ZENY_ALERT_*`, serviços e comando de alerta de teste).

**Interfaces consumidas:** as das Tasks 1 e 2. Nenhuma produzida.
