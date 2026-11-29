#!/bin/sh
# Espelho do bucket dos anexos no destino externo (storage-mirror; RNF-07, ARCHITECTURE §15.3): copia todo objeto do
# bucket do storage (ZENY_STORAGE_BUCKET) para o bucket de espelho do destino (ZENY_BACKUP_FILES_BUCKET), inclusive o que
# for gravado depois (mc mirror --watch), e espelha a remoção (--remove). O bucket de espelho é versionado: a remoção vira
# uma marca de exclusão e a versão corrente continua recuperável até a expiração das não correntes
# (ZENY_BACKUP_FILES_NONCURRENT_DAYS, configurada no preparo do destino).
#
# A origem é lida por um usuário só de leitura (ZENY_STORAGE_MIRROR_*) e o destino é escrito pelo usuário do destino
# (ZENY_BACKUP_FILES_S3_*), por HTTPS com o certificado verificado: contra ZENY_BACKUP_S3_CA_FILE (em desenvolvimento, a CA do
# backup-target) ou, vazia, contra as CAs do sistema. Nunca --insecure. As credenciais entram no mc pela entrada padrão
# (nada na linha de comando, que apareceria em `ps`) e nunca vão ao log.
#
# Se o mc terminar (rede, destino fora do ar), espera 60 s e recomeça: a cópia inicial reconcilia o que mudou no
# intervalo. Antes de cada início, se a origem está vazia e o destino não, o --remove é recusado (espelha sem remover e
# registra a recusa): um storage recriado vazio depois de um desastre não pode apagar a versão corrente do espelho.
#
# Variáveis: ZENY_STORAGE_MIRROR_ENDPOINT, ZENY_STORAGE_BUCKET, ZENY_STORAGE_MIRROR_ACCESS_KEY/_SECRET_KEY,
# ZENY_BACKUP_S3_ENDPOINT/_PORT, ZENY_BACKUP_FILES_BUCKET, ZENY_BACKUP_FILES_S3_ACCESS_KEY/_SECRET_KEY, ZENY_BACKUP_S3_CA_FILE,
# ZENY_BACKUP_S3_URI_STYLE (path, o padrão, ou host).
set -eu

: "${ZENY_STORAGE_MIRROR_ENDPOINT:?defina ZENY_STORAGE_MIRROR_ENDPOINT}"
: "${ZENY_STORAGE_BUCKET:?defina ZENY_STORAGE_BUCKET}"
: "${ZENY_STORAGE_MIRROR_ACCESS_KEY:?defina ZENY_STORAGE_MIRROR_ACCESS_KEY no docker/.env}"
: "${ZENY_STORAGE_MIRROR_SECRET_KEY:?defina ZENY_STORAGE_MIRROR_SECRET_KEY no docker/.env}"
: "${ZENY_BACKUP_S3_ENDPOINT:?defina ZENY_BACKUP_S3_ENDPOINT}"
: "${ZENY_BACKUP_S3_PORT:?defina ZENY_BACKUP_S3_PORT}"
: "${ZENY_BACKUP_FILES_BUCKET:?defina ZENY_BACKUP_FILES_BUCKET}"
: "${ZENY_BACKUP_FILES_S3_ACCESS_KEY:?defina ZENY_BACKUP_FILES_S3_ACCESS_KEY (ou ZENY_BACKUP_S3_ACCESS_KEY) no docker/.env}"
: "${ZENY_BACKUP_FILES_S3_SECRET_KEY:?defina ZENY_BACKUP_FILES_S3_SECRET_KEY (ou ZENY_BACKUP_S3_SECRET_KEY) no docker/.env}"

case "${ZENY_BACKUP_S3_URI_STYLE:-path}" in
    path) path_flag="on" ;;
    host) path_flag="off" ;;
    *)
        echo "ZENY_BACKUP_S3_URI_STYLE inválido (use path ou host): ${ZENY_BACKUP_S3_URI_STYLE}" >&2
        exit 1
        ;;
esac

export MC_CONFIG_DIR="${MC_CONFIG_DIR:-/tmp/zeny-mc}"
listing="$(mktemp)"
trap 'rm -f "$listing"' EXIT

log() {
    echo "storage-mirror: $*"
}

mkdir -p "$MC_CONFIG_DIR/certs/CAs"
if [ -n "${ZENY_BACKUP_S3_CA_FILE:-}" ]; then
    if [ ! -r "$ZENY_BACKUP_S3_CA_FILE" ]; then
        # No primeiro boot em desenvolvimento a CA é gerada pelo backup-target-certs (já concluído quando este serviço sobe).
        echo "ZENY_BACKUP_S3_CA_FILE não legível: $ZENY_BACKUP_S3_CA_FILE" >&2
        exit 1
    fi
    cp "$ZENY_BACKUP_S3_CA_FILE" "$MC_CONFIG_DIR/certs/CAs/zeny-backup-target.crt"
fi

src="src/$ZENY_STORAGE_BUCKET"
dst="dst/$ZENY_BACKUP_FILES_BUCKET"

# has_objects <alvo>: 0 se o bucket tem ao menos um objeto corrente, 1 se está vazio, 2 se não consegui listar
# (nunca confundir "falha ao listar" com "vazio": só o vazio de verdade recusa o --remove).
has_objects() {
    if ! mc ls --recursive "$1" >"$listing" 2>/dev/null; then
        return 2
    fi
    [ -s "$listing" ]
}

while true; do
    if ! printf '%s\n%s\n' "$ZENY_STORAGE_MIRROR_ACCESS_KEY" "$ZENY_STORAGE_MIRROR_SECRET_KEY" |
        mc alias set src "$ZENY_STORAGE_MIRROR_ENDPOINT" >/dev/null 2>&1; then
        log "não consegui configurar o acesso à origem ($ZENY_STORAGE_MIRROR_ENDPOINT); tento de novo em 60 s"
        sleep 60
        continue
    fi
    if ! printf '%s\n%s\n' "$ZENY_BACKUP_FILES_S3_ACCESS_KEY" "$ZENY_BACKUP_FILES_S3_SECRET_KEY" |
        mc alias set dst "https://$ZENY_BACKUP_S3_ENDPOINT:$ZENY_BACKUP_S3_PORT" --path "$path_flag" >/dev/null 2>&1; then
        log "não consegui configurar o acesso ao destino ($ZENY_BACKUP_S3_ENDPOINT:$ZENY_BACKUP_S3_PORT); tento de novo em 60 s"
        sleep 60
        continue
    fi

    rc_src=0
    has_objects "$src" || rc_src=$?
    rc_dst=0
    has_objects "$dst" || rc_dst=$?
    if [ "$rc_src" -eq 2 ] || [ "$rc_dst" -eq 2 ]; then
        log "não consegui listar a origem ou o destino; tento de novo em 60 s"
        sleep 60
        continue
    fi

    remove="--remove"
    if [ "$rc_src" -eq 1 ] && [ "$rc_dst" -eq 0 ]; then
        remove=""
        log "RECUSA do --remove: a origem ($ZENY_STORAGE_BUCKET) está vazia (origem vazia) e o destino ($ZENY_BACKUP_FILES_BUCKET) não; espelho sem remover, para não apagar a cópia corrente"
    fi

    log "espelhando $ZENY_STORAGE_BUCKET para $ZENY_BACKUP_FILES_BUCKET ${remove:+(com remoção)}"
    # $remove sem aspas de propósito: vazio some da linha de comando.
    # shellcheck disable=SC2086
    mc mirror --watch --overwrite $remove "$src" "$dst" || log "o mc terminou com erro"
    log "o espelho parou; recomeço em 60 s"
    sleep 60
done
