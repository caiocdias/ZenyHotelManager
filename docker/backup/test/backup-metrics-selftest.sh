#!/usr/bin/env bash
# Autoteste (M8 E18) do coletor de métricas do backup (docker/postgres/backup-metrics.sh, na imagem do db por estar no contexto da build), sem Docker e sem rede:
# `pgbackrest` e `psql` de mentira no PATH. Ataca as 7 métricas com leitura boa, a falha de uma fonte (collect_success 0 sem
# trocar o instante da base completa pelo "agora"), o segmento .ready pendente, a troca atômica do arquivo e o segredo
# (nenhum PGBACKREST_REPO1_* do ambiente aparece no arquivo). Sai com 0 só se tudo passa.
#
#   bash docker/backup/test/backup-metrics-selftest.sh
set -uo pipefail
umask 077

bk=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
dk=$(cd "$bk/.." && pwd -P)
base=$(mktemp -d "${TMPDIR:-/tmp}/backup-metrics-selftest.XXXXXX")
trap 'rm -rf -- "$base"' EXIT
N=0 F=0
check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then printf 'OK     %s\n' "$1"; else
        F=$((F + 1)); printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}

mkdir -p "$base/bin"
# pgbackrest de mentira: `info --output=json` com duas bases completas e uma incremental (FAKE_INFO_RC != 0 falha).
cat >"$base/bin/pgbackrest" <<'FAKE'
#!/usr/bin/env bash
echo "pgbackrest $*" >>"$FAKE_ARGV"
[ "${FAKE_INFO_RC:-0}" -eq 0 ] || { echo "ERROR: [056]: unable to find primary cluster" >&2; exit 56; }
if [ "${FAKE_NO_FULL:-0}" -eq 1 ]; then echo '[{"backup":[],"name":"zeny","status":{"code":0}}]'; exit 0; fi
echo "[{\"backup\":[{\"type\":\"full\",\"timestamp\":{\"start\":1700000000,\"stop\":${FAKE_FULL_STOP:-1700000100}}},{\"type\":\"incr\",\"timestamp\":{\"start\":1700090000,\"stop\":1700090050}},{\"type\":\"full\",\"timestamp\":{\"start\":1699900000,\"stop\":1699900100}}],\"name\":\"zeny\",\"status\":{\"code\":0}}]"
FAKE
# psql de mentira: responde pg_stat_archiver e pg_ls_archive_statusdir (FAKE_PSQL_RC != 0 falha).
cat >"$base/bin/psql" <<'FAKE'
#!/usr/bin/env bash
echo "psql $*" >>"$FAKE_ARGV"
[ "${FAKE_PSQL_RC:-0}" -eq 0 ] || { echo "psql: error: connection to server failed" >&2; exit 2; }
case "$*" in
    *pg_ls_archive_statusdir*) echo "${FAKE_READY:-0|}" ;;
    *pg_stat_archiver*) echo "${FAKE_ARCHIVER:-1700000200.5|1700000100.25}" ;;
esac
FAKE
chmod +x "$base/bin/"*
export FAKE_ARGV=$base/argv
: >"$FAKE_ARGV"
PATH=$base/bin:$PATH

# Segredos do ambiente de mentira: nenhum pode aparecer no arquivo de métricas.
export PGBACKREST_REPO1_S3_KEY=KEY-SEGREDO-1 PGBACKREST_REPO1_S3_KEY_SECRET=SECRET-SEGREDO-2
export PGBACKREST_REPO1_CIPHER_PASS=CIFRA-SEGREDO-3 PGBACKREST_PG1_USER=zeny_migrator PGBACKREST_PG1_DATABASE=zeny
export ZENY_METRICS_DIR=$base/metrics
metrics=$ZENY_METRICS_DIR/www/metrics

collect() { sh "$dk/postgres/backup-metrics.sh" --once >"$base/out" 2>&1; }
val() { awk -v m="$1" '$1 == m { print $2 }' "$metrics"; }
count() { grep -c "^$1 " "$metrics"; }

# ---------- leitura boa ----------
collect; check "coleta única sai 0" 0 "$?"
for m in zeny_backup_last_full_completion_timestamp_seconds zeny_backup_wal_last_archived_timestamp_seconds \
    zeny_backup_wal_last_failed_timestamp_seconds zeny_backup_wal_ready_count zeny_backup_collect_success \
    zeny_backup_metrics_collected_timestamp_seconds; do
    check "leitura boa: $m numérica" 1 "$(val "$m" | grep -Ec '^[0-9]+(\.[0-9]+)?$')"
done
check "leitura boa: base completa = a mais nova (stop)" 1700000100 "$(val zeny_backup_last_full_completion_timestamp_seconds)"
check "leitura boa: último WAL arquivado" 1700000200.5 "$(val zeny_backup_wal_last_archived_timestamp_seconds)"
check "leitura boa: último WAL com falha" 1700000100.25 "$(val zeny_backup_wal_last_failed_timestamp_seconds)"
check "leitura boa: collect_success 1" 1 "$(val zeny_backup_collect_success)"
check "sem .ready: zeny_backup_wal_ready_count 0" 0 "$(val zeny_backup_wal_ready_count)"
check "sem .ready: o instante do mais velho ausente" 0 "$(count zeny_backup_wal_oldest_ready_timestamp_seconds)"
now=$(date +%s); got=$(val zeny_backup_metrics_collected_timestamp_seconds)
check "instante da coleta é de agora (±30 s)" 1 "$([ $((now - got)) -le 30 ] && [ $((got - now)) -le 30 ] && echo 1 || echo 0)"
check "todas as métricas têm HELP e TYPE gauge" 0 "$(grep -c '^zeny_backup_' "$metrics" | awk '{print ($1 >= 6) ? 0 : 1}')"
check "o arquivo tem 6 TYPE gauge (ready_oldest ausente)" 6 "$(grep -c '^# TYPE .* gauge$' "$metrics")"
check "psql pelo socket com o usuário e o banco do pgBackRest" 1 \
    "$(grep -c -- '-h /var/run/postgresql' "$FAKE_ARGV" | awk '{print ($1 > 0) ? 1 : 0}')"

