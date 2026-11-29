#!/usr/bin/env bash
# Roteiro do teste de backup do M8 (E10): o db arquiva o WAL e o backup faz a base completa no destino externo simulado
# (backup-target), com o RPO medido; o storage-mirror espelha os anexos; e a restauração em ponto no tempo, num segundo
# projeto Compose (<projeto>-restore) sem os volumes originais, recupera o banco e os anexos e é conferida (readiness,
# contagens, valor cifrado, anexos baixados), com o tempo medido contra o RTO de 4 h.
#
#   docker/backup/backup-roteiro.sh <base-url> <projeto> <env-file>
#
#   <base-url>  o proxy do ambiente de teste, ex.: http://localhost:18210
#   <projeto>   o projeto Compose do teste (o mesmo -p do up), ex.: zeny-bkt1
#   <env-file>  o gate.env gerado pelo gate-env.sh
#
# Pré-requisito: o ambiente recém-subido (up -d --build depois de um down -v), com o readiness UP e o serviço backup
# saudável (a base completa já feita). Não sobe o ambiente nem faz o down -v dele (ficam com o docker/backup/run-backup-test.sh),
# mas a seção 7 derruba serviços e apaga volumes do projeto: por isso a guarda (roteiro-guard.sh) recusa, antes de qualquer
# seção, o projeto zeny ou zeny-front, a execução fora do run-backup-test.sh (a trava dele, ZENY_BACKUP_TEST_LOCK) e um
# <projeto>-restore que já existe. Os argumentos, as recusas, o check/redact e a varredura de vazamento vêm da
# docker/gate/lib-roteiro.sh (o mesmo controle de segredo dos gates). A saída vai também para <dir do env>/backup-roteiro.out
# (ou BACKUP_ROTEIRO_OUT). BACKUP_RESTORE_PORT (padrão: a porta do proxy + 1) é a porta do proxy do ambiente restaurado;
# BACKUP_ROTEIRO_SECTIONS (lista de funções separadas por espaço) roda só essas seções, para depurar o roteiro.
set -uo pipefail
umask 077

ROTEIRO=backup
script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=docker/gate/lib-roteiro.sh
. "$script_dir/../gate/lib-roteiro.sh" "$@"

# Esta varredura cobre os serviços do backup e não usa o fnrh-mock.
SWEEP_SERVICES=(api migrate db proxy storage storage-init storage-mirror backup backup-target backup-target-certs backup-target-init)
SWEEP_MOCK=0
# O ambiente de origem: a seção da restauração troca o DC pelo do projeto restaurado, e o destino externo (backup-target)
# continua no projeto de origem.
DC_DST=("${DC[@]}")
# Nenhum WARN da api é esperado neste roteiro.
WARN_ALLOWED=()

# --- Utilitários -------------------------------------------------------------------------------------------------

# pgbr <args…>: o pgBackRest do stanza zeny dentro do serviço backup (a configuração vem do ambiente do contêiner).
pgbr() {
    "${DC[@]}" exec -T backup pgbackrest --stanza=zeny "$@"
}

# archive_max: o último segmento de WAL que o pgBackRest vê no repositório (vazio se nenhum).
archive_max() {
    pgbr info --output=json 2>/dev/null | jq -r '.[0].archive[0].max // empty'
}

# wal_ge <a> <b>: 0 se o nome de segmento <a> é maior ou igual a <b> (mesma linha do tempo: os nomes têm a largura fixa).
wal_ge() {
    local LC_ALL=C
    [ -n "$1" ] && { [[ $1 > $2 ]] || [[ $1 == "$2" ]]; }
}

# is_wal_name <valor>: um nome de segmento de WAL (24 dígitos hexadecimais; o bool não aceita [[).
is_wal_name() {
    [[ $1 =~ ^[0-9A-F]{24}$ ]]
}

# repo_head <bytes>: os primeiros bytes do backup.info do repositório, lidos do backup-target por dentro dele (o mc com a
# credencial root do próprio contêiner e a CA do volume, nada de segredo passa por aqui).
repo_head() {
    "${DC[@]}" exec -T backup-target sh -c '
        export MC_CONFIG_DIR=/tmp/zeny-mc
        mkdir -p "$MC_CONFIG_DIR/certs/CAs" && cp /certs/ca.crt "$MC_CONFIG_DIR/certs/CAs/"
        export MC_HOST_t="https://$MINIO_ROOT_USER:$MINIO_ROOT_PASSWORD@backup-target:9000"
        mc cat "t/${ZENY_BACKUP_S3_BUCKET:-zeny-backup}/pgbackrest/backup/zeny/backup.info" 2>/dev/null | head -c '"$1"'
    ' 2>/dev/null
}

# --- 1. Base completa ----------------------------------------------------------------------------------------------

