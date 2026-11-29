# Backup e restauração

Procedimento de operação do backup do Zeny Hotel Manager (RNF-07, ARCHITECTURE §15.3): o que é copiado e para onde, como conferir, como restaurar o banco até um instante e os anexos, e o que cuidar antes e depois. A ferramenta é o **pgBackRest** (hipótese H7, decidida na E10 do M8). O teste que prova este procedimento é o `docker/backup/run-backup-test.sh`.

Resumo dos números: **RPO ≤ 1 h** (na configuração padrão, ~5 min), **RTO ≤ 4 h** (medido pelo teste; a base de teste é pequena, então ele mede o fluxo, não o tamanho de uma base de produção: meça de novo com o banco real, ver "Periodicidade").

## O que o Backup copia e para onde

| O quê | Quem copia | Para onde | Como |
|---|---|---|---|
| Banco PostgreSQL (todos os schemas) | `db` (WAL) e `backup` (base completa) | repositório do pgBackRest no destino externo, bucket `ZENY_BACKUP_S3_BUCKET` (padrão `zeny-backup`) | `archive_command` do `db` envia cada segmento de WAL; o `backup` faz uma base completa na subida (se não houver nenhuma) e depois uma por dia, às `ZENY_BACKUP_FULL_HOUR` (UTC, padrão 3) |
| Anexos (bucket do `storage`, `ZENY_STORAGE_BUCKET`) | `storage-mirror` | bucket de espelho do destino, `ZENY_BACKUP_FILES_BUCKET` (padrão `zeny-files-mirror`) | `mc mirror --watch --overwrite --remove`; o bucket de espelho é versionado |

O destino é um storage compatível com S3, por HTTPS com o certificado verificado. Em desenvolvimento é o `backup-target` (um segundo MinIO com CA própria, profile `backup-target-local`); em produção é o S3 da nuvem (E11, seção "Destino na nuvem (produção)" abaixo): `COMPOSE_PROFILES` vazio, `ZENY_BACKUP_S3_ENDPOINT`, `_PORT` (443), `_BUCKET`, `_REGION`, `ZENY_BACKUP_S3_URI_STYLE` e as credenciais, e `ZENY_BACKUP_S3_CA_FILE` sem definir (valem as CAs do sistema; o pgBackRest usa `/etc/ssl/certs/ca-certificates.crt`). O repositório é **cifrado** (`aes-256-cbc`, senha `ZENY_BACKUP_CIPHER_PASS`): o destino só guarda bytes ilegíveis do banco. Os anexos sensíveis já estão cifrados no bucket (`ZENY_ENCRYPTION_KEYS`), então o espelho também só leva bytes ilegíveis deles; os anexos comuns seguem em claro no espelho (proteja o acesso ao destino).

Variáveis (todas comentadas no `docker/.env.example`):

- `ZENY_BACKUP_CIPHER_PASS`, `ZENY_BACKUP_S3_ACCESS_KEY`, `ZENY_BACKUP_S3_SECRET_KEY`, `ZENY_STORAGE_MIRROR_ACCESS_KEY`, `ZENY_STORAGE_MIRROR_SECRET_KEY`: sem padrão; vazias, o compose não sobe e nomeia a variável. Um `docker/.env` de antes da E10 do M8 precisa delas, de `COMPOSE_PROFILES` (só em desenvolvimento) e, no desenvolvimento, de `ZENY_BACKUP_TARGET_ROOT_USER`/`_PASSWORD`; gere os segredos com os comandos do cabeçalho do `.env.example`.
- `ZENY_BACKUP_S3_URI_STYLE` (padrão `path`; `path` ou `host`, outro valor é recusado): como o pgBackRest e o espelho montam a URL do bucket, conforme o provedor (ver a seção da nuvem). `ZENY_BACKUP_FILES_S3_ACCESS_KEY`/`_SECRET_KEY`: a credencial própria do espelho (e da restauração dos anexos); vazias, valem as `ZENY_BACKUP_S3_*`.
- `ZENY_BACKUP_RETENTION_FULL` (padrão 7): bases completas mantidas; o pgBackRest descarta as mais antigas e o WAL que só elas usavam. Com uma base por dia, é uma semana de pontos no tempo.
- `ZENY_BACKUP_FILES_NONCURRENT_DAYS` (padrão 30): quanto tempo a versão apagada de um anexo continua recuperável no espelho.
- `ZENY_BACKUP_ARCHIVE_TIMEOUT` (padrão 300 s, de 1 a 3600): ver o RPO abaixo.

