# M8 E10 — Backup contínuo e restauração testada — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Cada `### Task` é uma fatia vertical: o desenvolvedor decide o passo a passo com TDD (teste ou autoteste antes do código), a partir do objetivo, dos critérios e das interfaces abaixo.

**Goal:** cumprir a RNF-07 e a ARCHITECTURE §15.3 no `docker/compose.yaml`: base completa diária e WAL contínuo do PostgreSQL num destino externo compatível com S3 (simulado por um segundo MinIO), espelho do bucket de anexos, e uma restauração em ponto no tempo testada por script num ambiente separado, com procedimento em `docs/operacao/backup-e-restauracao.md`.

**Architecture:** o `db` passa a usar uma imagem própria (`docker/postgres/Dockerfile`: `postgres:18` + pgBackRest do repositório PGDG que a imagem oficial já traz), com `archive_command` do pgBackRest e `archive_timeout` que limita o RPO. O serviço novo `backup` (mesma imagem, usuário `postgres`) é um *sidecar* do `db`: lê o volume de dados e o socket do `db`, cria o *stanza*, faz a base completa na subida (se não houver) e depois uma por dia, com retenção. O serviço `storage-mirror` espelha o bucket de anexos com `mc mirror --watch`. Em desenvolvimento, `backup-target` (MinIO com TLS de certificado gerado na primeira subida) faz o papel do storage externo; em produção (E11) um override troca o endpoint e a credencial pelo S3 da nuvem e desliga o `backup-target`. Toda configuração entra por variável de ambiente (`PGBACKREST_*` montadas no compose a partir de `ZENY_BACKUP_*`), nada de segredo em arquivo versionado.

**Tech Stack:** Docker Compose v2, PostgreSQL 18, pgBackRest 2.60.x (PGDG, Debian trixie), MinIO `pgsty/minio` e `mc`, bash/sh, `curl`/`jq`/`openssl`; reaproveita `docker/gate/gate-env.sh` e `docker/gate/lib-roteiro.sh`.

**Spec:** seção "E10 — Backup contínuo e restauração testada" de `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` (cópia em `etapa.md` do workspace), SPEC RNF-07 (§7), ARCHITECTURE §15.1–§15.3 e §16; notas do brain `ZenyHotelManager - Docker, observabilidade e CI` e `ZenyHotelManager - Ambiente, banco, chaves e build`.

**Riscos:** dado pessoal ou segredo (o backup e o espelho levam todo o banco, os anexos e os dados sensíveis; credenciais do destino e senha de cifragem do repositório); migração ou escrita destrutiva de dados (`down -v`, apagar volumes e `mc mirror --remove` nos scripts e no espelho).

## Global Constraints

- Nenhuma credencial no repositório: todas vêm do `docker/.env` (ignorado) por `${VAR:?defina VAR no docker/.env}`; o `docker/.env.example` traz os nomes, vazios, e os comandos `openssl` para gerá-los.
- RPO ≤ 1h (RNF-07): `archive_timeout` padrão de 300 s; o `backup` recusa subir (saída ≠ 0, mensagem nomeando a variável) com `ZENY_BACKUP_ARCHIVE_TIMEOUT` fora de 1..3600. RTO ≤ 4h, medido pelo script de restauração.
- Repositório do pgBackRest cifrado (`repo1-cipher-type=aes-256-cbc`, senha `ZENY_BACKUP_CIPHER_PASS`); transporte S3 sempre por HTTPS com verificação do certificado (em desenvolvimento, contra a CA gerada para o `backup-target`; nunca `repo1-storage-verify-tls=n`).
- Segredos nunca na linha de comando (ficariam em `ps`), nunca no log e nunca na saída dos scripts: o pgBackRest lê `PGBACKREST_*` do ambiente; o `mc` lê credencial da entrada padrão (como no `init-storage.sh`); os scripts de teste seguem o `secret`/`redact`/`leak_sweep` da `lib-roteiro.sh`.
- Scripts de teste com Docker seguem as regras do `docker/gate/README.md`: projeto Compose próprio (recusam `zeny` e qualquer projeto que já tenha contêiner, volume ou rede; nunca tocam `zeny-front`), env gerado fora do repositório pelo `gate-env.sh`, trava do workdir, `down -v --remove-orphans` por `trap` também em falha, e limite de tempo em todo comando que espera (`timeout`), sem laço sem teto. Um build pesado por vez (`free -g`); nunca `./gradlew --stop`.
- O `init-storage.sh` continua servindo ao `MinioContainer` dos testes: variável nova nele é opcional, e sem ela o comportamento atual não muda.
- O `compose.yaml` continua subindo com o `docker/.env.example` preenchido pelos comandos do cabeçalho; o gate (`docker/gate/run-gate.sh`) continua funcionando com o env do `gate-env.sh` (que passa a sortear também os segredos novos).
- Documentação e mensagens em pt-BR; nomes de serviço, variável e arquivo em inglês, no padrão `ZENY_*` existente.
- Comandos oficiais (`./gradlew build`) seguem verdes; a etapa não toca `src/main` nem `api/openapi.yaml`.

