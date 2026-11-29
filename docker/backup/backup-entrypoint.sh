#!/bin/sh
# Entrada do serviço backup (E10 do M8, RNF-07): valida as variáveis, cria o stanza do pgBackRest (idempotente), confere o
# repositório (check), faz a base completa se o repositório ainda não tem nenhuma e, depois, uma base completa por dia, às
# ZENY_BACKUP_FULL_HOUR (hora UTC). Em falha, registra (o pgBackRest nunca escreve os segredos) e tenta de novo: 60 s no
# preparo, 15 min na base diária; nunca um laço apertado. O WAL é arquivado pelo db (archive_command), não por este serviço.
# A configuração do pgBackRest vem do ambiente (PGBACKREST_*, montado no docker/compose.yaml a partir de ZENY_BACKUP_*).
set -eu

. /usr/local/share/zeny/lib-backup-env.sh
require_archive_timeout || exit 1
require_int_range ZENY_BACKUP_FULL_HOUR "${ZENY_BACKUP_FULL_HOUR:-3}" 0 23 "hora UTC da base completa diária" || exit 1
require_int_range ZENY_BACKUP_RETENTION_FULL "${ZENY_BACKUP_RETENTION_FULL:-7}" 1 9999 "bases completas mantidas" || exit 1

full_hour=$(printf '%s' "${ZENY_BACKUP_FULL_HOUR:-3}" | sed 's/^0*//')
full_hour=${full_hour:-0}
ready_file=/tmp/backup-ready
rm -f "$ready_file"

log() {
    printf '%s backup: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"
}

# Métricas (E18 do M8): o coletor e o `busybox httpd` sobem antes do preparo, para o Prometheus ver o backup mesmo com o destino
# fora (collect_success 0). O httpd serve só o docroot www (o arquivo metrics), na porta 9188 da rede interna; o EXIT os encerra.
metrics_dir=${ZENY_METRICS_DIR:-/tmp/zeny-metrics}
metrics_bin=/usr/local/bin/zeny-backup-metrics.sh
mkdir -p "$metrics_dir/www"
sh "$metrics_bin" &
busybox httpd -f -p 9188 -h "$metrics_dir/www" &
trap 'rc=$?; kill $(jobs -p) 2>/dev/null || true; exit $rc' EXIT

# Dorme <segundos> sem prender o sinal: o TERM do docker stop encerra o serviço na hora.
trap 'kill $(jobs -p) 2>/dev/null; exit 0' TERM INT
nap() {
    sleep "$1" &
    wait $!
}

# Segundos até a próxima ocorrência de <hora>:00 UTC (hoje, se ainda não passou; senão, amanhã).
seconds_until_full_hour() {
    now=$(date -u +%s)
    target=$(date -u -d "$(date -u +%F) $(printf '%02d' "$full_hour"):00:00" +%s)
    [ "$target" -gt "$now" ] || target=$((target + 86400))
    echo $((target - now))
}

# prepare: o stanza, o check e a primeira base completa (só se o repositório não tem nenhuma).
prepare() {
    pgbackrest stanza-create || return 1
    pgbackrest check || return 1
    if ! pgbackrest info --output=json | grep -q '"type":"full"'; then
        log "repositório sem base completa: fazendo a primeira"
        pgbackrest backup --type=full || return 1
    fi
}

until prepare; do
    log "preparo falhou (destino fora do ar ou configuração errada?): nova tentativa em 60 s"
    nap 60
done
sh "$metrics_bin" --once || true
touch "$ready_file"
log "repositório pronto; próxima base completa às ${full_hour}:00 UTC"

while :; do
    wait_s=$(seconds_until_full_hour)
    log "próxima base completa em ${wait_s} s"
    nap "$wait_s"
    until pgbackrest backup --type=full; do
        log "base completa falhou: nova tentativa em 15 min"
        nap 900
    done
    log "base completa concluída"
    sh "$metrics_bin" --once || true
done