**RPO.** O `db` arquiva um segmento de WAL (16 MiB) quando enche e, com atividade, também a cada `archive_timeout` segundos (`ZENY_BACKUP_ARCHIVE_TIMEOUT`, padrão 300). Por isso, na pior hora, o que ainda não está no repositório são os últimos `archive_timeout` segundos mais o tempo de envio: ~5 min no padrão. O `db` e o `backup` recusam subir com um valor fora de 1..3600, e a seção 2 do `run-backup-test.sh` mede um segmento novo chegando ao repositório sozinho em até `archive_timeout + 60` s. Um banco parado não gera WAL e não precisa dele. Cuidado: o destino fora do ar aumenta o atraso (ver "Riscos de operação").

**RTO.** É o tempo de (a) baixar e aplicar a base completa e o WAL até o alvo, (b) copiar os anexos do espelho e (c) subir a `api`. O teste imprime `TEMPO DA RESTAURAÇÃO` em segundos e falha se passar de 14400 (4 h). Com a base de teste (30 MB) leva menos de 1 min; num banco real, o tempo cresce com o tamanho da base, do WAL e dos anexos e com a banda até o destino.

## Destino na nuvem (produção)

Em produção o destino é o S3 da nuvem do usuário, só por variáveis do `docker/.env` do host (modelo em `docker/.env.prod.example`; `docker/prod/preflight.sh` recusa o endpoint de teste, o profile `backup-target-local` e a CA do destino de teste). O provedor, os buckets e as credenciais são ação do usuário (`docs/operacao/checklist-inauguracao-minima.md`).

**Imutabilidade do backup (decisão da E11, ARCHITECTURE §15.3).** O repositório do pgBackRest e o espelho precisam sobreviver a quem tomar o host e usar as credenciais que ele guarda. Por isso:

1. **Dois buckets** (`ZENY_BACKUP_S3_BUCKET` para o repositório, `ZENY_BACKUP_FILES_BUCKET` para o espelho), **ambos com versionamento ligado** e regra de ciclo de vida que **expira as versões não correntes em 30 dias** (o espelho já faz isso no `backup-target` de desenvolvimento; na nuvem a configuração é do usuário no provedor).
2. **Duas credenciais**, uma do pgBackRest (`ZENY_BACKUP_S3_ACCESS_KEY`/`_SECRET_KEY`, só o bucket do repositório) e uma do espelho (`ZENY_BACKUP_FILES_S3_ACCESS_KEY`/`_SECRET_KEY`, só o bucket de espelho). Cada uma com listar, ler, gravar e apagar **objeto** (`s3:GetObject`, `s3:PutObject`, `s3:DeleteObject`, `s3:ListBucket`, `s3:GetBucketVersioning`, `s3:ListBucketVersions`), e **sem** `s3:DeleteObjectVersion`, `s3:PutBucketVersioning`, `s3:PutLifecycleConfiguration`, `s3:PutBucketPolicy` nem permissão de contornar retenção. O `s3:DeleteObject` com o bucket versionado só põe um marcador de exclusão: o `expire` do pgBackRest e o `--remove` do espelho continuam funcionando.
3. **Efeito:** uma credencial vazada apaga apenas a versão corrente dos objetos; a anterior fica recuperável por 30 dias, tempo para o responsável perceber e restaurar a versão.

Alternativa descartada: **Object Lock**. Depende do provedor, obriga a definir a retenção na criação do bucket e briga com o `expire` do pgBackRest (que precisa apagar a base e o WAL vencidos) e com o `--remove` do espelho.

**Estilo de URI.** `ZENY_BACKUP_S3_URI_STYLE=path` (URL `https://endpoint/bucket/...`) serve ao MinIO e à maioria dos S3 compatíveis; `host` (URL `https://bucket.endpoint/...`) é o do AWS S3 e de alguns provedores. Vale para o pgBackRest e para o espelho; consulte a documentação do provedor. Estilo errado aparece já no `pgbackrest check` da primeira subida (erro de bucket ou de assinatura), antes de qualquer dado real.