s1_full_backup() {
    section "1. Base completa no destino externo simulado"
    local info
    info=$(pgbr info --output=json 2>/dev/null)
    check "[1] info: stanza zeny com status ok" 0 "$(jq -r '.[0].status.code // "?"' <<<"$info")"
    check "[1] info: ao menos uma base full" true \
        "$(bool [ "$(jq '[.[0].backup[]? | select(.type == "full")] | length' <<<"$info")" -ge 1 ])"
    check "[1] info: o repositório é cifrado (aes-256-cbc)" aes-256-cbc "$(jq -r '.[0].cipher // "?"' <<<"$info")"
    check "[1] info: o archive tem mínimo" true "$(bool [ -n "$(jq -r '.[0].archive[0].min // empty' <<<"$info")" ])"
    check "[1] info: o archive tem máximo" true "$(bool [ -n "$(jq -r '.[0].archive[0].max // empty' <<<"$info")" ])"
    pgbr check >/dev/null 2>&1
    check "[1] pgbackrest check sai 0 (o db arquiva e o backup alcança o repositório)" 0 "$?"
    # O arquivo do repositório cifrado começa com "Salted__" (OpenSSL), não com o cabeçalho "[backrest]" em texto claro.
    local head
    head=$(repo_head 8)
    check "[1] backup.info baixado do destino: cifrado (começa com Salted__)" Salted__ "$head"
    check "[1] backup.info baixado do destino: sem o cabeçalho em texto claro" 0 "$(grep -c '^\[backrest' <<<"$head")"
}

# --- 1b. Métricas do backup (E18) ---------------------------------------------------------------------------------

# is_epoch <valor>: um instante em segundos (inteiro ou decimal; o bool não aceita [[).
is_epoch() {
    [[ $1 =~ ^[0-9]+(\.[0-9]+)?$ ]]
}

# is_epoch_within <instante> <agora> <segundos>: o instante é numérico e tem menos de <segundos> de idade.
is_epoch_within() {
    is_epoch "$1" && [ $(($2 - ${1%%.*})) -lt "$3" ]
}

