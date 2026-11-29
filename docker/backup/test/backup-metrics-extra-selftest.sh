#!/usr/bin/env bash
# Autoteste adicional (M8 E18, testador) do coletor docker/postgres/backup-metrics.sh: entradas hostis das fontes e segredo.
# `pgbackrest` e `psql` de mentira no PATH, sem Docker. Ataca: JSON inválido, timestamp não numérico/negativo/notação
# científica, saída do pgbackrest com texto de segredo (não pode vazar), falha do psql no meio, uso inválido, e o arquivo
# publicado nunca vazio nem pela metade durante coletas repetidas.
#
#   bash docker/backup/test/backup-metrics-extra-selftest.sh
set -uo pipefail
umask 077
bk=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
dk=$(cd "$bk/.." && pwd -P)
base=$(mktemp -d "${TMPDIR:-/tmp}/backup-metrics-extra.XXXXXX")
trap 'rm -rf -- "$base"' EXIT
N=0 F=0
check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then printf 'OK     %s\n' "$1"; else
        F=$((F + 1)); printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}
mkdir -p "$base/bin"
cat >"$base/bin/pgbackrest" <<'FAKE'
#!/usr/bin/env bash
case "${FAKE_MODE:-good}" in
    good) echo '[{"backup":[{"type":"full","timestamp":{"stop":1700000100}}]}]' ;;
    garbage) echo 'isto nao e json SEGREDO-NA-SAIDA'; echo "key=$PGBACKREST_REPO1_S3_KEY_SECRET" >&2 ;;
    badts) echo '[{"backup":[{"type":"full","timestamp":{"stop":"1e9"}}]}]' ;;
    negts) echo '[{"backup":[{"type":"full","timestamp":{"stop":-5}}]}]' ;;
    strts) echo '[{"backup":[{"type":"full","timestamp":{"stop":"abc; rm -rf /"}}]}]' ;;
    nostanza) echo '[]' ;;
esac
exit 0
FAKE
cat >"$base/bin/psql" <<'FAKE'
#!/usr/bin/env bash
case "$*" in
    *pg_ls_archive_statusdir*) [ "${FAKE_READY_FAIL:-0}" -eq 0 ] || exit 2; echo "0|" ;;
    *pg_stat_archiver*) echo "${FAKE_ARCHIVER:-1700000200.5|}" ;;
esac
FAKE
chmod +x "$base/bin/"*
PATH=$base/bin:$PATH
export PGBACKREST_REPO1_S3_KEY_SECRET=SEGREDO-S3 PGBACKREST_REPO1_CIPHER_PASS=SEGREDO-CIFRA
export ZENY_METRICS_DIR=$base/m
metrics=$ZENY_METRICS_DIR/www/metrics
collect() { sh "$dk/postgres/backup-metrics.sh" "${1:---once}" >"$base/out" 2>&1; }
val() { awk -v m="$1" '$1 == m { print $2 }' "$metrics"; }

FAKE_MODE=good collect; check "base: última completa publicada" 1700000100 "$(val zeny_backup_last_full_completion_timestamp_seconds)"
check "base: collect_success 1" 1 "$(val zeny_backup_collect_success)"

for mode in garbage badts negts strts; do
    FAKE_MODE=$mode collect
    check "$mode: sai 0 (não morre)" 0 "$?"
    check "$mode: collect_success 0" 0 "$(val zeny_backup_collect_success)"
    check "$mode: mantém o instante bom anterior (não vira agora nem lixo)" 1700000100 "$(val zeny_backup_last_full_completion_timestamp_seconds)"
    check "$mode: arquivo sem SEGREDO" 0 "$(cat "$metrics" "$base/out" | grep -c SEGREDO)"
    FAKE_MODE=good collect
done

FAKE_MODE=nostanza collect
check "stanza vazia: sai 0" 0 "$?"
check "stanza vazia: a métrica da base completa fica ausente (o alerta de 'sem base' decide)" 0 \
    "$(grep -c '^zeny_backup_last_full_completion_timestamp_seconds ' "$metrics")"
FAKE_MODE=good collect

FAKE_READY_FAIL=1 collect
check "psql do .ready falha: collect_success 0" 0 "$(val zeny_backup_collect_success)"
check "psql do .ready falha: nenhuma métrica de WAL meio publicada (last_archived ausente)" 0 \
    "$(grep -c '^zeny_backup_wal_last_archived_timestamp_seconds ' "$metrics")"
check "psql do .ready falha: base completa continua publicada" 1700000100 "$(val zeny_backup_last_full_completion_timestamp_seconds)"

FAKE_ARCHIVER='1700000200.5|1e9' collect
check "arquivador com número em notação científica: collect_success 0" 0 "$(val zeny_backup_collect_success)"
FAKE_ARCHIVER='-1|' collect
check "arquivador com número negativo: collect_success 0" 0 "$(val zeny_backup_collect_success)"

sh "$dk/postgres/backup-metrics.sh" --invalido >"$base/out" 2>&1
check "argumento inválido sai 2" 2 "$?"

# Troca atômica: um leitor concorrente nunca vê o arquivo vazio ou sem a última linha.
FAKE_MODE=good collect
bad=0
( for _ in $(seq 1 60); do FAKE_MODE=good sh "$dk/postgres/backup-metrics.sh" --once >/dev/null 2>&1; done ) &
w=$!
for _ in $(seq 1 400); do
    c=$(cat "$metrics" 2>/dev/null)
    case $c in *zeny_backup_metrics_collected_timestamp_seconds\ [0-9]*) ;; *) bad=$((bad + 1)) ;; esac
done
wait $w
check "leitor concorrente nunca vê arquivo vazio ou truncado" 0 "$bad"
check "nenhum .tmp sobrou" 0 "$(find "$ZENY_METRICS_DIR" -name '*.tmp' | wc -l)"
echo "----"
echo "coletor de métricas do backup (extra): $((N - F))/$N OK, $F falha(s)"
[ "$F" -eq 0 ]