## Review Focus

- `docker/.env` antigo sem as variáveis novas: o `up` precisa falhar nomeando a variável que falta, não subir o `db` sem arquivamento.
- Volume `db-data` já existente (criado antes da etapa): o `db` com a imagem nova e `archive_mode=on` sobe sobre ele, e o `backup` cria o *stanza* e a primeira base sem intervenção.
- Destino externo fora do ar na subida ou durante a operação: o `db` não para (o WAL acumula e o `archive_command` repete), o `backup` registra a falha sem segredo no log e tenta de novo depois, sem laço apertado.
- Restauração que, sem querer, depende do volume ou do bucket original, ou que arquiva o WAL da nova linha do tempo no repositório de produção: o ambiente restaurado sobe com `archive_mode=off`.
- Objeto apagado no bucket de origem (expurgo da E16 ou compensação de upload): o espelho reflete a remoção sem perder a versão por um prazo (versionamento com expiração), e o documento diz como reaplicar o expurgo depois de restaurar.

---

### Task 1: Backup do PostgreSQL com pgBackRest e destino externo simulado

**Objetivo:** com `docker compose -f docker/compose.yaml up -d`, o `db` arquiva WAL continuamente e o `backup` faz a base completa no `backup-target` (MinIO com TLS), com RPO ≤ 1h configurado e testado.

**Áreas tocadas:** `docker/postgres/` (Dockerfile novo), `docker/backup/` (novo: entrada do `backup`, preparo do `backup-target` e geração do certificado, script de teste), `docker/compose.yaml`, `docker/.env.example`, `docker/gate/gate-env.sh` (+ `docker/gate/test/run-gate-selftest.sh` se a lista de variáveis geradas for conferida lá), `docker/gate/lib-roteiro.sh` (serviços novos na varredura de log, se a lista for fixa), `README.md` (variáveis novas).

**Tamanho:** ~60 min; ~9 arquivos.

**Depende de:** nenhuma.