# O coletor e o `busybox httpd` do serviço backup (porta 9188, só na rede interna; o Debian não cria os links dos applets).
s1b_metrics() {
    section "1b. Métricas do backup: base completa recente e coleta boa"
    local body full now
    body=$("${DC[@]}" exec -T backup busybox wget -qO- http://127.0.0.1:9188/metrics 2>/dev/null)
    check "[1b] o endpoint de métricas do backup responde" true "$(bool [ -n "$body" ])"
    full=$(awk '$1 == "zeny_backup_last_full_completion_timestamp_seconds" { print $2 }' <<<"$body")
    now=$(date +%s)
    printf 'instante da base completa: %s (agora: %s)\n' "${full:-ausente}" "$now"
    check "[1b] zeny_backup_last_full_completion_timestamp_seconds é numérico" true \
        "$(bool is_epoch "${full:-x}")"
    check "[1b] a base completa tem menos de 1 h" true "$(bool is_epoch_within "${full:-x}" "$now" 3600)"
    check "[1b] zeny_backup_collect_success 1" 1 "$(awk '$1 == "zeny_backup_collect_success" { print $2 }' <<<"$body")"
    check "[1b] nenhuma credencial do repositório nas métricas" 0 "$(grep -ci 'secret\|cipher\|password' <<<"$body")"
}

# --- 2. RPO --------------------------------------------------------------------------------------------------------

# O que se grava depois da base, só para o db gerar WAL (tabela de teste do roteiro).
s2_rpo() {
    section "2. RPO: o segmento de WAL de uma escrita nova é arquivado sozinho, dentro do archive_timeout + 60 s"
    local timeout limit wal start elapsed last=""
    timeout=$(env_value ZENY_BACKUP_ARCHIVE_TIMEOUT)
    timeout=${timeout:-300}
    limit=$((timeout + 60))
    printf 'archive_timeout configurado: %s s (limite do teste: %s s)\n' "$timeout" "$limit"
    check "[2] archive_timeout do db (s)" "$timeout" "$(sql <<<"SELECT setting FROM pg_settings WHERE name = 'archive_timeout';")"
    wal=$(sql <<'SQL'
CREATE TABLE IF NOT EXISTS public.zz_backup_probe (id serial PRIMARY KEY, note text NOT NULL, at timestamptz NOT NULL DEFAULT now());
INSERT INTO public.zz_backup_probe (note) VALUES ('rpo');
SELECT pg_walfile_name(pg_current_wal_lsn());
SQL
    )
    check "[2] segmento de WAL do momento da escrita lido" true "$(bool is_wal_name "$wal")"
    start=$SECONDS
    # Sem pg_switch_wal() manual: só o archive_timeout troca o segmento. Espera com teto, a cada 10 s.
    while [ $((SECONDS - start)) -le "$limit" ]; do
        last=$(sql <<<'SELECT coalesce(last_archived_wal, '"''"') FROM pg_stat_archiver;')
        wal_ge "$last" "$wal" && break
        sleep 10
    done
    elapsed=$((SECONDS - start))
    printf 'segmento da escrita %s; último arquivado %s, após ~%s s\n' "$wal" "${last:-nenhum}" "$elapsed"
    check "[2] pg_stat_archiver.last_archived_wal alcança o segmento da escrita em ≤ $limit s" true \
        "$(bool wal_ge "$last" "$wal")"
    check "[2] o archive do repositório (info) alcança o segmento da escrita" true "$(bool wal_ge "$(archive_max)" "$wal")"
    check "[2] arquivamento sem falha atual (last_failed_wal vazio ou anterior ao último arquivado)" true \
        "$(bool [ "$(sql <<<"SELECT (last_failed_wal IS NULL OR last_failed_time < last_archived_time) FROM pg_stat_archiver;")" = t ])"
}

# --- 3. Espelho dos anexos -----------------------------------------------------------------------------------------

# Os três usam o mc de dentro dos contêineres (nenhuma credencial na linha de comando do host nem na saída):
#   src_root <args…>   o root do storage (grava e apaga na origem, como o expurgo da E16)
#   mirror_user <args…> o usuário de leitura do storage-mirror, com as credenciais do ambiente dele
#   dst_root <args…>   o root do backup-target (lê o espelho e as versões), com a CA do volume de certificados
src_root() {
    "${DC[@]}" exec -T storage sh -c '
        export MC_CONFIG_DIR=/tmp/zeny-mc-roteiro
        export MC_HOST_s="http://$MINIO_ROOT_USER:$MINIO_ROOT_PASSWORD@localhost:9000"
        exec mc "$@"' sh "$@"
}

mirror_user() {
    "${DC[@]}" exec -T storage-mirror sh -c '
        export MC_CONFIG_DIR=/tmp/zeny-mc-roteiro
        export MC_HOST_r="http://$ZENY_STORAGE_MIRROR_ACCESS_KEY:$ZENY_STORAGE_MIRROR_SECRET_KEY@storage:9000"
        exec mc "$@"' sh "$@"
}

dst_root() {
    "${DC_DST[@]}" exec -T backup-target sh -c '
        export MC_CONFIG_DIR=/tmp/zeny-mc-roteiro
        mkdir -p "$MC_CONFIG_DIR/certs/CAs" && cp /certs/ca.crt "$MC_CONFIG_DIR/certs/CAs/"
        export MC_HOST_d="https://$MINIO_ROOT_USER:$MINIO_ROOT_PASSWORD@backup-target:9000"
        exec mc "$@"' sh "$@"
}

# wait_until <teto em s> <comando…>: tenta a cada 3 s até o comando sair 0 ou o teto; imprime os segundos gastos.
wait_until() {
    local limit=$1 start=$SECONDS
    shift
    while ! "$@" >/dev/null 2>&1; do
        [ $((SECONDS - start)) -lt "$limit" ] || { printf 'sem sucesso em %s s: %s\n' "$limit" "$*"; return 1; }
        sleep 3
    done
    printf 'ok após ~%s s: %s\n' $((SECONDS - start)) "$1"
}

s3_files_mirror() {
    section "3. Espelho dos anexos: cópia contínua, remoção com versão, usuário de leitura e recusa de origem vazia"
    local days src_b dst_b key1 key2 key3 want got vid
    src_b=$(env_value ZENY_STORAGE_BUCKET)
    src_b=${src_b:-zeny-files}
    dst_b=$(env_value ZENY_BACKUP_FILES_BUCKET)
    dst_b=${dst_b:-zeny-files-mirror}
    key1=roteiro/anexo-1.bin
    key2=roteiro/anexo-2.bin
    key3=roteiro/anexo-3.bin

    check "[3] storage-mirror em execução" running "$("${DC[@]}" ps --format '{{.State}}' storage-mirror)"

    # Objeto novo na origem, depois da subida: aparece no destino, byte a byte, sem ninguém pedir.
    head -c 300000 /dev/urandom >"$T/anexo-1.bin"
    want=$(sha256sum <"$T/anexo-1.bin" | cut -d' ' -f1)
    src_root pipe "s/$src_b/$key1" <"$T/anexo-1.bin" >/dev/null 2>&1
    check "[3] objeto gravado na origem" 0 "$?"
    wait_until 120 dst_root stat "d/$dst_b/$key1"
    check "[3] o objeto aparece no espelho em ≤ 120 s" 0 "$?"
    got=$(dst_root cat "d/$dst_b/$key1" 2>/dev/null | sha256sum | cut -d' ' -f1)
    check "[3] o conteúdo do espelho tem o mesmo sha256 da origem" "$want" "$got"

    # O destino tem o versionamento ligado e a expiração das versões não correntes.
    check "[3] o bucket de espelho tem o versionamento ligado" true \
        "$(bool grep -q 'versioning is enabled' <<<"$(dst_root version info "d/$dst_b" 2>/dev/null)")"
    days=$(env_value ZENY_BACKUP_FILES_NONCURRENT_DAYS)
    check "[3] o bucket de espelho expira as versões não correntes em ${days:-30} dias (ciclo de vida)" true \
        "$(bool grep -q "\"NoncurrentDays\":${days:-30}[,}]" <<<"$(dst_root ilm rule ls --json "d/$dst_b" 2>/dev/null)")"

    # Remoção na origem: some da listagem corrente e a versão continua recuperável.
    src_root rm "s/$src_b/$key1" >/dev/null 2>&1
    check "[3] objeto apagado na origem" 0 "$?"
    wait_until 120 bool_absent "$dst_b" "$key1"
    check "[3] o objeto some da listagem corrente do espelho em ≤ 120 s" 0 "$?"
    vid=$(dst_root ls --versions --json "d/$dst_b/$key1" 2>/dev/null |
        jq -r 'select(.isDeleteMarker != true) | .versionId' | head -n 1)
    check "[3] a versão apagada continua listada (mc ls --versions)" true "$(bool is_version_id "$vid")"
    got=$(dst_root cat --vid "$vid" "d/$dst_b/$key1" 2>/dev/null | sha256sum | cut -d' ' -f1)
    check "[3] a versão não corrente é recuperável, com o mesmo sha256" "$want" "$got"

    # O usuário de leitura lê, mas não grava nem apaga na origem.
    head -c 2000 /dev/urandom >"$T/anexo-2.bin"
    src_root pipe "s/$src_b/$key2" <"$T/anexo-2.bin" >/dev/null 2>&1
    want=$(sha256sum <"$T/anexo-2.bin" | cut -d' ' -f1)
    got=$(mirror_user cat "r/$src_b/$key2" 2>/dev/null | sha256sum | cut -d' ' -f1)
    check "[3] o usuário de leitura lê um objeto da origem" "$want" "$got"
    mirror_user pipe "r/$src_b/$key3" <"$T/anexo-2.bin" >/dev/null 2>&1
    check "[3] o usuário de leitura não grava na origem (recusado)" true "$(bool [ $? -ne 0 ])"
    mirror_user rm "r/$src_b/$key2" >/dev/null 2>&1
    check "[3] o usuário de leitura não apaga na origem (recusado)" true "$(bool [ $? -ne 0 ])"
    check "[3] o objeto continua na origem" true "$(bool src_has "s/$src_b/$key2")"
    check "[3] nada foi gravado pelo usuário de leitura" false "$(bool src_has "s/$src_b/$key3")"

    # Origem esvaziada à força (um storage recriado vazio depois de um desastre): o espelho não pode levar o destino junto.
    wait_until 120 dst_root stat "d/$dst_b/$key2"
    check "[3] o segundo objeto também chegou ao espelho" 0 "$?"
    "${DC[@]}" stop storage-mirror >/dev/null 2>&1
    src_root rm --recursive --force "s/$src_b" >/dev/null 2>&1
    check "[3] origem esvaziada à força" 0 "$(src_root ls --recursive "s/$src_b" 2>/dev/null | grep -c .)"
    "${DC[@]}" start storage-mirror >/dev/null 2>&1
    wait_until 90 mirror_refusal_logged
    check "[3] o storage-mirror loga a recusa do --remove com a origem vazia e o destino não" 0 "$?"
    check "[3] o log da recusa nomeia a origem e o destino" true \
        "$(bool grep -q "$src_b" <<<"$("${DC[@]}" logs --no-color storage-mirror 2>&1 | grep -m1 'origem vazia')")"
    check "[3] o objeto continua na listagem corrente do espelho (nada foi removido)" 0 \
        "$(dst_root stat "d/$dst_b/$key2" >/dev/null 2>&1; echo $?)"
    check "[3] o storage-mirror continua em execução depois da recusa" running \
        "$("${DC[@]}" ps --format '{{.State}}' storage-mirror)"
}

