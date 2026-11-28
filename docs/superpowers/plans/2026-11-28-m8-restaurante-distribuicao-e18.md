# E18 — Coleta e entrega de alertas — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada tarefa é uma fatia vertical; o desenvolvedor escolhe os passos com TDD.

**Goal:** fazer os alertas de `docker/prometheus/alerts.yaml` (outbox, fechamento do dia e os novos de backup) chegarem a uma pessoa por e-mail, com Prometheus e Alertmanager no compose, sem porta pública, e com o destino obrigatório no override de produção (ARCHITECTURE D19, §16).

**Architecture:** o serviço `backup` passa a expor, na rede interna, um arquivo de métricas no formato texto do Prometheus (coletor em shell + `busybox httpd`), com o instante da última base completa e o estado do arquivamento do WAL (`pg_stat_archiver`). Dois serviços novos no `docker/compose.yaml`: `prometheus` (raspa `api:8080/actuator/prometheus` e `backup:9188`, avalia as regras) e `alertmanager` (entrega por SMTP; a configuração é gerada na partida a partir de variáveis validadas, com a senha só em arquivo). Sem destino, no desenvolvimento o Alertmanager sobe com um receptor vazio e avisa no log; no override de produção as variáveis do destino são `${VAR:?…}`.

**Tech Stack:** Docker Compose v2.24.4+, Prometheus e Alertmanager oficiais (`prom/prometheus`, `prom/alertmanager`, tag fixada), `promtool`/`amtool`, POSIX sh e bash dos harnesses existentes, `busybox` e `jq` do Debian na imagem `docker/postgres/Dockerfile`, Mailpit (só no harness de teste).

**Spec:** seção "E18 — Coleta e entrega de alertas" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace), ARCHITECTURE D19 e §16, `docker/prometheus/alerts.yaml`, `docs/operacao/implantacao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/operacao/backup-e-restauracao.md`; nota do brain `ZenyHotelManager - Docker, observabilidade e CI`.

**Riscos:** dado pessoal ou segredo (credencial SMTP do destino; corpo do e-mail de alerta).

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

## Review Focus

1. Senha SMTP com `$`, `"`, `'`, `\`, `:` e espaço: o Alertmanager autentica e a senha não aparece no arquivo gerado nem no log (teste na Task 2).
2. Variável do destino com aspas, quebra de linha, `#` ou `{{`: a partida recusa com mensagem que nomeia a variável (sem o valor), em vez de gerar YAML injetado (teste na Task 2).
3. `pgbackrest info` ou `psql` falhando (destino S3 fora, banco reiniciando): o coletor publica `zeny_backup_collect_success 0`, mantém o último instante bom da base completa (nunca o "agora") e não morre; o arquivo nunca fica pela metade (troca atômica) (teste na Task 1).
4. Banco ocioso com a `api` de pé: o alerta de WAL atrasado não dispara à toa com `archive_timeout=300` (o harness da Task 2 mede e registra a idade do último WAL com a aplicação parada de requisições).
5. Desenvolvimento sem destino: `docker compose up` sobe sem erro, o Alertmanager loga um aviso claro de que nada é entregue, e os harnesses existentes (`run-gate.sh`, `run-backup-test.sh`) seguem verdes (Task 1 e Task 2).

---

### Task 1: Métricas do backup e regras de backup atrasado

**Objetivo:** o serviço `backup` expõe, só na rede interna, as métricas da última base completa e do arquivamento do WAL, e `docker/prometheus/alerts.yaml` ganha as regras de backup parado ou atrasado, com testes de unidade do `promtool`.

**Critérios de aceite:**
- `docker/backup/test/backup-metrics-selftest.sh` (novo; `pgbackrest` e `psql` falsos no `PATH`) passa: com leitura boa, o arquivo tem as 6 métricas abaixo com valores numéricos; com `pgbackrest info` falhando, `zeny_backup_collect_success 0` e o instante da base completa igual ao da leitura boa anterior; o arquivo é trocado por `mv` (nunca lido pela metade); nenhuma linha leva segredo (`PGBACKREST_REPO1_*` do ambiente falso não aparece).
- `docker/prometheus/test/run-rules-test.sh` (novo; roda `promtool check rules` e `promtool test rules` pela imagem `prom/prometheus` fixada, com `timeout`) passa, com casos que disparam e que não disparam cada regra nova do grupo `zeny-backup` e mantêm as regras existentes válidas.
- `docker/backup/run-backup-test.sh` (existente) passa com a imagem nova, e durante ele `wget -qO- http://backup:9188/metrics` de dentro da rede do projeto devolve `zeny_backup_last_full_completion_timestamp_seconds` com um instante de menos de 1 h.
- `docker/backup/test/run-backup-selftest.sh` e `docker/backup/test/roteiro-guard-selftest.sh` (existentes) seguem verdes.

