#!/usr/bin/env bash
# Autoteste (M8 E10) dos scripts de backup, espelho e preparo dos usuários S3, sem Docker e sem rede: `mc`, `pgbackrest`,
# `sleep` e `docker-entrypoint.sh` de mentira no PATH, e os scripts reais rodados com `sh`. Ataca a autorização (políticas
# dos usuários de serviço), o segredo (nada em argv nem na saída), a guarda do --remove do espelho, as recusas de chave
# e de ZENY_BACKUP_ARCHIVE_TIMEOUT, e conferências estáticas (nada de --insecure/verify-tls=n). Sai com 0 só se tudo passa.
#
#   bash docker/backup/test/run-backup-selftest.sh
set -uo pipefail
umask 077

bk=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
dk=$(cd "$bk/.." && pwd -P)
base=$(mktemp -d "${TMPDIR:-/tmp}/run-backup-selftest.XXXXXX")
trap 'rm -rf -- "$base"' EXIT
N=0 F=0
check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then printf 'OK     %s\n' "$1"; else
        F=$((F + 1)); printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}
has() { if [[ $1 == *"$2"* ]]; then echo sim; else echo nao; fi; }

mkdir -p "$base/bin" "$base/lib"
# mc de mentira: registra argv (MC_ARGV) e a entrada padrão dos "alias set"/"user add" (MC_STDIN); guarda as políticas.
cat >"$base/bin/mc" <<'FAKE'
#!/usr/bin/env bash
echo "mc $*" >>"$MC_ARGV"
case "$1 $2 $3" in
    "alias set "* | "admin user add") cat >>"$MC_STDIN" ;;