# is_version_id <valor>: um identificador de versão do MinIO (UUID).
is_version_id() {
    [[ $1 =~ ^[0-9a-f-]{36}$ ]]
}

# src_has <alvo>: sai 0 se o objeto existe na origem (sem imprimir nada).
src_has() {
    src_root stat "$1" >/dev/null 2>&1
}

# bool_absent <bucket> <chave>: sai 0 se o objeto NÃO está na listagem corrente do destino.
bool_absent() {
    ! dst_root stat "d/$1/$2" >/dev/null 2>&1
}

mirror_refusal_logged() {
    "${DC[@]}" logs --no-color storage-mirror 2>&1 | grep -q 'origem vazia'
}

# --- 4. Recusas ----------------------------------------------------------------------------------------------------

# refused <rótulo> <variável> <saída> <rc>: a recusa precisa ter saída ≠ 0 e nomear a variável.
refused() {
    check "$1: saída ≠ 0" true "$(bool [ "$4" -ne 0 ])"
    check "$1: a mensagem nomeia $2" true "$(bool grep -q "$2" <<<"$3")"
}

s4_refusals() {
    section "4. Recusas: archive_timeout fora de 1..3600 (db e backup) e variável obrigatória vazia"
    local img v out rc
    img=$(docker inspect --format '{{.Config.Image}}' "$("${DC[@]}" ps -q db)")
    for v in 7200 0 abc 3601; do
        out=$(docker run --rm --network none -e "ZENY_BACKUP_ARCHIVE_TIMEOUT=$v" "$img" postgres 2>&1)
        rc=$?
        refused "[4] db com ZENY_BACKUP_ARCHIVE_TIMEOUT=$v" ZENY_BACKUP_ARCHIVE_TIMEOUT "$out" "$rc"
        check "[4] db com ZENY_BACKUP_ARCHIVE_TIMEOUT=$v: o PostgreSQL nem chegou a iniciar" 0 "$(grep -ci 'database system' <<<"$out")"
        out=$(docker run --rm --network none --user postgres --entrypoint /bin/sh \
            -v "$ROOT/docker/backup/backup-entrypoint.sh:/zeny/backup-entrypoint.sh:ro" \
            -e "ZENY_BACKUP_ARCHIVE_TIMEOUT=$v" "$img" /zeny/backup-entrypoint.sh 2>&1)
        rc=$?
        refused "[4] backup com ZENY_BACKUP_ARCHIVE_TIMEOUT=$v" ZENY_BACKUP_ARCHIVE_TIMEOUT "$out" "$rc"
    done
    for v in ZENY_BACKUP_FULL_HOUR=24 ZENY_BACKUP_FULL_HOUR=x ZENY_BACKUP_RETENTION_FULL=0; do
        out=$(docker run --rm --network none --user postgres --entrypoint /bin/sh \
            -v "$ROOT/docker/backup/backup-entrypoint.sh:/zeny/backup-entrypoint.sh:ro" \
            -e "$v" "$img" /zeny/backup-entrypoint.sh 2>&1)
        rc=$?
        refused "[4] backup com $v" "${v%%=*}" "$out" "$rc"
    done
    # Variável obrigatória vazia: o config -q falha nomeando-a (env copiado para o diretório temporário, nunca impresso).
    for v in ZENY_BACKUP_CIPHER_PASS ZENY_BACKUP_S3_SECRET_KEY ZENY_BACKUP_S3_ACCESS_KEY \
        ZENY_STORAGE_MIRROR_ACCESS_KEY ZENY_STORAGE_MIRROR_SECRET_KEY; do
        grep -v "^$v=" "$ENV_FILE" >"$T/bad.env"
        printf '%s=\n' "$v" >>"$T/bad.env"
        out=$(docker compose -p "$PROJECT" --env-file "$T/bad.env" -f "$ROOT/docker/compose.yaml" \
            -f "$ROOT/docker/gate/compose.gate.yaml" config -q 2>&1)
        rc=$?
        refused "[4] config -q com $v vazia" "$v" "$out" "$rc"
        rm -f -- "$T/bad.env"
    done
}

