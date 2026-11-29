#!/bin/sh
# Coletor de métricas do serviço backup (E18 do M8, RNF-07): escreve, no formato texto do Prometheus, o instante da última
# base completa (pgbackrest info) e o estado do arquivamento do WAL (pg_stat_archiver e os segmentos .ready pendentes).
# O `busybox httpd` do entrypoint serve só o arquivo `www/metrics` na rede interna; o Prometheus o raspa em backup:9188.
#
#   backup-metrics.sh            laço: o WAL a cada 60 s, o `pgbackrest info` a cada 300 s (poupa o S3 da nuvem)
#   backup-metrics.sh --once     uma coleta das duas fontes (o entrypoint a chama depois de cada base completa)
#   backup-metrics.sh --once-wal uma coleta só do WAL (reaproveita o último resultado do info)
#
# Falha de uma fonte (destino S3 fora, banco reiniciando): publica zeny_backup_collect_success 0, mantém o último instante
# bom da base completa (nunca o "agora") e não morre. O arquivo é trocado por mv, nunca lido pela metade. Nada do ambiente
# do pgBackRest (PGBACKREST_REPO1_*) entra no arquivo, no argv ou na saída. ZENY_METRICS_DIR muda o diretório (testes).
set -u

dir=${ZENY_METRICS_DIR:-/tmp/zeny-metrics}
docroot=$dir/www
metrics_file=$docroot/metrics
state_full=$dir/state-last-full
state_info_ok=$dir/state-info-ok
mkdir -p "$docroot" || exit 1

log() {
    printf '%s backup-metrics: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >&2
}

# is_num <valor>: um número decimal sem sinal (o que o epoch do PostgreSQL e do pgBackRest devolve).
is_num() {
    case $1 in
        '' | *[!0-9.]* | .* | *. | *.*.*) return 1 ;;
    esac
}

# put_state <arquivo> <valor>: grava o estado por rename (o laço e o entrypoint podem coletar ao mesmo tempo).
put_state() {
    printf '%s\n' "$2" >"$1.$$" && mv -f "$1.$$" "$1"
}

# collect_info: lê a base completa mais nova. Só um resultado bom troca o instante guardado.
collect_info() {
    out=$(timeout 120 pgbackrest info --output=json 2>/dev/null) &&
        ts=$(printf '%s' "$out" | jq -r '[.[0].backup[]? | select(.type == "full") | .timestamp.stop] | max // empty' 2>/dev/null) &&
        { [ -z "$ts" ] || is_num "$ts"; } || {
        log "pgbackrest info falhou: o instante da base completa fica o da última leitura boa"
        put_state "$state_info_ok" 0
        return 0
    }
    if [ -n "$ts" ]; then put_state "$state_full" "$ts"; else rm -f "$state_full"; fi
    put_state "$state_info_ok" 1
}

psql_q() {
    timeout 20 psql -X -A -t -F '|' -v ON_ERROR_STOP=1 -h /var/run/postgresql \
        -U "${PGBACKREST_PG1_USER:-postgres}" -d "${PGBACKREST_PG1_DATABASE:-postgres}" -c "$1" 2>/dev/null
}

# collect_wal: lê o arquivador e os .ready; deixa wal_ok, arch, failed, ready_count e ready_oldest.
collect_wal() {
    wal_ok=0 arch= failed= ready_count= ready_oldest=
    row=$(psql_q "select coalesce(extract(epoch from last_archived_time)::text, ''), coalesce(extract(epoch from last_failed_time)::text, '') from pg_stat_archiver") || return 0
    arch=${row%%|*} failed=${row#*|}
    { [ -z "$arch" ] || is_num "$arch"; } && { [ -z "$failed" ] || is_num "$failed"; } || { arch= failed=; return 0; }
    row=$(psql_q "select count(*), coalesce(extract(epoch from min(modification))::text, '') from pg_ls_archive_statusdir() where name like '%.ready'") || { arch= failed=; return 0; }
    ready_count=${row%%|*} ready_oldest=${row#*|}
    if ! is_num "$ready_count" || { [ -n "$ready_oldest" ] && ! is_num "$ready_oldest"; }; then
        arch= failed= ready_count= ready_oldest=
        return 0
    fi
    [ "$ready_count" -gt 0 ] 2>/dev/null || ready_oldest=
    wal_ok=1
}

# write_metrics: monta o arquivo ao lado e troca por mv.
write_metrics() {
    full=$(cat "$state_full" 2>/dev/null || true)
    info_ok=$(cat "$state_info_ok" 2>/dev/null || echo 0)
    success=0
    [ "$wal_ok" = 1 ] && [ "$info_ok" = 1 ] && success=1
    tmp=$dir/metrics.$$.tmp
    {
        gauge() { # gauge <nome> <ajuda> <valor> (valor vazio: a métrica fica ausente)
            [ -n "$3" ] || return 0
            printf '# HELP %s %s\n# TYPE %s gauge\n%s %s\n' "$1" "$2" "$1" "$1" "$3"
        }
        gauge zeny_backup_last_full_completion_timestamp_seconds "Instante (epoch) em que a base completa mais nova terminou." "$full"
        gauge zeny_backup_wal_last_archived_timestamp_seconds "Instante (epoch) do último WAL arquivado (pg_stat_archiver)." "$arch"
        gauge zeny_backup_wal_last_failed_timestamp_seconds "Instante (epoch) da última falha de arquivamento do WAL (pg_stat_archiver)." "$failed"
        gauge zeny_backup_wal_ready_count "Segmentos de WAL esperando arquivamento (.ready)." "$ready_count"
        gauge zeny_backup_wal_oldest_ready_timestamp_seconds "Instante (epoch) do segmento .ready mais velho; ausente sem pendência." "$ready_oldest"
        gauge zeny_backup_collect_success "1 se a última coleta leu o pgbackrest info e o pg_stat_archiver; 0 se alguma falhou." "$success"
        gauge zeny_backup_metrics_collected_timestamp_seconds "Instante (epoch) da última coleta, boa ou não." "$(date +%s)"
    } >"$tmp" && mv -f "$tmp" "$metrics_file"
}

case ${1:-} in
    --once) collect_info; collect_wal; write_metrics ;;
    --once-wal) collect_wal; write_metrics ;;
    '')
        trap 'exit 0' TERM INT
        last_info=0
        while :; do
            now=$(date +%s)
            if [ $((now - last_info)) -ge 300 ]; then collect_info; last_info=$now; fi
            collect_wal
            write_metrics
            sleep 60 &
            wait $!
        done
        ;;
    *) log "uso: backup-metrics.sh [--once | --once-wal]"; exit 2 ;;
esac