**Antes de abrir.** Rode `docker/backup/run-backup-test.sh` **na VPS** (ou numa máquina com a mesma imagem), com o destino de teste dele, antes de apontar o ambiente para o bucket real: ele prova que a imagem, o fluxo de restauração e o RTO funcionam no servidor. Depois da primeira subida com o bucket real, confira a primeira cópia (`docs/operacao/implantacao.md`, "Primeira cópia do backup"). Faça também, uma vez, o teste do provedor: com a credencial do pgBackRest, apagar uma versão (`s3:DeleteObjectVersion`) e alterar a política do bucket têm de ser **negados**.

## Verificação do backup (alertas e conferência semanal)

Os alertas `zeny-backup` (E18; `implantacao.md`, seção "Alertas") avisam por e-mail base completa velha ou ausente, arquivamento do WAL falhando ou parado e coletor de métricas mudo. A conferência manual abaixo fica **semanal** (e depois de qualquer incidente): ela olha o que o alerta não vê (a contagem do espelho, o disco do `db`, o `check` do repositório). Os comandos usam `$DC`, a composição em uso: na VPS de produção, a base mais o `docker/compose.prod.yaml` (a mesma definição de `implantacao.md`, "Instalação", passo 2); no desenvolvimento, só a base.

```bash
cd <raiz do repositório>
DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"   # produção (VPS)
# DC="docker compose -f docker/compose.yaml"                            # desenvolvimento
$DC ps backup storage-mirror          # os dois em execução (o healthy do backup só diz que a primeira base existe; a idade da base está no info, abaixo)
$DC exec backup pgbackrest --stanza=zeny check
$DC exec backup pgbackrest --stanza=zeny info
```

Na produção, não use a base sozinha (`docker compose -f docker/compose.yaml ...`): sem o `docker/compose.prod.yaml`, o Compose enxerga a configuração de desenvolvimento (imagens com a tag `:dev`, o Caddyfile local, sem rotação de log), e um `up` com ela recriaria os serviços nessa configuração, construindo a imagem `:dev` da árvore atual se ela não existir.

- `check` sai 0 (o `db` arquiva e o `backup` alcança o repositório). Saída diferente de 0: o arquivamento está quebrado; veja `$DC logs db backup` (o pgBackRest nunca escreve segredos no log).
- **Idade da última base completa**: no `info`, `full backup` com `timestamp stop` de menos de 25 h (a base é diária). Mais velha: veja `$DC logs backup` (o serviço registra a falha e tenta de novo em 15 min).
- **Idade do último WAL**: `info` mostra `wal archive min/max`; o `max` tem de acompanhar o segmento atual. Em SQL: `SELECT last_archived_wal, last_archived_time, last_failed_wal, last_failed_time FROM pg_stat_archiver;` (`last_archived_time` de poucos minutos; `last_failed_time` vazio ou anterior ao arquivado).
- **Disco do `db`** (o WAL que não saiu fica no `pg_wal`): `$DC exec db du -sh /var/lib/postgresql/18/docker/pg_wal` e `df -h` do volume. Crescendo sem parar = o destino está fora do ar ou recusando.
- **Espelho dos anexos**: `$DC logs --tail 20 storage-mirror` (sem `RECUSA` nem erro repetido) e a contagem do espelho contra o banco:
  ```bash
  $DC exec storage-mirror \
      sh -c 'mc ls --recursive "dst/$ZENY_BACKUP_FILES_BUCKET" | wc -l'
  $DC exec db sh -c \
      'psql -At -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT count(*) FROM files.stored_file WHERE deleted_at IS NULL"'
  ```
  Os dois números ficam próximos (diferença de objetos recém-gravados, que chegam em segundos).
- **Conteúdo do destino**: no console ou no `mc` do destino, o bucket `zeny-backup` tem `pgbackrest/backup/zeny/` e `pgbackrest/archive/zeny/` com objetos recentes.
- Monitor externo do host (a cargo do responsável): alerta se o `check` falhar ou se o `pg_wal` passar de um limite do disco.

## Restauração em ponto no tempo (servidor novo)