# --- 5. Carga -------------------------------------------------------------------------------------------------------

# Os anexos e as contagens de controle da seção 8. A origem tem de estar de pé, com o espelho em execução (a seção 3 deixou o
# bucket de anexos vazio: esta seção grava os seus pela API).
CHK_COUNTS=""
RESTORE_TARGET=""
MARKER_ID=""

# counts_snapshot: o que a restauração tem de reproduzir (hóspedes, anexos, usuários e as migrações aplicadas).
counts_snapshot() {
    sql <<'SQL'
SELECT 'guests=' || (SELECT count(*) FROM guests.guest)
    || ' files=' || (SELECT count(*) FROM files.stored_file)
    || ' users=' || (SELECT count(*) FROM iam.user_account)
    || ' flyway=' || (SELECT count(*) FROM shared.flyway_schema_history WHERE success)
    || '/' || (SELECT version FROM shared.flyway_schema_history WHERE success AND version IS NOT NULL
               ORDER BY installed_rank DESC LIMIT 1);
SQL
}

# upload_file <arquivo> <finalidade> <tipo> <nome>: o POST /files multipart do Administrador (como o m5-roteiro.sh); deixa o
# status em ST e o corpo em $T/body.
upload_file() {
    ST=$(curl -s --max-time 60 -o "$T/body" -D "$T/headers" -w '%{http_code}' -H "@$T/auth-admin" \
        -H "Idempotency-Key: $(uuid)" -F "file=@$1;type=$3;filename=$4" -F "purpose=$2" "$API/files") || true
    [ -n "$ST" ] || ST=000
}

# download_url <URL assinada>: GET sem token de acesso (ST, $T/body e $T/headers), com a URL num arquivo de configuração do
# curl (modo 600): o token da URL nunca vai para um argumento de processo.
download_url() {
    URL=$1 jq -rn '"url = \(env.URL | @json)"' >"$T/url.cfg"
    ST=$(curl -s --max-time 60 -o "$T/body" -D "$T/headers" -w '%{http_code}' -K "$T/url.cfg") || true
    rm -f -- "$T/url.cfg"
    [ -n "$ST" ] || ST=000
}