**Áreas tocadas:** `docker/postgres/Dockerfile` (pacotes `busybox` e `jq`; copiar o coletor), `docker/backup/backup-metrics.sh` (novo), `docker/backup/backup-entrypoint.sh` (sobe coletor e httpd em segundo plano antes do preparo; o `trap` existente os encerra), `docker/compose.yaml` (só o serviço `backup`: `expose: ["9188"]` e o volume do script, se não for pela imagem), `docker/prometheus/alerts.yaml`, `docker/prometheus/test/` (novos), `docker/backup/test/` (novo selftest).

**Tamanho:** ~45 min; 4 arquivos de produção (Dockerfile, coletor, entrypoint, compose) + regras.

**Depende de:** nenhuma.

**Interfaces produzidas** (a Task 2 raspa e a Task 3 documenta):
- Endpoint: `http://backup:9188/metrics`, formato texto do Prometheus 0.0.4. Se o `busybox httpd` não mandar `Content-Type: text/plain`, a Task 2 usa `fallback_scrape_protocol: PrometheusText0.0.4` no job; diga no relatório qual vale.
- Métricas (gauges):
  - `zeny_backup_last_full_completion_timestamp_seconds` — `timestamp.stop` da base completa mais nova de `pgbackrest info --output=json` (lido com `jq`); ausente enquanto não houver nenhuma;
  - `zeny_backup_wal_last_archived_timestamp_seconds` e `zeny_backup_wal_last_failed_timestamp_seconds` — de `pg_stat_archiver` (`extract(epoch from …)`; ausentes se nulos);
  - `zeny_backup_wal_failed_count` — `pg_stat_archiver.failed_count`;
  - `zeny_backup_collect_success` — 1 se a última coleta leu as duas fontes, 0 se alguma falhou;
  - `zeny_backup_metrics_collected_timestamp_seconds` — instante da última coleta (boa ou não).
- Coleta: `pg_stat_archiver` a cada 60 s; `pgbackrest info` a cada 300 s (limita requisições ao S3 da nuvem) e logo depois de cada base completa do entrypoint. `psql` pelo socket `/var/run/postgresql`, com `PGBACKREST_PG1_USER` e `PGBACKREST_PG1_DATABASE`, como o pgBackRest já conecta.
- Regras de gravação no grupo `zeny-backup`: `zeny:backup_last_full_age_seconds` = `time() - zeny_backup_last_full_completion_timestamp_seconds` e `zeny:backup_wal_last_archived_age_seconds` = `time() - zeny_backup_wal_last_archived_timestamp_seconds` ("métrica de idade do último backup" do critério).
- Alertas no grupo `zeny-backup` (nomes fixos; a Task 2 depende de `ZenyBackupDown`):
  - `ZenyBackupDown` — `up{job="backup"} == 0` ou ausente, `for: 2m`, `critical`;
  - `ZenyBackupFullTooOld` — idade da base completa > 26 h (93600 s), `critical`; e base completa ausente com o `backup` de pé por 2 h, `critical`;
  - `ZenyBackupWalArchiveFailing` — último WAL com falha mais novo que o último arquivado, `for: 10m`, `critical`;
  - `ZenyBackupWalArchiveTooOld` — idade do último WAL arquivado > 3600 s (RPO, RNF-07), `for: 10m`, `warning`;
  - `ZenyBackupMetricsStale` — coleta parada há mais de 15 min ou `zeny_backup_collect_success == 0` por 15 min, `warning`.
- Os jobs do Prometheus se chamam `api` e `backup` (a Task 2 usa esses nomes).
- Anotações em pt-BR, sem dado pessoal, no estilo das existentes; o comentário do topo do `alerts.yaml` deixa de dizer que não há Prometheus no compose.

---

### Task 2: Prometheus e Alertmanager no compose, entrega por e-mail e harness de alertas

**Objetivo:** os serviços `prometheus` e `alertmanager` sobem com o compose, sem porta pública, e um harness isolado prova que parar o `backup` e impedir um fechamento fazem o e-mail de alerta chegar a um receptor de teste.

