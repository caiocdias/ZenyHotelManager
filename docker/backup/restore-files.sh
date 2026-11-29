#!/bin/sh
# Restauração dos anexos (serviço de uso único restore-files do docker/backup/compose.restore.yaml; E10 do M8): copia o
# bucket de espelho do destino externo (ZENY_BACKUP_FILES_BUCKET) para o bucket dos anexos do storage restaurado
# (ZENY_STORAGE_BUCKET), com o root do storage novo (ZENY_STORAGE_ROOT_*), que o storage-init já preparou. Sem --remove:
# só acrescenta; as versões não correntes do espelho não são copiadas (só a versão corrente de cada objeto).
# O destino é lido por HTTPS com o certificado verificado (ZENY_BACKUP_S3_CA_FILE ou, vazia, as CAs do sistema); as
# credenciais entram no mc pela entrada padrão (nada na linha de comando) e nunca vão à saída.
set -eu

: "${ZENY_STORAGE_RESTORE_ENDPOINT:?defina ZENY_STORAGE_RESTORE_ENDPOINT}"
: "${ZENY_STORAGE_BUCKET:?defina ZENY_STORAGE_BUCKET}"
: "${MINIO_ROOT_USER:?defina MINIO_ROOT_USER}"
: "${MINIO_ROOT_PASSWORD:?defina MINIO_ROOT_PASSWORD}"
: "${ZENY_BACKUP_S3_ENDPOINT:?defina ZENY_BACKUP_S3_ENDPOINT}"
: "${ZENY_BACKUP_S3_PORT:?defina ZENY_BACKUP_S3_PORT}"
: "${ZENY_BACKUP_FILES_BUCKET:?defina ZENY_BACKUP_FILES_BUCKET}"
# A credencial do espelho (ZENY_BACKUP_FILES_S3_*) vale antes da do pgBackRest (ZENY_BACKUP_S3_*), como no storage-mirror.
ZENY_BACKUP_FILES_S3_ACCESS_KEY=${ZENY_BACKUP_FILES_S3_ACCESS_KEY:-${ZENY_BACKUP_S3_ACCESS_KEY:-}}
ZENY_BACKUP_FILES_S3_SECRET_KEY=${ZENY_BACKUP_FILES_S3_SECRET_KEY:-${ZENY_BACKUP_S3_SECRET_KEY:-}}
: "${ZENY_BACKUP_FILES_S3_ACCESS_KEY:?defina ZENY_BACKUP_FILES_S3_ACCESS_KEY (ou ZENY_BACKUP_S3_ACCESS_KEY) no docker/.env}"
: "${ZENY_BACKUP_FILES_S3_SECRET_KEY:?defina ZENY_BACKUP_FILES_S3_SECRET_KEY (ou ZENY_BACKUP_S3_SECRET_KEY) no docker/.env}"

# O estilo de URI do destino é o mesmo do pgBackRest e do espelho (ZENY_BACKUP_S3_URI_STYLE: path, o padrão, ou host).
case "${ZENY_BACKUP_S3_URI_STYLE:-path}" in
    path) path_flag="on" ;;
    host) path_flag="off" ;;
    *)
        echo "ZENY_BACKUP_S3_URI_STYLE inválido (use path ou host): ${ZENY_BACKUP_S3_URI_STYLE}" >&2
        exit 1
        ;;
esac

export MC_CONFIG_DIR="${MC_CONFIG_DIR:-/tmp/zeny-mc}"
trap 'rm -rf "$MC_CONFIG_DIR"' EXIT
mkdir -p "$MC_CONFIG_DIR/certs/CAs"
if [ -n "${ZENY_BACKUP_S3_CA_FILE:-}" ]; then
    [ -r "$ZENY_BACKUP_S3_CA_FILE" ] || { echo "ZENY_BACKUP_S3_CA_FILE não legível: $ZENY_BACKUP_S3_CA_FILE" >&2; exit 1; }
    cp "$ZENY_BACKUP_S3_CA_FILE" "$MC_CONFIG_DIR/certs/CAs/zeny-backup-target.crt"
fi

printf '%s\n%s\n' "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" | mc alias set dst "$ZENY_STORAGE_RESTORE_ENDPOINT" >/dev/null
printf '%s\n%s\n' "$ZENY_BACKUP_FILES_S3_ACCESS_KEY" "$ZENY_BACKUP_FILES_S3_SECRET_KEY" |
    mc alias set src "https://$ZENY_BACKUP_S3_ENDPOINT:$ZENY_BACKUP_S3_PORT" --path "$path_flag" >/dev/null

echo "restore-files: copiando $ZENY_BACKUP_FILES_BUCKET (espelho) para $ZENY_STORAGE_BUCKET (storage restaurado)"
mc mirror --overwrite "src/$ZENY_BACKUP_FILES_BUCKET" "dst/$ZENY_STORAGE_BUCKET"