**Decisões fixadas:**
- Ferramenta (H7): **pgBackRest**, do pacote `pgbackrest` do repositório PGDG já configurado na `postgres:18` (versão fixada no `apt-get install`, hoje `2.60.1-1.pgdg13+1`). WAL-G descartado: binário baixado do GitHub, sem repositório assinado.
- Imagem `zeny-postgres:dev` (`docker/postgres/Dockerfile`, `FROM postgres:18`), usada pelo `db`, pelo `backup` e pelo preparo de certificado; inclui `openssl` se a base não tiver o executável.
- `db`: mantém os `-c` atuais e acrescenta `archive_mode=on`, `archive_command='pgbackrest --stanza=zeny archive-push %p'` e `archive_timeout=${ZENY_BACKUP_ARCHIVE_TIMEOUT:-300}`; recebe as `PGBACKREST_*` do repositório (abaixo).
- `backup`: monta `db-data` (somente leitura, se o pgBackRest permitir; se exigir escrita, relate) no mesmo caminho do `db` e um volume de socket compartilhado com o `db` (`/var/run/postgresql`), `pg1-path=/var/lib/postgresql/18/docker`; na entrada (`docker/backup/backup-entrypoint.sh`): valida as variáveis, `stanza-create` (idempotente), `check`, base `full` se o `info` não mostrar nenhuma, e um laço que dorme até `ZENY_BACKUP_FULL_HOUR` (padrão `3`, hora UTC) e faz `backup --type=full`; em falha, espera 15 min e tenta de novo. Retenção `repo1-retention-full=${ZENY_BACKUP_RETENTION_FULL:-7}`.
- Repositório: `repo1-type=s3`, `repo1-s3-endpoint=${ZENY_BACKUP_S3_ENDPOINT:-backup-target}`, `repo1-storage-port=${ZENY_BACKUP_S3_PORT:-9000}`, `repo1-s3-bucket=${ZENY_BACKUP_S3_BUCKET:-zeny-backup}`, `repo1-s3-region=${ZENY_BACKUP_S3_REGION:-us-east-1}`, `repo1-s3-uri-style=path`, `repo1-path=/pgbackrest`, `repo1-s3-key`/`repo1-s3-key-secret` de `ZENY_BACKUP_S3_ACCESS_KEY`/`ZENY_BACKUP_S3_SECRET_KEY` (obrigatórias), `repo1-storage-ca-file` apontando para a CA do volume de certificados em desenvolvimento (`ZENY_BACKUP_S3_CA_FILE`, vazio = CAs do sistema), `repo1-cipher-type=aes-256-cbc`, `repo1-cipher-pass=${ZENY_BACKUP_CIPHER_PASS:?…}`.
- `backup-target` (só desenvolvimento): `pgsty/minio` na mesma versão do `storage`, sem porta publicada, com TLS a partir de um volume de certificados gerado uma vez por um serviço de uso único (CA própria + certificado para `backup-target`; reaproveita se já existir); root em `ZENY_BACKUP_TARGET_ROOT_USER`/`ZENY_BACKUP_TARGET_ROOT_PASSWORD`; um serviço de preparo (`backup-target-init`) cria os buckets `zeny-backup` e o do espelho (Task 2 usa `ZENY_BACKUP_FILES_BUCKET`, padrão `zeny-files-mirror`) e o usuário `ZENY_BACKUP_S3_ACCESS_KEY` com política só desses dois buckets. Os nomes de serviço são `backup`, `backup-target`, `backup-target-certs` e `backup-target-init`.
- `gate-env.sh` passa a sortear `ZENY_BACKUP_CIPHER_PASS`, `ZENY_BACKUP_S3_SECRET_KEY` e `ZENY_BACKUP_TARGET_ROOT_PASSWORD` (e, na Task 2, `ZENY_STORAGE_MIRROR_SECRET_KEY`), sem imprimir valores.

**Interfaces (produz):**
- `docker/backup/run-backup-test.sh <workdir> <porta> [projeto]`: ciclo completo no padrão do `run-gate.sh` (trava, env pelo `gate-env.sh`, `up -d --build`, espera, seções pelo `run_sections` da `lib-roteiro.sh`, `down -v` por `trap`); sai 0 só com todas as conferências verdes e imprime um resumo sem segredos. Seções desta task: `1. base completa` e `2. RPO`. As Tasks 2 e 3 acrescentam seções a ele.
- Função utilitária para rodar o pgBackRest dentro do `backup` (ex.: `pgbr <args…>` = `docker compose -p "$P" … exec -T backup pgbackrest --stanza=zeny <args…>`), usada pelas Tasks seguintes.

**Critérios de aceite:**
- [ ] Subida limpa faz a base completa no destino externo simulado → `docker/backup/run-backup-test.sh <workdir fora do repo> <porta livre>` seção 1: `pgbackrest info --output=json` com ao menos uma base `full` e o `archive` com mínimo e máximo; `pgbackrest check` sai 0.
- [ ] RPO: um registro gravado depois da base tem o segmento de WAL dele arquivado em até `archive_timeout` + 60 s sem `pg_switch_wal()` manual → seção 2 (com o padrão de 300 s; compara `pg_walfile_name(pg_current_wal_lsn())` do momento da escrita com `pg_stat_archiver.last_archived_wal` e com o `archive` do `info`).
- [ ] `ZENY_BACKUP_ARCHIVE_TIMEOUT=7200` e variável obrigatória vazia são recusadas com mensagem nomeando a variável → caso no autoteste do script ou `docker compose … config -q` / subida do `backup` com saída ≠ 0, conferido pelo script.
- [ ] Repositório cifrado: um arquivo do repositório baixado do `backup-target` com `mc cat` não começa com o cabeçalho de arquivo do pgBackRest em texto claro (ou `pgbackrest info` mostra `cipher: aes-256-cbc`) → seção 1.
- [ ] O gate continua montável: `bash docker/gate/test/run-gate-selftest.sh` e `bash docker/gate/lib-selftest.sh` saem 0; `docker compose -f docker/compose.yaml -f docker/gate/compose.gate.yaml --env-file <env do gate-env.sh> config -q` sai 0.
- [ ] Nenhum segredo no repositório e na saída: `git grep` pelos valores sorteados no teste não acha nada; a varredura do script (log de todos os serviços do projeto, inclusive os novos) não acha nenhum valor registrado com `secret`.

