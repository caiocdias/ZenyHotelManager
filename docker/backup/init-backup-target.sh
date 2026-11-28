#!/bin/sh
# Prepara o backup-target (o MinIO que simula o storage externo do backup; só desenvolvimento): cria o bucket do
# repositório do pgBackRest e o do espelho dos anexos, e o usuário de serviço do destino (ZENY_BACKUP_S3_ACCESS_KEY),
# com política só desses dois buckets (nada de criar buckets, mudar políticas ou administrar o servidor). Roda no serviço
# backup-target-init do docker/compose.yaml; idempotente: mantém os buckets e os objetos e regrava a senha e a política
# do usuário. A CA do backup-target (volume de certificados) entra no mc; a credencial vai pela entrada padrão, nunca na
# linha de comando.
#
# Variáveis: ZENY_BACKUP_INIT_ENDPOINT (https://backup-target:9000), MINIO_ROOT_USER / MINIO_ROOT_PASSWORD (o root do
# destino), ZENY_BACKUP_S3_BUCKET, ZENY_BACKUP_FILES_BUCKET, ZENY_BACKUP_S3_ACCESS_KEY / ZENY_BACKUP_S3_SECRET_KEY.
set -eu

: "${ZENY_BACKUP_INIT_ENDPOINT:?defina ZENY_BACKUP_INIT_ENDPOINT}"
: "${MINIO_ROOT_USER:?defina ZENY_BACKUP_TARGET_ROOT_USER no docker/.env}"
: "${MINIO_ROOT_PASSWORD:?defina ZENY_BACKUP_TARGET_ROOT_PASSWORD no docker/.env}"
: "${ZENY_BACKUP_S3_BUCKET:?defina ZENY_BACKUP_S3_BUCKET}"
: "${ZENY_BACKUP_FILES_BUCKET:?defina ZENY_BACKUP_FILES_BUCKET}"
: "${ZENY_BACKUP_S3_ACCESS_KEY:?defina ZENY_BACKUP_S3_ACCESS_KEY no docker/.env}"
: "${ZENY_BACKUP_S3_SECRET_KEY:?defina ZENY_BACKUP_S3_SECRET_KEY no docker/.env}"

if [ "$ZENY_BACKUP_S3_ACCESS_KEY" = "$MINIO_ROOT_USER" ]; then
    echo "ZENY_BACKUP_S3_ACCESS_KEY precisa ser diferente de ZENY_BACKUP_TARGET_ROOT_USER" >&2
    exit 1
fi
if [ "$ZENY_BACKUP_S3_BUCKET" = "$ZENY_BACKUP_FILES_BUCKET" ]; then
    echo "ZENY_BACKUP_S3_BUCKET e ZENY_BACKUP_FILES_BUCKET precisam ser buckets diferentes" >&2
    exit 1
fi

export MC_CONFIG_DIR="${MC_CONFIG_DIR:-/tmp/zeny-mc}"
policy_name="zeny-backup-target"
policy_file="$(mktemp)"
trap 'rm -f "$policy_file"; rm -rf "$MC_CONFIG_DIR"' EXIT

# O mc confia nas CAs de $MC_CONFIG_DIR/certs/CAs: a do backup-target gerada pelo backup-target-certs.
mkdir -p "$MC_CONFIG_DIR/certs/CAs"
cp /certs/ca.crt "$MC_CONFIG_DIR/certs/CAs/zeny-backup-target.crt"

printf '%s\n%s\n' "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" | mc alias set target "$ZENY_BACKUP_INIT_ENDPOINT" >/dev/null

for bucket in "$ZENY_BACKUP_S3_BUCKET" "$ZENY_BACKUP_FILES_BUCKET"; do
    mc mb --ignore-existing "target/$bucket"
    # Sem acesso anônimo: tudo passa por credencial.
    mc anonymous set none "target/$bucket" >/dev/null
done

cat >"$policy_file" <<POLICY
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["s3:GetBucketLocation", "s3:ListBucket"],
      "Resource": ["arn:aws:s3:::$ZENY_BACKUP_S3_BUCKET", "arn:aws:s3:::$ZENY_BACKUP_FILES_BUCKET"]
    },
    {
      "Effect": "Allow",
      "Action": [
        "s3:GetObject",
        "s3:PutObject",
        "s3:DeleteObject",
        "s3:AbortMultipartUpload",
        "s3:ListMultipartUploadParts"
      ],
      "Resource": ["arn:aws:s3:::$ZENY_BACKUP_S3_BUCKET/*", "arn:aws:s3:::$ZENY_BACKUP_FILES_BUCKET/*"]
    }
  ]
}
POLICY

mc admin policy create target "$policy_name" "$policy_file" >/dev/null
printf '%s\n%s\n' "$ZENY_BACKUP_S3_ACCESS_KEY" "$ZENY_BACKUP_S3_SECRET_KEY" | mc admin user add target >/dev/null
mc admin policy attach target "$policy_name" --user "$ZENY_BACKUP_S3_ACCESS_KEY" >/dev/null 2>&1 || true
user_info="$(mc admin user info target "$ZENY_BACKUP_S3_ACCESS_KEY" --json)"
case "$user_info" in
    *"\"$policy_name\""*) ;;
    *)
        echo "A política $policy_name não ficou anexada ao usuário do destino" >&2
        exit 1
        ;;
esac

echo "Buckets $ZENY_BACKUP_S3_BUCKET e $ZENY_BACKUP_FILES_BUCKET e usuário $ZENY_BACKUP_S3_ACCESS_KEY prontos (política $policy_name)"