Use quando o banco ou o servidor se perderam, ou para voltar a um instante anterior a um erro. O fluxo é o mesmo da seção 7 do `run-backup-test.sh`; o override `docker/backup/compose.restore.yaml` traz os serviços de uso único `restore-db` e `restore-files` e faz o `db` restaurado subir **sem arquivar** (`archive_mode=off`), para a nova linha do tempo nunca ser gravada por engano no repositório de origem.

**0. Antes de começar**

1. Escolha o instante `T` em UTC (`AAAA-MM-DD HH:MM:SS+00`), logo antes do problema; deve estar depois da primeira base completa mantida e antes do último WAL arquivado (`pgbackrest info`).
2. Traga as chaves de fora do servidor (ver "Chaves fora do servidor"): sem `ZENY_BACKUP_CIPHER_PASS` o repositório não abre, e sem `ZENY_ENCRYPTION_KEYS` e `ZENY_JWT_KEYS` o banco restaurado não serve.
3. No servidor novo, o repositório do código na mesma versão do que gerou o backup e um `docker/.env` com **os mesmos** `ZENY_ENCRYPTION_*`, `ZENY_JWT_*`, `ZENY_BACKUP_*` (cifragem e credencial do destino) e `ZENY_DB_*` (as senhas dos papéis do banco ficam dentro do banco restaurado; a `api` precisa das mesmas), e `ZENY_DB_ADMIN_USERNAME`, `ZENY_DB_MIGRATION_USERNAME` e `ZENY_DB_NAME` iguais. A restauração roda com o **superusuário** (`ZENY_DB_ADMIN_*`, o `POSTGRES_USER` do `db` restaurado; o override da restauração o passa ao pgBackRest como `PGBACKREST_PG1_USER`); o dono dos schemas e a aplicação só voltam a ser usados depois, pelo `migrate` e pela `api`.
4. **Pare o espelho dos anexos** onde ele ainda rode: `$DC stop storage-mirror` (o `$DC` de "Verificação do backup": na VPS, a base mais o `docker/compose.prod.yaml`). Com o `--remove`, um storage vazio ou meio restaurado apagaria da listagem corrente do espelho o que ainda não voltou (o espelho recusa só o caso "origem vazia e destino cheio"; as versões apagadas ficam recuperáveis por `ZENY_BACKUP_FILES_NONCURRENT_DAYS`, ver "Riscos de operação"). Não suba o `storage-mirror` do ambiente restaurado até conferir tudo.
5. O `backup` também fica parado: ele monta o `db-data`, e o banco restaurado não pode arquivar até a decisão do passo "Depois de restaurar".

**1. Restaurar o banco** (volume `db-data` novo e vazio; nunca o antigo):

```bash
export ZENY_RESTORE_TARGET='2026-11-28 14:30:00+00'     # o T
F="-f docker/compose.yaml -f docker/backup/compose.restore.yaml"
docker compose $F build db                                # a imagem com o pgBackRest
docker compose $F run --rm --no-deps -e ZENY_RESTORE_TARGET="$ZENY_RESTORE_TARGET" restore-db
```

O `restore-db` roda `pgbackrest restore --type=time --target=<T> --target-action=promote`: escolhe a base completa anterior a `T` e prepara o cluster para aplicar o WAL até `T` e promover. Num volume vazio o pgBackRest cria o diretório do cluster sozinho. Sem `ZENY_RESTORE_TARGET`, restaura até o fim do WAL arquivado.

**2. Subir o banco e o storage restaurados**

```bash
docker compose $F up -d --wait db storage
docker compose $F run --rm --no-deps storage-init       # o bucket e o usuário de serviço da api
docker compose $F logs db | grep -E 'recovery stopping|archive recovery complete|ready to accept'
```

O `db` restaurado precisa das variáveis `PGBACKREST_*` (o override as traz): é ele que lê o WAL do repositório (`restore_command`, `archive-get`) durante a recuperação. O log mostra `recovery stopping before commit ...` (parou no alvo) e `archive recovery complete`. Um `FATAL` dizendo que o WAL pedido não existe quer dizer que o segmento com `T` ainda não foi arquivado ou que `T` é posterior ao último WAL: escolha um `T` anterior.

**3. Restaurar os anexos**: ver a próxima seção (o `restore-files` roda aqui, antes da `api`).

**4. Subir a aplicação e conferir**

```bash
docker compose $F up -d api proxy prometheus alertmanager
curl -fs http://localhost/actuator/health/readiness        # {"status":"UP"}
```