### Task 2: Espelho do bucket de anexos no destino externo

**Objetivo:** todo objeto do bucket `ZENY_STORAGE_BUCKET` do `storage` aparece no bucket de espelho do destino externo, inclusive os gravados depois da subida, e a remoção na origem é espelhada sem perder a versão por um prazo.

**Áreas tocadas:** `docker/storage/init-storage.sh` (usuário de leitura opcional), `docker/backup/` (entrada do `storage-mirror`), `docker/compose.yaml`, `docker/.env.example`, `docker/gate/gate-env.sh`, `docker/backup/run-backup-test.sh` (seção 3), `README.md`.

**Tamanho:** ~40 min; ~6 arquivos.

**Depende de:** Task 1 (`backup-target`, `backup-target-init`, `run-backup-test.sh`, `gate-env.sh` com as variáveis de backup).

**Decisões fixadas:**
- `init-storage.sh`: com `ZENY_STORAGE_MIRROR_ACCESS_KEY`/`ZENY_STORAGE_MIRROR_SECRET_KEY` definidas, cria (idempotente) um usuário de serviço com política só de leitura do bucket (`s3:GetBucketLocation`, `s3:ListBucket`, `s3:GetObject`); sem elas, nada muda (o `MinioContainer` dos testes não as passa). Recusa a chave igual ao root ou à da `api`.
- `storage-mirror`: imagem `pgsty/minio` (a mesma do `storage`), roda `docker/backup/mirror-entrypoint.sh`: aliases `src` (usuário de leitura) e `dst` (`ZENY_BACKUP_S3_*`, TLS verificado contra a mesma CA de desenvolvimento, nunca `--insecure`), credenciais pela entrada padrão; `mc mirror --watch --overwrite --remove src/<bucket> dst/${ZENY_BACKUP_FILES_BUCKET:-zeny-files-mirror}`; se o `mc` sair, espera 60 s e recomeça (a cópia inicial reconcilia o que mudou no intervalo). Depende do `storage-init` concluído e do `backup-target-init`.
- Bucket de espelho com versionamento e expiração das versões não correntes em `ZENY_BACKUP_FILES_NONCURRENT_DAYS` (padrão `30`), configurados pelo `backup-target-init` em desenvolvimento (em produção, pela E11 no S3 da nuvem). Se o `pgsty/minio` em disco único não aceitar versionamento, use `mirror` sem `--remove`, registre no relatório como DONE_WITH_CONCERNS e o documento da Task 3 diz que o expurgo se reaplica no espelho.

**Critérios de aceite:**
- [ ] Objeto gravado no `storage` depois da subida aparece no espelho com o mesmo conteúdo (sha256) em até 120 s → `run-backup-test.sh` seção 3.
- [ ] Objeto apagado na origem some da listagem corrente do espelho e continua recuperável como versão não corrente → seção 3 (`mc ls --versions`), ou o desvio registrado conforme a regra acima.
- [ ] O usuário de leitura não grava nem apaga na origem (tentativa com `mc` recusada) → seção 3.
- [ ] `init-storage.sh` sem as variáveis novas se comporta como antes → `./gradlew test --tests '*Storage*'` (ou os testes que usam o `MinioContainer`) verde, com o comando exato e a contagem no relatório.

### Task 3: Restauração em ponto no tempo testada e procedimento documentado

**Objetivo:** um script recupera, num ambiente separado e sem os volumes originais, o banco até um instante escolhido e os anexos a partir do espelho, com a `api` em readiness `UP`, contagens conferidas, valor cifrado lido e anexos baixados, em tempo medido abaixo de 4h; o procedimento fica em `docs/operacao/backup-e-restauracao.md`.

