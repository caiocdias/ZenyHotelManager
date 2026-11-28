#!/bin/sh
# Gera a CA própria e o certificado TLS do backup-target (o destino simulado do backup; só desenvolvimento). O pgBackRest
# só fala com um S3 por HTTPS e confere o certificado contra a CA (nunca com a verificação desligada); como o destino
# simulado não tem certificado público, a CA nasce aqui, uma vez, no volume backup-target-certs:
#
#   ca.crt           a CA, lida pelo db e pelo backup (PGBACKREST_REPO1_STORAGE_CA_FILE) e pelo mc do preparo
#   public.crt       o certificado do backup-target (SAN: backup-target, localhost), lido pelo MinIO
#   private.key      a chave dele, lida pelo MinIO
#
# Idempotente: reaproveita o que já existe e ainda vale por mais de 30 dias; senão, refaz a CA e o certificado (o db e o
# backup leem a ca.crt do volume a cada uso). A chave da CA nunca fica no volume (é apagada depois de assinar), e a do
# servidor fica legível (o volume só existe na rede do compose, é de desenvolvimento e não vale fora dele).
# Roda no serviço backup-target-certs do docker/compose.yaml, como root, na imagem zeny-postgres (traz o openssl).
set -eu

dir=/certs
days=3650

if [ -s "$dir/ca.crt" ] && [ -s "$dir/public.crt" ] && [ -s "$dir/private.key" ] \
    && openssl x509 -in "$dir/public.crt" -noout -checkend $((30 * 86400)) >/dev/null 2>&1 \
    && openssl verify -CAfile "$dir/ca.crt" "$dir/public.crt" >/dev/null 2>&1; then
    echo "Certificado do backup-target já existe e vale por mais de 30 dias: nada a fazer"
    exit 0
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
umask 022

openssl req -x509 -newkey rsa:3072 -nodes -keyout "$work/ca.key" -out "$work/ca.crt" -days "$days" \
    -subj "/CN=Zeny backup-target (CA de desenvolvimento)" >/dev/null 2>&1
openssl req -newkey rsa:3072 -nodes -keyout "$work/private.key" -out "$work/server.csr" \
    -subj "/CN=backup-target" >/dev/null 2>&1
printf 'subjectAltName=DNS:backup-target,DNS:localhost\nbasicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n' >"$work/ext.cnf"
openssl x509 -req -in "$work/server.csr" -CA "$work/ca.crt" -CAkey "$work/ca.key" -CAcreateserial \
    -out "$work/public.crt" -days "$days" -extfile "$work/ext.cnf" >/dev/null 2>&1

cp "$work/ca.crt" "$work/public.crt" "$work/private.key" "$dir/"
chmod 644 "$dir/ca.crt" "$dir/public.crt" "$dir/private.key"
echo "Certificado do backup-target gerado (CA própria, válido por $days dias)"