# fetch_attachment <id do anexo> <arquivo de saída> <rótulo>: pede a URL assinada ao admin e baixa por ela, sem o token de acesso;
# deixa o status do download em ST e o conteúdo em <arquivo de saída>.
fetch_attachment() {
    local url token
    ensure_tokens
    req GET "/files/$1/download-url" admin
    check_http "[$SEC] URL de download do anexo $3" 200
    url=$(jb .url)
    token=${url#*token=}
    secret "$url" "URL assinada de download"
    [ "$token" = "$url" ] || secret "${token%%&*}" "token de download"
    [[ $url == http* ]] || url=$BASE$url
    download_url "$url"
    cp -- "$T/body" "$T/$2"
}

# 1x1 PNG (a finalidade hotel.logo aceita PNG); os bytes depois do IEND tornam cada execução única.
LOGO_PNG='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=='

s5_load() {
    section "5. Carga pela API: hóspede com dado sensível, anexo comum e anexo sensível; contagens e o instante T; marcador depois de T"
    SEC=5
    local admin_login admin_initial dst_b key
    OPERATORS=(admin)
    admin_login=$(env_value ZENY_ADMIN_LOGIN)
    admin_login=${admin_login:-admin}
    admin_initial=$(env_value ZENY_ADMIN_PASSWORD)
    secret "$admin_initial" "senha do admin"
    LOGIN_OF[admin]=$admin_login
    PASSWORD_OF[admin]=$(openssl rand -hex 16)
    secret "${PASSWORD_OF[admin]}" "senha do admin"
    login admin "$admin_login" "$admin_initial"
    check_http "[5] login do admin com a senha inicial" 200
    change_password admin "$admin_initial" "${PASSWORD_OF[admin]}"
    check_http "[5] troca da senha do admin" 204
    login admin "$admin_login" "${PASSWORD_OF[admin]}"
    check_http "[5] login do admin com a senha nova" 200
    LOGIN_AT=$SECONDS

    GUEST_ACTOR=admin new_guest Carga
    check_http "[5] hóspede com dado sensível (sensitiveData) e CPF cifrado" 201
    GUEST_ID_LOAD=$GUEST_ID
    GUEST_CPF_LOAD=$GUEST_CPF
    DOC_ID_LOAD=$(jb '.documents[0].id')
    check "[5] o hóspede tem o dado sensível gravado (hasSensitiveData)" true "$(jb .hasSensitiveData)"
    check "[5] o hóspede tem um documento" true "$(bool is_uuid "$DOC_ID_LOAD")"

    # Os dois anexos pela API: o comum (logotipo do hotel, direto no storage) e o sensível (PDF de hóspede, cifrado).
    printf '%s' "$LOGO_PNG" | openssl base64 -d -A >"$T/logo.png"
    head -c 2000 /dev/urandom >>"$T/logo.png"
    LOGO_SHA=$(sha256sum <"$T/logo.png" | cut -d' ' -f1)
    upload_file "$T/logo.png" hotel.logo image/png logotipo.png
    check_http "[5] upload do anexo comum (hotel.logo)" 201
    COMMON_ID=$(jb .id)
    check "[5] anexo comum não sensível" false "$(jb .sensitive)"
    { printf '%%PDF-1.4\n%% zeny backup %s\n' "$(openssl rand -hex 16)"; head -c 3000 /dev/urandom | base64; printf '%%%%EOF\n'; } \
        >"$T/doc.pdf"
    DOC_SHA=$(sha256sum <"$T/doc.pdf" | cut -d' ' -f1)
    upload_file "$T/doc.pdf" guests.document-pdf application/pdf documento.pdf
    check_http "[5] upload do anexo sensível (guests.document-pdf)" 201
    SENSITIVE_ID=$(jb .id)
    check "[5] anexo sensível marcado como sensível" true "$(jb .sensitive)"

    # O espelho copia os dois (pela chave do objeto) antes de seguir.
    dst_b=$(env_value ZENY_BACKUP_FILES_BUCKET)
    dst_b=${dst_b:-zeny-files-mirror}
    for key in "$COMMON_ID" "$SENSITIVE_ID"; do
        key=$(sql <<<"SELECT object_key FROM files.stored_file WHERE id = '$key';")
        check "[5] chave do objeto do anexo lida" true "$(bool [ -n "$key" ])"
        wait_until 120 dst_root stat "d/$dst_b/$key"
        check "[5] o anexo aparece no espelho em ≤ 120 s" 0 "$?"
    done

    # O comando da verificação diária do documento (docs/operacao/backup-e-restauracao.md) lista o espelho com os dois anexos.
    local listing
    listing=$("${DC[@]}" exec -T storage-mirror sh -c 'mc ls --recursive "dst/$ZENY_BACKUP_FILES_BUCKET"' 2>/dev/null)
    for key in "$COMMON_ID" "$SENSITIVE_ID"; do
        key=$(sql <<<"SELECT object_key FROM files.stored_file WHERE id = '$key';")
        check "[5] documento: o mc ls do storage-mirror lista o objeto do anexo" 1 "$(grep -cF -- "${key##*/}" <<<"$listing")"
    done

    # As contagens de controle e o instante T (relógio do banco, UTC); só depois de T entra o marcador.
    CHK_COUNTS=$(counts_snapshot)
    printf 'contagens de controle: %s\n' "$CHK_COUNTS"
    check "[5] contagens de controle lidas" true "$(bool matches '^guests=[0-9]+ files=[0-9]+ users=[0-9]+ flyway=[0-9]+/[0-9.]+$' "$CHK_COUNTS")"
    RESTORE_TARGET=$(sql <<<"SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') || '+00';")
    printf 'T (ponto no tempo da restauração): %s\n' "$RESTORE_TARGET"
    check "[5] T lido do relógio do banco" true "$(bool matches '^[0-9-]{10} [0-9:]{8}\.[0-9]{6}\+00$' "$RESTORE_TARGET")"
    sleep 3
    GUEST_ACTOR=admin new_guest Marcador
    check_http "[5] marcador (segundo hóspede) gravado depois de T" 201
    MARKER_ID=$GUEST_ID
    check "[5] o marcador existe na origem" 1 "$(sql <<<"SELECT count(*) FROM guests.guest WHERE id = '$MARKER_ID';")"

    # O WAL que contém o marcador precisa estar arquivado, senão a recuperação termina com FATAL antes de alcançar T.
    local wal last="" start=$SECONDS
    wal=$(sql <<<"SELECT pg_walfile_name(pg_current_wal_lsn());")
    check "[5] segmento de WAL do marcador lido" true "$(bool is_wal_name "$wal")"
    sql <<<"SELECT pg_switch_wal();" >/dev/null
    while [ $((SECONDS - start)) -le 180 ]; do
        last=$(sql <<<"SELECT coalesce(last_archived_wal, '') FROM pg_stat_archiver;")
        wal_ge "$last" "$wal" && break
        sleep 3
    done
    printf 'segmento do marcador %s; último arquivado %s, após ~%s s\n' "$wal" "${last:-nenhum}" $((SECONDS - start))
    check "[5] o segmento do marcador foi arquivado (pg_stat_archiver)" true "$(bool wal_ge "$last" "$wal")"
    check "[5] o segmento do marcador está no repositório (info)" true "$(bool wal_ge "$(archive_max)" "$wal")"
}

# --- 6. Varredura da origem --------------------------------------------------------------------------------------------

s6_origin_sweep() {
    leak_sweep 6 9
}

# --- 7. Restauração -------------------------------------------------------------------------------------------------

RESTORE_START=0
RESTORE_PROJECT=""
RESTORE_BASE=""

# restore_dc <args…>: o Compose do projeto restaurado (o mesmo env e o compose.yaml, com os overrides da restauração).
restore_dc() {
    env COMPOSE_PROFILES= "ZENY_RESTORE_SOURCE_PROJECT=$PROJECT" ZENY_POSTGRES_IMAGE=zeny-postgres:gate \
        "ZENY_HTTP_PORT=$RESTORE_PORT" "ZENY_STORAGE_PUBLIC_ENDPOINT=http://localhost:$RESTORE_PORT" \
        docker compose -p "$RESTORE_PROJECT" --env-file "$ENV_FILE" -f "$ROOT/docker/compose.yaml" \
        -f "$ROOT/docker/gate/compose.gate.yaml" -f "$ROOT/docker/backup/compose.restore.yaml" \
        -f "$ROOT/docker/backup/compose.restore-local.yaml" "$@"
}

# matches <regex ERE> <valor>: sai 0 se o valor casa (o bool não aceita [[).
matches() {
    [[ $2 =~ $1 ]]
}

# valid_restore_project <nome>: o projeto restaurado nunca é o zeny, o zeny-front (os do usuário) nem a origem.
valid_restore_project() {
    matches '^[a-z0-9][a-z0-9_-]*$' "$1" && [ "$1" != zeny ] && [ "$1" != zeny-front ] && [ "$1" != "$PROJECT" ]
}

# project_empty <projeto>: sai 0 se o projeto não tem contêiner, volume nem rede.
project_empty() {
    local label="label=com.docker.compose.project=$1"
    [ -z "$(docker ps -aq --filter "$label")$(docker volume ls -q --filter "$label")$(docker network ls -q --filter "$label")" ]
}

s7_restore() {
    section "7. Restauração em ponto no tempo num segundo projeto, sem os volumes originais, com o RTO medido"
    SEC=7
    local port out rc vol
    RESTORE_START=$SECONDS
    RESTORE_PROJECT=$PROJECT-restore
    port=${BASE##*:}
    RESTORE_PORT=${BACKUP_RESTORE_PORT:-$((port + 1))}
    check "[7] projeto restaurado com nome válido, diferente de zeny, zeny-front e da origem" true \
        "$(bool valid_restore_project "$RESTORE_PROJECT")"
    check "[7] o projeto restaurado ainda não existe (nenhum contêiner, volume ou rede)" true "$(bool project_empty "$RESTORE_PROJECT")"
    check "[7] a porta do ambiente restaurado difere da origem" true "$(bool [ "$RESTORE_PORT" != "$port" ])"

    # A origem cai: o backup monta o db-data e o storage-mirror com --remove não pode ver o storage restaurado.
    "${DC[@]}" stop backup storage-mirror api proxy db storage >/dev/null 2>&1
    "${DC[@]}" rm -f -v backup storage-mirror api proxy db storage >/dev/null 2>&1
    check "[7] db, storage, api, proxy, backup e storage-mirror da origem removidos" 0 \
        "$("${DC[@]}" ps -a --format '{{.Service}}' db storage api proxy backup storage-mirror | grep -c .)"
    docker volume rm "${PROJECT}_db-data" "${PROJECT}_storage-data" >/dev/null 2>&1
    # Os dois só podem estar ausentes (docker volume inspect sai ≠ 0); o destino externo (backup-target) fica.
    for vol in db-data storage-data; do
        docker volume inspect "${PROJECT}_$vol" >/dev/null 2>&1
        check "[7] docker volume inspect ${PROJECT}_$vol sai ≠ 0 (a restauração não usa o volume original)" true "$(bool [ $? -ne 0 ])"
    done
    check "[7] o destino externo (backup-target) continua de pé" running "$("${DC[@]}" ps --format '{{.State}}' backup-target)"

    # De agora em diante, o DC é o do projeto restaurado.
    DC=(restore_dc)
    SWEEP_SERVICES=(api migrate db proxy storage storage-init)

    out=$(restore_dc run --rm --no-deps -e "ZENY_RESTORE_TARGET=$RESTORE_TARGET" restore-db 2>&1)
    rc=$?
    printf '%s\n' "$(redact "$out")" | grep -E 'restore-db:|INFO: (repo1: restore backup|restore size|restore command end)|WARN|ERROR' | cut -c1-220
    check "[7] pgbackrest restore --type=time --target=T --target-action=promote sai 0 (volume novo e vazio)" 0 "$rc"
    check "[7] a restauração usou uma base completa do repositório" true "$(bool grep -q 'restore backup set' <<<"$out")"

    restore_dc up -d --wait db storage >/dev/null 2>&1
    check "[7] db restaurado e storage restaurado saudáveis" 0 "$?"
    check "[7] db restaurado: archive_mode=off (não grava no repositório de origem)" off "$(sql <<<"SHOW archive_mode;")"
    check "[7] db restaurado: fora da recuperação (promovido)" f "$(sql <<<"SELECT pg_is_in_recovery();")"
    out=$(restore_dc run --rm --no-deps storage-init 2>&1)
    check "[7] storage-init do storage restaurado sai 0" 0 "$?"
    out=$(restore_dc run --rm --no-deps restore-files 2>&1)
    rc=$?
    printf '%s\n' "$(redact "$out")" | head -n 3
    check "[7] restore-files (espelho para o storage restaurado) sai 0" 0 "$rc"
    restore_dc up -d api proxy >/dev/null 2>&1
    check "[7] api e proxy do ambiente restaurado sobem" 0 "$?"

    BASE=http://localhost:$RESTORE_PORT
    API=$BASE/api/v1
    RESTORE_BASE=$BASE
    local deadline=$((SECONDS + 300)) code=000
    while [ "$SECONDS" -lt "$deadline" ]; do
        code=$(curl -s -o /dev/null --max-time 5 -w '%{http_code}' "$BASE/actuator/health/readiness")
        [ "$code" = 200 ] && break
        sleep 5
    done
    check "[7] readiness do ambiente restaurado responde 200 em ≤ 300 s" 200 "$code"
}

# --- 8. Conferência ---------------------------------------------------------------------------------------------------

s8_check_restored() {
    section "8. Conferência do ambiente restaurado: readiness, contagens de T, marcador ausente, valor cifrado e anexos"
    SEC=8
    local got sha elapsed
    check "[8] readiness UP" UP "$(curl -s --max-time 10 "$BASE/actuator/health/readiness" | jq -r '.status // "?"')"
    got=$(counts_snapshot)
    printf 'contagens restauradas: %s\n' "$got"
    check "[8] contagens (hóspedes, anexos, usuários, migrações) iguais às de T" "$CHK_COUNTS" "$got"
    check "[8] o marcador gravado depois de T não está no banco restaurado" 0 \
        "$(sql <<<"SELECT count(*) FROM guests.guest WHERE id = '$MARKER_ID';")"
    check "[8] o db restaurado parou a recuperação no alvo (o log traz 'recovery stopping before' antes do commit do marcador)" 1 \
        "$("${DC[@]}" logs --no-color db 2>&1 | grep -c 'recovery stopping before')"
    check "[8] a nova linha do tempo não arquivou nada (pg_stat_archiver sem arquivo)" "" \
        "$(sql <<<"SELECT coalesce(last_archived_wal, '') FROM pg_stat_archiver;")"

    login admin "${LOGIN_OF[admin]}" "${PASSWORD_OF[admin]}"
    check_http "[8] login do admin com a senha trocada" 200
    LOGIN_AT=$SECONDS
    req GET "/guests/$MARKER_ID" admin
    check_http "[8] o marcador não existe pela API" 404
    req GET "/guests/$GUEST_ID_LOAD" admin
    check_http "[8] o hóspede da carga existe pela API" 200
    check "[8] dado sensível (sensitiveData) do hóspede presente" true "$(jb .hasSensitiveData)"
    req POST "/guests/$GUEST_ID_LOAD/documents/$DOC_ID_LOAD/reveal" admin
    check_http "[8] revelar o CPF (valor cifrado no banco, decifrado com as mesmas chaves)" 200
    check "[8] o CPF lido é igual ao gravado" "$GUEST_CPF_LOAD" "$(jb .number)"

    fetch_attachment "$COMMON_ID" common.out comum
    check_http "[8] download do anexo comum pela URL assinada, sem token de acesso" 200
    sha=$(sha256sum <"$T/common.out" | cut -d' ' -f1)
    check "[8] anexo comum: sha256 igual ao do original" "$LOGO_SHA" "$sha"
    fetch_attachment "$SENSITIVE_ID" sensitive.out sensível
    check_http "[8] download do anexo sensível pelo conteúdo da API, sem token de acesso" 200
    sha=$(sha256sum <"$T/sensitive.out" | cut -d' ' -f1)
    check "[8] anexo sensível: sha256 igual ao do original (decifrado)" "$DOC_SHA" "$sha"

    elapsed=$((SECONDS - RESTORE_START))
    printf 'TEMPO DA RESTAURAÇÃO (do início da seção 7 ao fim da 8): %s s (limite do RTO: 14400 s)\n' "$elapsed"
    check "[8] tempo da restauração < 14400 s (RTO de 4 h)" true "$(bool [ "$elapsed" -lt 14400 ])"
}

# --- 9. Varredura do ambiente restaurado -----------------------------------------------------------------------------

s9_restored_sweep() {
    leak_sweep 9 9
}

# ==================================================================================================================

SECTIONS=(s1_full_backup s1b_metrics s2_rpo s3_files_mirror s4_refusals s5_load s6_origin_sweep s7_restore s8_check_restored s9_restored_sweep)
# shellcheck disable=SC2206
[ -z "${BACKUP_ROTEIRO_SECTIONS:-}" ] || SECTIONS=($BACKUP_ROTEIRO_SECTIONS)

# shellcheck source=docker/backup/roteiro-guard.sh
. "$script_dir/roteiro-guard.sh"
destructive_guard "$PROJECT" "${ZENY_BACKUP_TEST_LOCK:-}" project_empty || exit 2

run_sections