**Áreas tocadas:** `docker/backup/` (override do ambiente restaurado e seções de restauração no `run-backup-test.sh`), `docs/operacao/backup-e-restauracao.md` (novo), `docs/ARCHITECTURE.md` (§15.1 lista os serviços novos; §15.3 remete ao documento), `README.md`, `docker/gate/README.md` (se a `lib-roteiro.sh` ou o `gate-env.sh` mudaram de uso).

**Tamanho:** ~60 min; ~5 arquivos.

**Depende de:** Task 1 e Task 2.

**Decisões fixadas:**
- Fluxo das seções novas do `run-backup-test.sh` (no mesmo projeto de origem): `4. carga` pela API, pelo proxy, com os helpers da `lib-roteiro.sh` (login e troca de senha do admin, um hóspede com `sensitiveData` cifrado, um anexo comum e um sensível pelo `POST /files`, como no `m5-roteiro.sh` e no `m6-roteiro.sh`); grava as contagens de controle (linhas de `guests.guest`, `files.stored_file`, `iam` de usuários e o total do `flyway_schema_history` com a última versão) e o instante `T` (UTC, do relógio do banco); depois de `T`, grava um marcador (ex.: um segundo hóspede) que **não** pode aparecer na restauração; espera o WAL de `T` arquivado e o espelho dos dois anexos. `5. restauração`: derruba `db`, `storage`, `api` e `proxy` da origem **e apaga os volumes `db-data` e `storage-data`** (o `backup-target` fica: é o destino externo); sobe o ambiente restaurado num **segundo projeto** (`<projeto>-restore`), com volumes novos, que alcança o `backup-target` por uma rede externa declarada no override `docker/backup/compose.restore.yaml`; um serviço de uso único roda `pgbackrest restore --type=time --target="<T>" --target-action=promote` no volume vazio; o `db` restaurado sobe com `archive_mode=off` (não grava no repositório de origem); um serviço de uso único copia `dst/<espelho>` para o bucket do `storage` novo; a `api` sobe com as mesmas chaves (`ZENY_ENCRYPTION_*`, `ZENY_JWT_*`) e senhas do env. `6. conferência`: readiness `UP`; contagens iguais às de `T`; marcador ausente; `flyway_schema_history` igual; login do admin com a senha trocada; `sensitiveData` do hóspede lido igual ao gravado; anexo comum baixado pela URL assinada e o sensível pelo conteúdo da API, ambos com o sha256 do original; tempo da restauração (do início da seção 5 ao fim da 6) impresso em segundos e conferido < 14400. Os dois projetos caem por `down -v` no `trap`.
- Documento `docs/operacao/backup-e-restauracao.md`, em pt-BR: o que é copiado e para onde (serviços, variáveis, retenção, RPO e como o `archive_timeout` o garante, RTO), como conferir o backup (`pgbackrest info`/`check`, idade da última base e do último WAL, conteúdo do espelho; verificação diária manual até a E18), restauração em ponto no tempo passo a passo em servidor novo (o mesmo fluxo do script, com comandos), restauração só dos anexos, depois de restaurar (nova base completa, reativar arquivamento, reaplicar o expurgo da E16 e conferir que o espelho não reintroduziu anexos expurgados), periodicidade do teste (mensal e a cada mudança de versão do PostgreSQL ou do pgBackRest, com `run-backup-test.sh`), e **onde ficam as chaves fora do servidor**: `ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS` e a credencial do destino, num cofre de senhas do responsável e numa cópia offline, nunca no mesmo storage do backup, porque sem elas a restauração não serve.

**Critérios de aceite:**
- [ ] `docker/backup/run-backup-test.sh <workdir> <porta>` sai 0 com as seções 1 a 6 verdes e imprime o tempo da restauração (s) → saída do script anexada ao relatório.
- [ ] A restauração não usa os volumes originais → a seção 5 confere, antes de subir o projeto restaurado, que `db-data` e `storage-data` da origem não existem (`docker volume inspect` sai ≠ 0).
- [ ] O marcador gravado depois de `T` não está no banco restaurado, e as contagens de `T` batem → seção 6.
- [ ] Valor cifrado lido e anexos comum e sensível baixados no ambiente restaurado → seção 6.
- [ ] `docs/operacao/backup-e-restauracao.md` cobre backup, restauração, verificação, periodicidade, chaves fora do servidor e expurgo da E16 → leitura do documento contra esta lista (a revisão final confere).
- [ ] `./gradlew build` verde (rodado pelo orquestrador no gate de integração).