Confira: login do administrador com a senha que valia em `T` (a senha do `ZENY_ADMIN_PASSWORD` só vale no primeiro boot, o override a deixa vazia), um hóspede com documento (`POST /api/v1/guests/{id}/documents/{documentId}/reveal` lê o valor cifrado), um anexo comum e um sensível baixados pela URL assinada (`GET /api/v1/files/{id}/download-url`), e as contagens de hóspedes, anexos e usuários contra o que se sabe de `T`. O teste confere exatamente isso.

**Restauração na VPS (composição de produção).** Os comandos acima usam a composição de desenvolvimento. Numa VPS de produção, use a **composição do trio** (base + produção + restauração), com o `docker/.env` de produção do servidor novo (modelo em `docker/.env.prod.example`, `docker/prod/preflight.sh` com saída 0) e as diferenças abaixo:

```bash
export ZENY_RESTORE_TARGET='2026-11-28 14:30:00+00'     # o T
export ZENY_POSTGRES_IMAGE="zeny-postgres:$ZENY_VERSION"  # o restore-db usa pull_policy: never e não tem a tag padrão em produção
F="-f docker/compose.yaml -f docker/compose.prod.yaml -f docker/backup/compose.restore.yaml"
docker compose $F config -q                                # sai 0 e nada na tela (sem -q imprimiria segredos)
docker compose $F build db                                 # as imagens com a tag ZENY_VERSION (ou docker load)
docker compose $F run --rm --no-deps -e ZENY_RESTORE_TARGET="$ZENY_RESTORE_TARGET" restore-db
docker compose $F up -d --wait db storage
docker compose $F run --rm --no-deps storage-init
docker compose $F run --rm --no-deps restore-files
docker compose $F up -d api proxy prometheus alertmanager
curl -fsS https://<domínio>/actuator/health/readiness     # {"status":"UP"}: o proxy de produção só responde por HTTPS (a porta 80 redireciona)
```

