#!/usr/bin/env bash
# Roteiro do teste de backup do M8 (E10): o db arquiva o WAL e o backup faz a base completa no destino externo simulado
# (backup-target), com o RPO medido. As Tasks seguintes da E10 acrescentam seções (restauração).
#
#   docker/backup/backup-roteiro.sh <base-url> <projeto> <env-file>
#
#   <base-url>  o proxy do ambiente de teste, ex.: http://localhost:18210
#   <projeto>   o projeto Compose do teste (o mesmo -p do up), ex.: zeny-bkt1
#   <env-file>  o gate.env gerado pelo gate-env.sh
#
# Pré-requisito: o ambiente recém-subido (up -d --build depois de um down -v), com o readiness UP e o serviço backup
# saudável (a base completa já feita). Não sobe nem derruba nada: o up e o down -v ficam com o
# docker/backup/run-backup-test.sh. Os argumentos, as recusas, o check/redact e a varredura de vazamento vêm da
# docker/gate/lib-roteiro.sh (o mesmo controle de segredo dos gates). A saída vai também para <dir do env>/backup-roteiro.out
# (ou BACKUP_ROTEIRO_OUT).
set -uo pipefail
umask 077

ROTEIRO=backup
script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=docker/gate/lib-roteiro.sh
. "$script_dir/../gate/lib-roteiro.sh" "$@"

# Esta varredura cobre os serviços do backup e não usa o fnrh-mock.
SWEEP_SERVICES=(api db proxy storage storage-init storage-mirror backup backup-target backup-target-certs backup-target-init)
SWEEP_MOCK=0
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
    "${DC[@]}" exec -T backup-target sh -c '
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

s5_leak_sweep() {
    leak_sweep 5 9
}

# ==================================================================================================================

SECTIONS=(s1_full_backup s2_rpo s3_files_mirror s4_refusals s5_leak_sweep)

run_sections