esac
if [ "$1 $2" = "admin policy" ] && [ "$3" = create ]; then cp "$6" "$POLICY_DIR/$5.json"; fi
if [ "$1 $2 $3" = "admin user info" ]; then echo "{\"policies\":[${FAKE_POLICIES:-}]}"; fi
if [ "$1" = ls ]; then
    case "${@: -1}" in
        src/*) [ "${FAKE_SRC_RC:-0}" -eq 0 ] || exit 1; [ -z "${FAKE_SRC_LS:-}" ] || echo "$FAKE_SRC_LS" ;;
        dst/*) [ "${FAKE_DST_RC:-0}" -eq 0 ] || exit 1; [ -z "${FAKE_DST_LS:-}" ] || echo "$FAKE_DST_LS" ;;
    esac
fi
exit 0
FAKE
cat >"$base/bin/sleep" <<'FAKE'
#!/usr/bin/env bash
echo "sleep $*" >>"$MC_ARGV"
kill -KILL "$PPID"   # o laço do espelho tem teto: um ciclo
FAKE
cat >"$base/bin/pgbackrest" <<'FAKE'
#!/usr/bin/env bash
echo "pgbackrest $*" >>"$MC_ARGV"
FAKE
chmod +x "$base/bin/"*
export MC_ARGV=$base/argv MC_STDIN=$base/stdin POLICY_DIR=$base/pol
mkdir -p "$POLICY_DIR"
PATH=$base/bin:$PATH
reset() { rm -f "$MC_ARGV" "$MC_STDIN"; rm -rf "$POLICY_DIR"; mkdir -p "$POLICY_DIR"; : >"$MC_ARGV"; : >"$MC_STDIN"; }

ROOTPW=rootpw-SEGREDO-1 APPSEC=appsec-SEGREDO-2 MIRSEC=mirsec-SEGREDO-3 BKSEC=bksec-SEGREDO-4

# ---------- init-storage.sh ----------
storage_env=(ZENY_STORAGE_INIT_ENDPOINT=http://x:9000 MINIO_ROOT_USER=root MINIO_ROOT_PASSWORD=$ROOTPW ZENY_STORAGE_BUCKET=zeny-files
    ZENY_STORAGE_ACCESS_KEY=app ZENY_STORAGE_SECRET_KEY=$APPSEC MC_CONFIG_DIR=$base/mc1)
run_storage() { reset; out=$(env "${storage_env[@]}" FAKE_POLICIES='"zeny-app-zeny-files","zeny-mirror-read-zeny-files"' "$@" sh "$dk/storage/init-storage.sh" 2>&1); rc=$?; }

run_storage ZENY_STORAGE_MIRROR_ACCESS_KEY=root ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC
check "init-storage recusa chave do espelho igual ao root" 1 "$rc"
check "init-storage: recusa do root nomeia a variável" sim "$(has "$out" ZENY_STORAGE_MIRROR_ACCESS_KEY)"
check "init-storage: recusa do root não cria usuário" nao "$(has "$(cat "$MC_ARGV")" 'user add')"
run_storage ZENY_STORAGE_MIRROR_ACCESS_KEY=app ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC
check "init-storage recusa chave do espelho igual à da api" 1 "$rc"
run_storage ZENY_STORAGE_MIRROR_ACCESS_KEY=mir
check "init-storage recusa só a chave do espelho (sem segredo)" 1 "$rc"
run_storage ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC
check "init-storage recusa só o segredo do espelho (sem chave)" 1 "$rc"
run_storage
check "init-storage sem as variáveis do espelho segue (compatível com o MinioContainer)" 0 "$rc"
check "init-storage sem espelho não cria política do espelho" nao "$(has "$(cat "$MC_ARGV")" zeny-mirror-read)"
run_storage ZENY_STORAGE_MIRROR_ACCESS_KEY=mir ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC FAKE_POLICIES='"zeny-app-zeny-files","zeny-mirror-read-zeny-files"'
check "init-storage com espelho conclui" 0 "$rc"
pol=$(cat "$POLICY_DIR/zeny-mirror-read-zeny-files.json" 2>/dev/null)
check "política do espelho existe" sim "$(has "$pol" s3:GetObject)"
for act in s3:PutObject s3:DeleteObject 's3:*' 'admin:' s3:CreateBucket s3:DeleteBucket s3:PutBucketPolicy; do
    check "política do espelho não concede $act" nao "$(has "$pol" "$act")"
done
check "política do espelho só cita o bucket dos anexos" 2 "$(grep -o 'arn:aws:s3:::[^"]*' <<<"$pol" | grep -c 'zeny-files')"
check "política do espelho não cita outro recurso" 2 "$(grep -o 'arn:aws:s3' <<<"$pol" | wc -l)"
check "init-storage: segredos fora do argv" nao "$(has "$(cat "$MC_ARGV")" SEGREDO)"
check "init-storage: segredos fora da saída" nao "$(has "$out" SEGREDO)"
check "init-storage: segredo do espelho entrou pela entrada padrão" sim "$(has "$(cat "$MC_STDIN")" $MIRSEC)"
run_storage ZENY_STORAGE_MIRROR_ACCESS_KEY=mir ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC FAKE_POLICIES='"zeny-app-zeny-files"'
check "init-storage falha se a política do espelho não anexou" 1 "$rc"

# ---------- init-backup-target.sh ----------
mkdir -p "$base/certs"; : >"$base/certs/ca.crt"
sed "s|/certs/ca.crt|$base/certs/ca.crt|" "$bk/init-backup-target.sh" >"$base/ibt.sh"
tgt_env=(ZENY_BACKUP_INIT_ENDPOINT=https://t:9000 MINIO_ROOT_USER=troot MINIO_ROOT_PASSWORD=$ROOTPW ZENY_BACKUP_S3_BUCKET=zeny-backup
    ZENY_BACKUP_FILES_BUCKET=zeny-mirror ZENY_BACKUP_S3_ACCESS_KEY=bk ZENY_BACKUP_S3_SECRET_KEY=$BKSEC MC_CONFIG_DIR=$base/mc2)
run_tgt() { reset; out=$(env "${tgt_env[@]}" "$@" sh "$base/ibt.sh" 2>&1); rc=$?; }
run_tgt ZENY_BACKUP_S3_ACCESS_KEY=troot
check "init-backup-target recusa chave igual ao root" 1 "$rc"
run_tgt ZENY_BACKUP_FILES_BUCKET=zeny-backup
check "init-backup-target recusa os dois buckets iguais" 1 "$rc"
for d in 0 abc '' -1 '1 2'; do
    run_tgt ZENY_BACKUP_FILES_NONCURRENT_DAYS="$d"
    check "init-backup-target recusa NONCURRENT_DAYS '$d'" 1 "$rc"
done
run_tgt MINIO_ROOT_PASSWORD=
check "init-backup-target recusa senha root vazia (saída diferente de 0)" sim "$([ "$rc" -ne 0 ] && echo sim || echo nao)"
run_tgt FAKE_POLICIES='"zeny-backup-target"'
pol=$(cat "$POLICY_DIR/zeny-backup-target.json" 2>/dev/null)
check "init-backup-target conclui" 0 "$rc"
check "política do destino cita só os dois buckets" 4 "$(grep -o 'arn:aws:s3' <<<"$pol" | wc -l)"
check "política do destino não cita curinga de bucket" nao "$(has "$pol" 'arn:aws:s3:::*"')"
for act in 's3:*' 'admin:' s3:CreateBucket s3:DeleteBucket s3:PutBucketPolicy s3:PutBucketVersioning s3:PutLifecycleConfiguration; do
    check "política do destino não concede $act" nao "$(has "$pol" "$act")"
done
check "init-backup-target: segredos fora do argv" nao "$(has "$(cat "$MC_ARGV")" SEGREDO)"
check "init-backup-target: segredos fora da saída" nao "$(has "$out" SEGREDO)"
check "init-backup-target: nenhum --insecure" nao "$(has "$(cat "$MC_ARGV")" insecure)"
run_tgt FAKE_POLICIES=
check "init-backup-target falha se a política não anexou" 1 "$rc"

# ---------- mirror-entrypoint.sh: guarda do --remove ----------
mir_env=(ZENY_STORAGE_MIRROR_ENDPOINT=http://storage:9000 ZENY_STORAGE_BUCKET=zeny-files ZENY_STORAGE_MIRROR_ACCESS_KEY=mir
    ZENY_STORAGE_MIRROR_SECRET_KEY=$MIRSEC ZENY_BACKUP_S3_ENDPOINT=t ZENY_BACKUP_S3_PORT=9000 ZENY_BACKUP_FILES_BUCKET=zeny-mirror
    ZENY_BACKUP_FILES_S3_ACCESS_KEY=bk ZENY_BACKUP_FILES_S3_SECRET_KEY=$BKSEC MC_CONFIG_DIR=$base/mc3)
run_mir() { reset; out=$(env "${mir_env[@]}" "$@" sh "$bk/mirror-entrypoint.sh" 2>&1); rc=$?; mirror_line=$(grep '^mc mirror' "$MC_ARGV" || true); }
run_mir FAKE_SRC_LS="a.txt" FAKE_DST_LS="a.txt"
check "espelho com origem e destino cheios usa --remove" sim "$(has "$mirror_line" --remove)"
check "espelho usa --watch" sim "$(has "$mirror_line" --watch)"
run_mir FAKE_SRC_LS="" FAKE_DST_LS="a.txt"
check "espelho com origem vazia e destino cheio NÃO usa --remove" nao "$(has "$mirror_line" --remove)"
check "espelho ainda espelha (sem remover) com origem vazia" sim "$(has "$mirror_line" 'mc mirror')"
check "espelho registra a recusa do --remove" sim "$(has "$out" RECUSA)"
run_mir FAKE_SRC_LS="" FAKE_DST_LS=""
check "espelho com os dois vazios usa --remove (nada a proteger)" sim "$(has "$mirror_line" --remove)"
run_mir FAKE_SRC_LS="a.txt" FAKE_DST_LS=""
check "espelho com origem cheia e destino vazio usa --remove" sim "$(has "$mirror_line" --remove)"
run_mir FAKE_SRC_RC=1 FAKE_DST_LS="a.txt"
check "falha ao listar a origem não vira 'vazia': não espelha" "" "$mirror_line"
run_mir FAKE_SRC_LS="" FAKE_DST_RC=1
check "falha ao listar o destino: não espelha" "" "$mirror_line"
run_mir FAKE_SRC_LS="a.txt" FAKE_DST_LS="a.txt"
check "espelho: segredos fora do argv" nao "$(has "$(cat "$MC_ARGV")" SEGREDO)"
check "espelho: segredos fora da saída" nao "$(has "$out" SEGREDO)"
check "espelho: destino por https" sim "$(has "$(cat "$MC_ARGV")" 'https://t:9000')"
check "espelho: nenhum --insecure" nao "$(has "$(cat "$MC_ARGV")" insecure)"
check "espelho: estilo padrão do URI é path (--path on)" sim "$(has "$(grep 'alias set dst' "$MC_ARGV")" '--path on')"
run_mir ZENY_BACKUP_S3_URI_STYLE=host FAKE_SRC_LS="a.txt" FAKE_DST_LS="a.txt"
check "espelho com estilo host usa --path off" sim "$(has "$(grep 'alias set dst' "$MC_ARGV")" '--path off')"
run_mir ZENY_BACKUP_S3_URI_STYLE=virtual
check "espelho recusa estilo de URI inválido" 1 "$rc"
check "espelho: recusa do estilo nomeia a variável" sim "$(has "$out" ZENY_BACKUP_S3_URI_STYLE)"
run_mir ZENY_BACKUP_FILES_S3_ACCESS_KEY=
check "espelho recusa credencial do destino vazia" sim "$([ "$rc" -ne 0 ] && echo sim || echo nao)"
run_mir ZENY_BACKUP_S3_CA_FILE=/nao/existe
check "espelho recusa CA ilegível" 1 "$rc"
run_mir ZENY_STORAGE_MIRROR_SECRET_KEY=
check "espelho recusa segredo de origem vazio (saída diferente de 0)" sim "$([ "$rc" -ne 0 ] && echo sim || echo nao)"

# ---------- restore-db.sh / restore-files.sh ----------
mkdir -p "$base/pgdata"; : >"$base/pgdata/PG_VERSION"
reset; out=$(PGBACKREST_PG1_PATH=$base/pgdata sh "$bk/restore-db.sh" 2>&1); rc=$?
check "restore-db recusa volume com cluster" 1 "$rc"
check "restore-db com cluster não chama o pgbackrest" nao "$(has "$(cat "$MC_ARGV")" 'pgbackrest')"
reset; mkdir -p "$base/pgempty"; PGBACKREST_PG1_PATH=$base/pgempty ZENY_RESTORE_TARGET="2026-11-28 14:30:00+00" sh "$bk/restore-db.sh" >/dev/null 2>&1
check "restore-db passa o alvo como --target=... e promove" sim "$(has "$(cat "$MC_ARGV")" '--target-action=promote')"
reset; out=$(env ZENY_STORAGE_RESTORE_ENDPOINT=http://x ZENY_STORAGE_BUCKET=b MINIO_ROOT_USER=r MINIO_ROOT_PASSWORD=$ROOTPW ZENY_BACKUP_S3_ENDPOINT=t \
    ZENY_BACKUP_S3_PORT=9000 ZENY_BACKUP_FILES_BUCKET=m ZENY_BACKUP_S3_ACCESS_KEY=bk ZENY_BACKUP_S3_SECRET_KEY=$BKSEC MC_CONFIG_DIR=$base/mc4 \
    sh "$bk/restore-files.sh" 2>&1)
check "restore-files: segredos fora do argv" nao "$(has "$(cat "$MC_ARGV")" SEGREDO)"
check "restore-files: segredos fora da saída" nao "$(has "$out" SEGREDO)"
check "restore-files não usa --remove" nao "$(has "$(cat "$MC_ARGV")" --remove)"
# a credencial do espelho (ZENY_BACKUP_FILES_S3_*) vale antes da do pgBackRest (ZENY_BACKUP_S3_*), como no storage-mirror
rf_env=(ZENY_STORAGE_RESTORE_ENDPOINT=http://x ZENY_STORAGE_BUCKET=b MINIO_ROOT_USER=r MINIO_ROOT_PASSWORD=$ROOTPW ZENY_BACKUP_S3_ENDPOINT=t
    ZENY_BACKUP_S3_PORT=9000 ZENY_BACKUP_FILES_BUCKET=m MC_CONFIG_DIR=$base/mc5)
reset; out=$(env "${rf_env[@]}" ZENY_BACKUP_FILES_S3_ACCESS_KEY=fk ZENY_BACKUP_FILES_S3_SECRET_KEY=fsec-SEGREDO-5 sh "$bk/restore-files.sh" 2>&1); rc=$?
check "restore-files: só a credencial do espelho basta" "0:sim" "$rc:$(has "$(cat "$MC_STDIN")" fsec-SEGREDO-5)"
reset; out=$(env "${rf_env[@]}" ZENY_BACKUP_S3_ACCESS_KEY=bk ZENY_BACKUP_S3_SECRET_KEY=$BKSEC ZENY_BACKUP_FILES_S3_ACCESS_KEY=fk \
    ZENY_BACKUP_FILES_S3_SECRET_KEY=fsec-SEGREDO-5 sh "$bk/restore-files.sh" 2>&1); rc=$?
check "restore-files: a do espelho tem precedência" "0:sim:nao" "$rc:$(has "$(cat "$MC_STDIN")" fsec-SEGREDO-5):$(has "$(cat "$MC_STDIN")" "$BKSEC")"
for st in "host:off" "path:on" ":on"; do
    stl=(); [ -z "${st%%:*}" ] || stl=(ZENY_BACKUP_S3_URI_STYLE="${st%%:*}")
    reset; out=$(env "${rf_env[@]}" ZENY_BACKUP_S3_ACCESS_KEY=bk ZENY_BACKUP_S3_SECRET_KEY=$BKSEC "${stl[@]}" sh "$bk/restore-files.sh" 2>&1); rc=$?
    check "restore-files: estilo '${st%%:*}' vira --path ${st##*:} no alias do destino" "0:sim" "$rc:$(has "$(cat "$MC_ARGV")" "alias set src https://t:9000 --path ${st##*:}")"
done
reset; out=$(env "${rf_env[@]}" ZENY_BACKUP_S3_ACCESS_KEY=bk ZENY_BACKUP_S3_SECRET_KEY=$BKSEC ZENY_BACKUP_S3_URI_STYLE=virtual sh "$bk/restore-files.sh" 2>&1); rc=$?
check "restore-files: estilo inválido recusa nomeando a variável" "1:sim" "$rc:$(has "$out" ZENY_BACKUP_S3_URI_STYLE)"
check "compose.restore.yaml passa ZENY_BACKUP_S3_URI_STYLE ao restore-files" sim \
    "$(has "$(sed -n '/^  restore-files:/,$p' "$bk/compose.restore.yaml")" ZENY_BACKUP_S3_URI_STYLE)"
reset; out=$(env "${rf_env[@]}" sh "$bk/restore-files.sh" 2>&1); rc=$?
check "restore-files: sem nenhuma credencial recusa nomeando a variável" "recusa:sim" "$([ "$rc" -ne 0 ] && echo recusa):$(has "$out" ZENY_BACKUP_FILES_S3_ACCESS_KEY)"

# ---------- ZENY_BACKUP_ARCHIVE_TIMEOUT (db e backup) ----------
sed "s|/usr/local/share/zeny|$dk/postgres|" "$dk/postgres/zeny-entrypoint.sh" >"$base/zeny-entrypoint.sh"
# o lib do backup-entrypoint tem o mesmo nome no db (docker/postgres/lib-backup-env.sh)
mkdir -p "$base/share"; cp "$dk/postgres/lib-backup-env.sh" "$base/share/"
sed "s|/usr/local/share/zeny|$base/share|" "$dk/postgres/zeny-entrypoint.sh" >"$base/db-entry.sh"
sed "s|/usr/local/share/zeny|$base/share|" "$bk/backup-entrypoint.sh" | sed 's|^until prepare; do|exit 77\nuntil prepare; do|' >"$base/bk-entry.sh"
printf '#!/bin/sh\necho DB-ENTRYPOINT-OFICIAL\n' >"$base/bin/docker-entrypoint.sh"; chmod +x "$base/bin/docker-entrypoint.sh"
for v in 0 3601 abc -5 1.5 '1 2' 99999999999 00; do
    out=$(ZENY_BACKUP_ARCHIVE_TIMEOUT=$v sh "$base/db-entry.sh" postgres 2>&1); rc=$?
    check "db recusa ARCHIVE_TIMEOUT '$v'" "1:nao:sim" "$rc:$(has "$out" OFICIAL):$(has "$out" ZENY_BACKUP_ARCHIVE_TIMEOUT)"
    out=$(ZENY_BACKUP_ARCHIVE_TIMEOUT=$v sh "$base/bk-entry.sh" 2>&1); rc=$?
    check "backup recusa ARCHIVE_TIMEOUT '$v'" "1:sim" "$rc:$(has "$out" ZENY_BACKUP_ARCHIVE_TIMEOUT)"
done
for v in 1 300 3600 0300 007; do
    out=$(ZENY_BACKUP_ARCHIVE_TIMEOUT=$v sh "$base/db-entry.sh" postgres 2>&1); rc=$?
    check "db aceita ARCHIVE_TIMEOUT '$v'" "0:sim" "$rc:$(has "$out" OFICIAL)"
    ZENY_BACKUP_ARCHIVE_TIMEOUT=$v sh "$base/bk-entry.sh" >/dev/null 2>&1; rc=$?
    check "backup aceita ARCHIVE_TIMEOUT '$v' (passa da validação)" 77 "$rc"
done
for pair in ZENY_BACKUP_FULL_HOUR=24 ZENY_BACKUP_FULL_HOUR=abc ZENY_BACKUP_RETENTION_FULL=0 ZENY_BACKUP_RETENTION_FULL=x; do
    out=$(env "$pair" sh "$base/bk-entry.sh" 2>&1); rc=$?
    check "backup recusa $pair" "1:sim" "$rc:$(has "$out" "${pair%%=*}")"
done

# ---------- estáticos ----------
check "nenhum --insecure/verify-tls=n nos scripts e no compose de produção" "" \
    "$(grep -rniE -e '--insecure|verify-tls *= *n|--no-verify|tls-verify=n' "$dk/backup" "$dk/postgres" "$dk/storage" "$dk/compose.yaml" "$dk/.env.example" 2>/dev/null | grep -v '/test/' | grep -v 'Nunca\|nunca\|nada de' || true)"
check "nenhum segredo literal no .env.example (valores vazios)" "" \
    "$(grep -E '^(ZENY_BACKUP_CIPHER_PASS|ZENY_BACKUP_S3_SECRET_KEY|ZENY_BACKUP_TARGET_ROOT_PASSWORD|ZENY_STORAGE_MIRROR_SECRET_KEY)=.+' "$dk/.env.example" || true)"
check "repositório do pgBackRest cifrado no compose" sim "$(has "$(cat "$dk/compose.yaml")" 'PGBACKREST_REPO1_CIPHER_TYPE: aes-256-cbc')"
check "nenhuma senha em argumento (command/entrypoint) do compose" "" \
    "$(grep -nE '(PASS|SECRET)[A-Z_]*=\$\{' "$dk/compose.yaml" | grep -E '^\s*[0-9]+:\s*-\s' | grep -vE 'environment' || true)"
# ---------- .env antigo (sem as variáveis novas): o compose recusa nomeando a variável (só interpolação, sem daemon) ----------
if docker compose version >/dev/null 2>&1; then
    git -C "$dk" show 82046a6:docker/.env.example >"$base/old.env" 2>/dev/null &&
        sed -i -E 's/^(ZENY_[A-Z_]*(KEYS|PASSWORD|SECRET_KEY))=$/\1=x/' "$base/old.env" &&
        out=$(PATH=${PATH#"$base/bin:"} docker compose -f "$dk/compose.yaml" --env-file "$base/old.env" config -q 2>&1); rc=$?
    check ".env antigo: compose config recusa" sim "$([ "$rc" -ne 0 ] && echo sim || echo nao)"
    check ".env antigo: a recusa nomeia ZENY_BACKUP_CIPHER_PASS" sim "$(has "$out" ZENY_BACKUP_CIPHER_PASS)"
fi
printf '\n%s casos, %s falhas\n' "$N" "$F"
[ "$F" -eq 0 ]