- O `ZENY_BACKUP_S3_*` do `.env` aponta o bucket **real**; `ZENY_ADMIN_PASSWORD` fica vazia (o override da restauração a esvazia).
- O DNS do domínio já tem de apontar para a VPS nova para o Caddy obter o certificado (use o staging do Let's Encrypt na primeira subida, como em `implantacao.md`).
- **Ordem para religar o backup:** o `backup` e o `storage-mirror` **não** sobem neste passo (nem o `up -d api proxy` os arrasta). Só depois de conferir o sistema, siga "Depois de restaurar": suba o `db` sem o override da restauração (`archive_mode=on`), confira `pgbackrest check`, faça a base completa na nova linha do tempo e então `up -d backup storage-mirror`, com o `storage-mirror` por último.

**Teste em ambiente separado, na mesma máquina do desenvolvimento.** O `run-backup-test.sh` faz o mesmo fluxo com o destino simulado: o projeto restaurado (`<projeto>-restore`) entra na rede do projeto de origem só com o `db` e os serviços de uso único, por `docker/backup/compose.restore-local.yaml`, e lê a CA do volume de certificados de lá. O `storage` restaurado fica fora dessa rede. Esse arquivo é só do teste: em produção o destino é o S3 da nuvem, alcançável de qualquer rede.

## Restauração só dos anexos

Para recuperar o bucket de anexos sem tocar no banco (storage perdido, volume corrompido), com o banco e a `api` de pé:

1. `$DC stop storage-mirror` (obrigatório, ver o passo 4 do "Antes de começar").
2. Suba o `storage` novo, rode o `storage-init` (cria o bucket vazio e o usuário da `api`) e copie o espelho:
   ```bash
   F="-f docker/compose.yaml -f docker/backup/compose.restore.yaml"
   docker compose $F up -d storage && docker compose $F run --rm --no-deps storage-init
   docker compose $F run --rm --no-deps restore-files
   ```
   O `restore-files` copia **a versão corrente** de cada objeto do espelho para o bucket (`mc mirror --overwrite`, sem `--remove`): o que o espelho não tem como corrente (apagado na origem) não volta.
3. Confira a contagem do espelho contra `files.stored_file` (comando da verificação semanal) e baixe um anexo comum e um sensível.
4. Só então `$DC up -d storage-mirror`.

**Recuperar uma versão apagada ou sobrescrita no espelho** (por exemplo, o espelho foi religado cedo demais e removeu objetos): com o `mc` do destino (o alias do `storage-mirror` já traz a credencial):

```bash
MC="$DC exec storage-mirror mc"
$MC ls --versions "dst/zeny-files-mirror/<chave>"                          # as versões e a marca de exclusão
$MC cp --version-id <id> "dst/zeny-files-mirror/<chave>" "dst/zeny-files-mirror/<chave>"   # traz a versão de volta como corrente
$MC cp --rewind 7d --recursive dst/zeny-files-mirror/ <destino local ou bucket>            # tudo como estava há 7 dias
```

(As versões não correntes expiram em `ZENY_BACKUP_FILES_NONCURRENT_DAYS`; depois disso, só o que o espelho ainda tem como corrente.)

## Depois de restaurar

1. **Nova base completa e arquivamento.** O ambiente restaurado sobe com `archive_mode=off` e o `backup` parado. Quando decidir que ele é o servidor de verdade: derrube o override da restauração e suba a composição normal, de modo que o `db` volte com `archive_mode=on`, confira `pgbackrest check` e **faça uma base completa na hora**. Na VPS de produção, a composição normal é a base mais o `docker/compose.prod.yaml` (o `$DC` de "Verificação do backup"); no desenvolvimento, só a base:

   ```bash
   # produção (VPS): as imagens com a tag ZENY_VERSION já estão no host (passo "Restauração na VPS")
   DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"
   $DC up -d --no-build db backup prometheus alertmanager
   # desenvolvimento:
   # DC="docker compose -f docker/compose.yaml"; $DC up -d db backup prometheus alertmanager
   $DC exec backup pgbackrest --stanza=zeny check
   $DC exec backup pgbackrest --stanza=zeny backup --type=full
   $DC exec backup pgbackrest --stanza=zeny info
   ```

   Por quê: a recuperação criou uma nova linha do tempo (`T` promove o banco numa timeline nova), e só a base completa nova garante um ponto de partida limpo dela. Este passo não faz parte do script de teste; confira o `check` e o `info` depois dele.
2. **Reaplicar o expurgo manualmente** (próxima seção): o banco voltou a `T`, e tudo o que foi apagado depois dele reapareceu.
3. **Conferir que o espelho não reintroduziu anexos expurgados**: o `restore-files` só copia versões correntes, mas um anexo expurgado na origem depois do último ciclo do espelho (ou com o espelho parado) ainda pode estar nele. Compare os dois lados (objetos do espelho sem linha em `files.stored_file` são sobras; a limpeza de órfãos da `api` e o expurgo cuidam do banco, e as sobras do bucket se removem com `mc rm`).
4. Religue o `storage-mirror` e o `backup` (`$DC up -d --no-build storage-mirror backup`, com o `$DC` do passo 1) e confira a verificação semanal e o e-mail de alerta de teste (`implantacao.md`, "Alertas"; o `ZenyBackupDown` dispara enquanto o `backup` está parado, e é esperado). O espelho recusa o `--remove` com a origem vazia e o destino cheio e, depois dessa **recusa**, segue **sem `--remove`** até o `mc` sair: o expurgo na origem não é refletido no espelho nesse intervalo. Se o espelho estiver nesse estado (o log mostra `RECUSA`), reinicie-o depois de restaurar os anexos (`$DC restart storage-mirror`): ao recomeçar ele reavalia a origem e volta ao `--remove`.
5. Registre `T`, o tempo e o motivo da restauração.

## Expurgo (LGPD): o dado apagado continua no backup e no espelho por um prazo

O expurgo automático dos dados sensíveis da FNRH (raça/cor, deficiência e descrição do gênero, RN-19, prazo da Q-07: 30 dias depois da última estadia, M8 E16) roda semanalmente (`guests-sensitive-data-purge`) e nasce em `SIMULATE` em produção (`implantacao.md`, "Expurgo dos dados sensíveis da FNRH"). Os anexos órfãos do `files` têm o job deles (`FileOrphanPurge`); o resto do apagamento a pedido do titular é pelos fluxos manuais (abaixo). O expurgo age sobre o banco e o bucket de origem. As cópias seguem os seus prazos:

- **No backup do banco**: até `ZENY_BACKUP_RETENTION_FULL` bases completas (7, uma semana). Um dado expurgado hoje continua legível numa restauração de ponto no tempo anterior ao expurgo por até esse prazo (as bases mais velhas e o WAL delas são descartados pelo pgBackRest). O repositório é cifrado; quem o abre precisa de `ZENY_BACKUP_CIPHER_PASS`.
- **No espelho dos anexos**: a versão apagada na origem fica não corrente por `ZENY_BACKUP_FILES_NONCURRENT_DAYS` (30 dias) e depois expira. Um anexo sensível está cifrado, e sem `ZENY_ENCRYPTION_KEYS` a versão não abre.

Se o titular exigir apagamento imediato, a regra é: expurgue na origem, registre o pedido e espere os prazos acima ou, com decisão do responsável, reduza o prazo (`ZENY_BACKUP_RETENTION_FULL`, `ZENY_BACKUP_FILES_NONCURRENT_DAYS` e `mc rm --versions` no espelho). Registre o prazo no tratamento de dados do hotel.

**Depois de uma restauração, reaplique o expurgo.** O banco voltou a `T`: o que foi expurgado entre `T` e a falha reapareceu, e as sobras do espelho também. Faça, na ordem:

1. Liste os pedidos de apagamento e os expurgos manuais posteriores a `T` (o registro dos pedidos do titular, e a trilha de auditoria do servidor antigo, se ainda estiver acessível).
2. Reaplique-os **à mão**, pelos fluxos que existem hoje: `PUT /api/v1/guests/{id}/sensitive-data` com `raceColor` e `disability` nulos apaga os dados sensíveis do hóspede; `POST /api/v1/guests/{id}/documents/{documentId}/remove` retira um documento; `POST /api/v1/guests/{id}/attachments/{fileId}/remove` desvincula um anexo do perfil (o job de anexos órfãos o apaga depois do prazo). Cada um grava a trilha de auditoria. **Os dados sensíveis da FNRH que passaram do prazo da Q-07 não precisam de reaplicação manual:** o job `guests-sensitive-data-purge` reavalia tudo o que venceu na primeira execução depois do boot (`initial-delay`, 15 minutos), desde que a `api` esteja em `PURGE`. Confira pela métrica `zeny_guests_sensitive_data_purge_held` (e pela entrada `guests.sensitive-data-purge.run` da trilha, com as contagens da execução) que a execução aconteceu e que `purged` voltou a refletir o que foi reaplicado; em `SIMULATE`, nada é apagado.
3. Expurgue no espelho também: a versão não corrente do anexo apagado fica lá por 30 dias (`mc rm --versions --force "dst/<bucket>/<chave>"`).
4. Confira por amostra que um anexo expurgado não responde mais pela API nem existe no bucket restaurado.

## Periodicidade do teste de restauração

- **Mensal**, e **a cada mudança de versão do PostgreSQL ou do pgBackRest** (a imagem `docker/postgres/Dockerfile`, o `ARG PGBACKREST_VERSION`): rode `docker/backup/run-backup-test.sh <workdir fora do repositório> <porta> [projeto]` (~10 min; precisa da porta e da seguinte livres, de Docker e de `curl`, `jq` e `openssl`). Ele sobe um ambiente descartável, faz a base completa, mede o RPO, espelha os anexos, grava dados e um marcador depois de um instante `T`, apaga os volumes originais, restaura num segundo projeto e confere readiness, contagens, o valor cifrado, os dois anexos e o tempo (< 4 h), com `down -v` no fim.
- **Com os dados reais, ao menos uma vez antes da inauguração e depois a cada trimestre**, em servidor separado, seguindo os passos acima (o tempo do script usa uma base pequena): registre o tempo e a data.
- Depois de qualquer mudança em `docker/backup/`, `docker/postgres/` ou nas variáveis `ZENY_BACKUP_*`.

## Riscos de operação

- **Perder `ZENY_BACKUP_CIPHER_PASS` inutiliza o repositório inteiro**: o backup existente não abre e a senha **não se troca** num repositório existente (o pgBackRest só aceita outra num *stanza* novo, com uma nova base completa e sem o histórico antigo). Guarde-a fora do servidor.
- **Destino fora do ar por muito tempo enche o `pg_wal` e para o banco.** O `db` não para na hora (o `archive_command` repete), mas o WAL não enviado se acumula no `pg_wal`, e quando o disco enche o PostgreSQL derruba o banco. Confira o disco na verificação semanal. O `archive-push-queue-max` do pgBackRest (variável `PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX`, **não definida** por padrão aqui) limita a fila e descarta o WAL que passar dela, para o banco não parar; o custo é um buraco no WAL arquivado: o PITR não passa daquele ponto, e só uma nova base completa o conserta. Defina-o se parar o banco for pior que perder pontos no tempo.
- **Credencial vazada do destino.** Resolvido na E11 pela imutabilidade por versionamento e por duas credenciais sem permissão de apagar versões (seção "Destino na nuvem (produção)"): quem tomar o host apaga só a versão corrente, e a anterior continua por 30 dias. A proteção só vale se o provedor estiver configurado como descrito lá (ação do usuário, conferida no checklist de inauguração).
- **Antes de qualquer restauração, pare o `storage-mirror`** (passo 4 de "Antes de começar"); a recuperação de versões do espelho está em "Restauração só dos anexos".
- **Restaurar por cima de um banco vivo** nunca é o pedido: o `restore-db` recusa um volume que já tem cluster, e o `db-data` antigo só se apaga com decisão consciente.
- **O espelho não é um backup de versões antigas além de 30 dias**, e o backup do banco não passa de 7 bases (ver "Expurgo").
- **Banco e anexos de instantes diferentes.** O banco volta a `T`; os anexos vêm do espelho, que está no presente. Um anexo gravado depois de `T` fica no storage sem linha no banco (sobra inofensiva, limpada pela `api`); um anexo apagado depois de `T` e já removido do espelho deixa uma linha sem objeto: confira com a contagem e a amostra do passo "Depois de restaurar".

## Chaves fora do servidor

A restauração só serve com as mesmas chaves de quando o dado foi gravado. Elas **não** podem existir só no servidor (um servidor perdido leva tudo junto) nem no mesmo storage do backup (quem abre o destino abriria também as chaves). Guarde, num **cofre de senhas do responsável** e numa **cópia offline** (papel ou mídia cifrada em local separado), e confira a cópia a cada teste de restauração:

| O quê | Para quê |
|---|---|
| `ZENY_ENCRYPTION_KEYS` (e `ZENY_ENCRYPTION_ACTIVE_KEY_ID`) | decifrar os campos cifrados do banco (documentos, dados sensíveis, credenciais de provedores) e os anexos sensíveis. Todas as chaves do anel, inclusive as antigas: um dado antigo pode usar uma chave que já não é a ativa |
| `ZENY_JWT_KEYS` (e `ZENY_JWT_ACTIVE_KEY_ID`) | assinar e validar os tokens; sem elas, todas as sessões e dispositivos pedem login de novo (o banco restaurado continua válido) |
| `ZENY_BACKUP_CIPHER_PASS` | abrir o repositório do pgBackRest: sem ela, não há banco a restaurar |
| as credenciais do destino (`ZENY_BACKUP_S3_ACCESS_KEY`/`_SECRET_KEY` e, se separadas, `ZENY_BACKUP_FILES_S3_ACCESS_KEY`/`_SECRET_KEY`, ou as da nuvem, e o endpoint) | alcançar o repositório e o espelho |
| `ZENY_DB_ADMIN_USERNAME`/`ZENY_DB_ADMIN_PASSWORD` (superusuário: só `db`, `backup` e restauração) | o pgBackRest e o `psql` administrativo da restauração; o papel e a senha ficam dentro do banco restaurado |
| `ZENY_DB_MIGRATION_USERNAME`/`ZENY_DB_MIGRATION_PASSWORD` (dono dos schemas: só o `migrate`) | as senhas dos papéis ficam dentro do banco; o `migrate` do ambiente novo precisa das mesmas |
| `ZENY_DB_USERNAME`/`ZENY_DB_PASSWORD` (papel da aplicação: só a `api`) | idem; a `api` do ambiente novo precisa das mesmas |

Ao rotacionar qualquer uma, atualize o cofre e a cópia offline **antes** de remover a antiga do servidor. O `docker/.env` nunca vai para o repositório.