**Critérios de aceite:**
- `docker/alerting/test/alertmanager-entrypoint-selftest.sh` (novo; roda o entrypoint pela imagem `prom/alertmanager` fixada, com `timeout`) passa: (a) destino completo → config gerada passa em `amtool check-config`, a senha está só no arquivo do `auth_password_file` (modo 600) e não no YAML gerado nem na saída; (b) senha com `$ " ' \ :` e espaço preservada byte a byte no arquivo; (c) cada variável do destino com aspas, quebra de linha, `#` ou `{{` → saída ≠ 0 com mensagem que nomeia a variável sem o valor; (d) sem `ZENY_ALERT_EMAIL_TO` → config com receptor sem integração e aviso no log, saída 0.
- `docker/alerting/run-alert-test.sh` (novo; projeto Compose próprio, padrão `zeny-alert-test`; env sorteado pelo `docker/gate/gate-env.sh` mais as `ZENY_ALERT_*` apontando para o Mailpit do override de teste `docker/alerting/compose.alert-test.yaml`, sem TLS nem autenticação exigidos só ali) sai 0, com: readiness da `api` e do `backup`; alvos `api` e `backup` `up` no Prometheus (consulta por `docker compose exec`, nunca por porta publicada); `docker stop` do `backup` → e-mail com `ZenyBackupDown` no Mailpit dentro de 5 min; um fechamento impedido → e-mail com `ZenyEndOfDayNotRun` ou `ZenyEndOfDayFailed` no mesmo Mailpit dentro de 10 min, de preferência pela regra real (por exemplo, a hora do fechamento do hotel ajustada para mais de 1 h antes do relógio); se precisar de regra ou relógio de teste, ela fica só no override de teste e o relatório diz qual e por quê; o corpo dos e-mails sem o login e a senha do admin, sem as `ZENY_*` secretas do env e sem o marcador de dado pessoal que o harness grava (hóspede de teste); `docker compose ps --format json` sem porta publicada para `prometheus`, `alertmanager` e `mailpit` fora de `127.0.0.1` (o ideal é nenhuma); `/actuator/prometheus` pelo proxy → 404; registra no relatório a idade do último WAL arquivado ao fim (Review Focus 4); `down -v --remove-orphans` e sobras zero, sempre.
- `docker/gate/run-gate.sh` (existente, roteiro do M6 basta: `m6`, se o script aceitar o argumento) segue verde com os dois serviços novos na base e sem `ZENY_ALERT_*`.

**Áreas tocadas:** `docker/compose.yaml` (serviços `prometheus` e `alertmanager`, volumes `prometheus-data` e `alertmanager-data`, comentário do cabeçalho e o da `api` sobre a raspagem), `docker/prometheus/prometheus.yml` (novo), `docker/alertmanager/alertmanager-entrypoint.sh` (novo), `docker/alerting/` (novos: harness, override de teste, selftest), `docker/.env.example` (as `ZENY_ALERT_*` opcionais, comentadas).

**Tamanho:** ~60 min; 4 arquivos de produção (compose, prometheus.yml, entrypoint do Alertmanager, `.env.example`) + harness e testes.

**Depende de:** Task 1 (job `backup` em `backup:9188`, regra `ZenyBackupDown`).

**Interfaces consumidas:** as da Task 1. **Produzidas** (a Task 3 usa):
- Variáveis do destino, lidas só pelo `alertmanager`:
  - `ZENY_ALERT_EMAIL_TO` — destinatário (um endereço ou lista separada por vírgula); vazio = sem entrega (só desenvolvimento);
  - `ZENY_ALERT_EMAIL_FROM` — remetente;
  - `ZENY_ALERT_SMTP_HOST` — `host:porta` (ex.: `smtp.gmail.com:587`);
  - `ZENY_ALERT_SMTP_USERNAME` e `ZENY_ALERT_SMTP_PASSWORD` — credencial SMTP;
  - `ZENY_ALERT_SMTP_REQUIRE_TLS` — `true` (padrão) ou `false` (só o harness).