# ---------- .ready pendente: as 7 métricas ----------
FAKE_READY='3|1700000300.75' collect
check ".ready pendente: contagem" 3 "$(val zeny_backup_wal_ready_count)"
check ".ready pendente: instante do mais velho" 1700000300.75 "$(val zeny_backup_wal_oldest_ready_timestamp_seconds)"
check ".ready pendente: 7 TYPE gauge" 7 "$(grep -c '^# TYPE .* gauge$' "$metrics")"

# ---------- pgbackrest info falhando: mantém o instante bom ----------
FAKE_INFO_RC=56 collect; check "info falhando: o coletor não morre (sai 0)" 0 "$?"
check "info falhando: collect_success 0" 0 "$(val zeny_backup_collect_success)"
check "info falhando: instante da base completa igual ao da leitura boa" 1700000100 \
    "$(val zeny_backup_last_full_completion_timestamp_seconds)"
check "info falhando: o WAL continua lido" 1700000200.5 "$(val zeny_backup_wal_last_archived_timestamp_seconds)"
# Uma leitura nova só do WAL (o ciclo de 60 s, sem info) não apaga o resultado do info.
sh "$dk/postgres/backup-metrics.sh" --once-wal >/dev/null 2>&1
check "ciclo só do WAL: mantém collect_success 0 do info" 0 "$(val zeny_backup_collect_success)"

# ---------- psql falhando ----------
collect
FAKE_PSQL_RC=2 collect
check "psql falhando: collect_success 0" 0 "$(val zeny_backup_collect_success)"
check "psql falhando: sem métrica de WAL inventada" 0 "$(count zeny_backup_wal_last_archived_timestamp_seconds)"
check "psql falhando: base completa mantida" 1700000100 "$(val zeny_backup_last_full_completion_timestamp_seconds)"

# ---------- instante bom volta a ser atualizado ----------
FAKE_FULL_STOP=1700099999 collect
check "leitura boa depois: base completa nova" 1700099999 "$(val zeny_backup_last_full_completion_timestamp_seconds)"
check "leitura boa depois: collect_success 1" 1 "$(val zeny_backup_collect_success)"

# ---------- sem base completa ----------
FAKE_NO_FULL=1 collect
check "sem base completa: métrica ausente" 0 "$(count zeny_backup_last_full_completion_timestamp_seconds)"
check "sem base completa: collect_success 1 (as fontes foram lidas)" 1 "$(val zeny_backup_collect_success)"

# ---------- WAL nulo (pg_stat_archiver sem nada) ----------
FAKE_ARCHIVER='|' collect
check "pg_stat_archiver nulo: sem arquivado nem falha" 0 "$(($(count zeny_backup_wal_last_archived_timestamp_seconds) + $(count zeny_backup_wal_last_failed_timestamp_seconds)))"

# ---------- arquivo nunca pela metade: troca por mv; nada de arquivo temporário no docroot ----------
check "o docroot só tem o arquivo metrics" metrics "$(ls -A "$ZENY_METRICS_DIR/www" | tr '\n' ' ' | sed 's/ $//')"
check "o coletor troca o arquivo por mv" 1 "$(grep -Ec 'mv -f "\$tmp" "\$metrics_file"' "$dk/postgres/backup-metrics.sh" | awk '{print ($1 > 0) ? 1 : 0}')"
check "o coletor não escreve direto no arquivo final" 0 "$(grep -Ec '>>? *"?\$(metrics_file|\{metrics_file\})' "$dk/postgres/backup-metrics.sh")"
# Leitor concorrente: nenhuma leitura vê o arquivo incompleto (sempre termina em zeny_backup_metrics_collected...).
(for _ in $(seq 40); do collect; done) &
bad=0
for _ in $(seq 400); do
    [ -f "$metrics" ] || continue
    if ! tail -n1 "$metrics" 2>/dev/null | grep -q '^zeny_backup_metrics_collected_timestamp_seconds '; then bad=$((bad + 1)); fi
done
wait
check "leitura concorrente nunca vê o arquivo pela metade" 0 "$bad"

# ---------- segredo ----------
collect
check "o arquivo não tem segredo do ambiente" 0 "$(grep -c 'SEGREDO' "$metrics")"
check "a saída do coletor não tem segredo" 0 "$(grep -c 'SEGREDO' "$base/out")"
check "o argv do psql/pgbackrest não tem segredo" 0 "$(grep -c 'SEGREDO' "$FAKE_ARGV")"
check "o arquivo só tem linhas de métrica do backup (HELP, TYPE, zeny_backup_)" 0 \
    "$(grep -Evc '^(# HELP zeny_backup_|# TYPE zeny_backup_|zeny_backup_)' "$metrics")"

printf '\n%s verificações, %s falha(s)\n' "$N" "$F"
[ "$F" -eq 0 ]