- Entrypoint do Alertmanager: valida cada variável (endereço, `host:porta` e usuário sem aspas, barra invertida, espaço, quebra de linha, `#` e `{{`), grava a senha num arquivo 600 em diretório só do processo e gera a config com os valores entre aspas; roda `amtool check-config` antes de `exec alertmanager`. Rota: `group_by: [alertname]`, `group_wait: 30s`, `group_interval: 5m`, `repeat_interval: 4h`, `send_resolved: true`. Assunto do e-mail com o nome do alerta e `[Zeny]`.
- Prometheus: `scrape_interval` e `evaluation_interval` de 30 s; jobs `api` (`api:8080`, `/actuator/prometheus`) e `backup` (`backup:9188`, `/metrics`); `rule_files` com `docker/prometheus/alerts.yaml` montado só leitura; `alerting` para `alertmanager:9093`; retenção `--storage.tsdb.retention.time=15d`.
- Comando de alerta de teste para o procedimento (a Task 3 documenta): `docker compose … exec alertmanager amtool alert add ZenyAlertTest severity=warning --annotation=summary="Alerta de teste do Zeny" --alertmanager.url=http://localhost:9093` (confirme a sintaxe com a versão fixada e devolva a que vale).

---

### Task 3: Destino no override de produção, pré-voo e procedimento

**Objetivo:** em produção o compose não sobe sem destino, o pré-voo e o teste TLS da VPS conhecem os serviços novos, e o procedimento e o checklist dizem como configurar e testar o destino na VPS, sem listar a E18 entre os riscos aceitos.

**Critérios de aceite:**
- `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml --env-file <env completo menos ZENY_ALERT_EMAIL_TO> config -q` sai ≠ 0 com a mensagem da variável; o mesmo para `ZENY_ALERT_EMAIL_FROM`, `ZENY_ALERT_SMTP_HOST`, `ZENY_ALERT_SMTP_USERNAME` e `ZENY_ALERT_SMTP_PASSWORD` — conferido dentro de `docker/prod/run-tls-test.sh` (passo de composição, só por nomes, sem imprimir valores).
- `docker/prod/run-tls-test.sh` sai 0: a composição de produção segue publicando só 80/tcp e 443/tcp do `proxy`, a lista de chaves da `api` não muda (18), todos os serviços (inclusive `prometheus` e `alertmanager`) têm a rotação do log, e o smoke segue verde.
- `docker/prod/test/preflight-selftest.sh` passa, com casos novos: `ZENY_ALERT_*` obrigatórias ausentes → pré-voo reprova nomeando a variável; `ZENY_ALERT_SMTP_REQUIRE_TLS=false` em produção → reprova.
- `docs/operacao/implantacao.md` tem a seção de alertas: as variáveis no `docker/.env` (com o exemplo do Gmail com senha de app), o comando de alerta de teste da Task 2 e o que conferir na caixa de entrada, como ver o Prometheus e o Alertmanager sem porta pública (`docker compose exec` ou túnel SSH), e o monitor externo mantido só para a VPS inteira fora do ar; as frases "até a E18" e a E18 em "riscos aceitos" saem. `docs/operacao/checklist-inauguracao-minima.md` ganha "alerta de teste recebido no destino real" e tira a E18 dos riscos aceitos. `docs/operacao/backup-e-restauracao.md`: a "Verificação do backup (diária, manual, até a E18)" passa a dizer que os alertas `zeny-backup` avisam e a conferência manual fica semanal; de quebra, os `docker compose` sem `-f docker/compose.prod.yaml` apontados na dívida da E20 (passo 4 de "Antes de começar", "Restauração só dos anexos" e o `MC=`) são corrigidos. `docker/.env.prod.example` traz as `ZENY_ALERT_*`. ARCHITECTURE §16 cita as métricas `zeny_backup_*` e que Prometheus e Alertmanager rodam no compose sem porta pública. `grep -rn 'até a E18' docs/operacao` sai vazio.

**Áreas tocadas:** `docker/compose.prod.yaml` (`alertmanager.environment` com `${VAR:?…}`, `logging` de `prometheus` e `alertmanager`, comentário do cabeçalho), `docker/prod/preflight.sh` e `docker/prod/test/preflight-selftest.sh`, `docker/prod/run-tls-test.sh` (env de teste com `ZENY_ALERT_*` falsas, conferências novas), `docker/.env.prod.example`, `docs/operacao/implantacao.md`, `docs/operacao/checklist-inauguracao-minima.md`, `docs/operacao/backup-e-restauracao.md`, `docs/ARCHITECTURE.md` (§16).

**Tamanho:** ~45 min; 5 arquivos de produção (override, pré-voo, teste TLS, `.env.prod.example`) + documentos.

**Depende de:** Task 2 (variáveis `ZENY_ALERT_*`, serviços e comando de alerta de teste).

**Interfaces consumidas:** as das Tasks 1 e 2. Nenhuma produzida.
