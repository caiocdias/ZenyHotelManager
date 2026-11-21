#!/usr/bin/env bash
# Bordas do autoteste da lib-roteiro.sh (M7 E13), sem Docker e sem rede: controles e valores seguros nas formas
# escapadas, segredo vazio, PIN, contagem de valores distintos, NON_JSON_ALLOWED (linha vazia, CR, linha longa, JSON que
# não é objeto), tab na mensagem e o corte do log. Complementa docker/gate/lib-selftest.sh (que não é alterado).
#
#   bash docker/gate/test/lib-edge-selftest.sh
#
# Um caso vermelho aqui é um defeito da lib, não do teste: veja o relatório do testador da E13.
set -uo pipefail
umask 077

work=$(mktemp -d "${TMPDIR:-/tmp}/lib-edge-selftest.XXXXXX")
touch "$work/gate.env"
ROTEIRO=edge
EDGE_ROTEIRO_OUT=$work/edge.out
export EDGE_ROTEIRO_OUT
gate_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
# shellcheck source=docker/gate/lib-roteiro.sh
. "$gate_dir/lib-roteiro.sh" http://localhost:1 edge-gate "$work/gate.env"
trap 'rm -rf -- "$T" "$work"' EXIT

reset_secrets() {
    SECRETS=()
    SECRET_KINDS=()
    SECRET_VALUES=()
}
review_log() {
    printf '%s\n' "$@" >"$work/api.log"
    log_review "$work/api.log"
}

# --- Formas escapadas: controles, valores seguros, vazio, PIN --------------------------------------------------------
reset_secrets
CTL=$'quebra\nlinha\te\x01ctl'
secret "$CTL" controle
# Como o encoder do log escreve: \n, \t e \u0001 (hex maiúsculo; só dígitos aqui).
printf '%s\n' '{"message":"quebra\nlinha\te\u0001ctl"}' >"$work/ctl-json"
check "controle: \\n, \\t e \\u0001 num segredo são acusados na forma do log" controle "$(leaked_kinds "$work/ctl-json")"
printf '%s\n' 'sem nada' >"$work/limpo"
check "controle: arquivo sem o segredo dá nenhum" nenhum "$(leaked_kinds "$work/limpo")"

reset_secrets
secret $'del\x7fx' controle
printf '%s\n' '{"message":"del\u007Fx"}' >"$work/del-json"
check "controle: DEL escrito como \\u007F (Spring) é acusado" controle "$(leaked_kinds "$work/del-json")"

reset_secrets
secret 'Abc-123_def.xyz+/=:@, ok' seguro
check "valor só com caracteres seguros: uma forma só (a crua)" 1 "${#SECRETS[@]}"
printf 'x Abc-123_def.xyz+/=:@, ok y\n' >"$work/seguro"
check "valor só com caracteres seguros: a forma crua é acusada" seguro "$(leaked_kinds "$work/seguro")"

reset_secrets
secret '' vazio
check "segredo vazio: nada é registrado" "0 0" "${#SECRETS[@]} $(distinct_secret_values)"
check "segredo vazio: a varredura de um arquivo qualquer dá nenhum" nenhum "$(leaked_kinds "$work/limpo")"
check "segredo vazio: o redact não altera o texto" "texto igual" "$(redact 'texto igual')"

reset_secrets
secret 'a' curto
check "segredo de 1 caractere: redigido onde aparece, sem erro" "***b***" "$(redact 'aba')"

reset_secrets
secret 123456 PIN
printf '%s\n' '{"pin":"123456","x":1}' >"$work/pin-json"
printf '%s\n' 'pin=123456,' >"$work/pin-virgula"
printf '%s\n' 'id 91234567 e 1234567' >"$work/pin-dentro"
check "PIN entre aspas no JSON é acusado" PIN "$(leaked_kinds "$work/pin-json")"
check "PIN entre sinais é acusado" PIN "$(leaked_kinds "$work/pin-virgula")"
check "PIN dentro de números maiores não é acusado" nenhum "$(leaked_kinds "$work/pin-dentro")"

# --- Valores distintos ---------------------------------------------------------------------------------------------------
reset_secrets
secret 'a"b' x
secret 'a"b' y
check "distintos: o mesmo valor com tipos diferentes conta um" 1 "$(distinct_secret_values)"
secret 'a\"b' z
check "distintos: dois valores com uma forma em comum contam dois" 2 "$(distinct_secret_values)"
reset_secrets
check "distintos: sem nada registrado conta zero" 0 "$(distinct_secret_values)"

# --- NON_JSON_ALLOWED e a revisão do log -----------------------------------------------------------------------------------
reset_secrets
WARN_ALLOWED=()
review_log '' '' 'WARNING: A restricted method in java.lang.System has been called'
check "linha vazia não conta como não-JSON" "1 0" "$LOG_NON_JSON $LOG_UNEXPECTED"

review_log $'WARNING: A restricted method in java.lang.System has been called\r'
check "linha permitida terminada em CR é aceita" "1 0" "$LOG_NON_JSON $LOG_UNEXPECTED"

long=$(printf 'x%.0s' $(seq 1200))
review_log "WARNING: A restricted method in $long"
check "linha permitida muito longa é aceita (a lista corta só o texto mostrado)" "1 0" "$LOG_NON_JSON $LOG_UNEXPECTED"
check "linha longa: o grupo mostrado é cortado em 220 caracteres" sim \
    "$([ "$(awk '{ if (length($0) > m) m = length($0) } END { print m }' "$T/log-groups")" -le 232 ] && echo sim || echo nao)"

review_log ' WARNING: A restricted method in x'
check "prefixo permitido precedido de espaço não é aceito" "1 1" "$LOG_NON_JSON $LOG_UNEXPECTED"

review_log 'null' '123' '[]' '"texto"'
check "JSON que não é objeto conta como linha fora do JSON e inesperada" "4 4" "$LOG_NON_JSON $LOG_UNEXPECTED"

review_log 'WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning' 'WARNING: algo novo da JVM'
check "WARNING da JVM fora da lista é inesperado, o da lista não" "2 1" "$LOG_NON_JSON $LOG_UNEXPECTED"

review_log '{"log.level":"WARN","log.logger":"edge.Logger","message":"campo\tcom\ttab e\nquebra"}'
check "tab e quebra na mensagem JSON: viram espaço e o logger continua inteiro" sim \
    "$([ "$(cat "$T/log-groups" | sed 's/^ *[0-9]* //')" = 'WARN edge.Logger: campo com tab e quebra' ] && echo sim || echo nao)"

WARN_ALLOWED=('edge.Logger|campo com tab')
review_log '{"log.level":"WARN","log.logger":"edge.Logger","message":"campo\tcom tab"}'
check "WARN permitido casa depois de o tab virar espaço" 0 "$LOG_UNEXPECTED"
WARN_ALLOWED=()

review_log '{"log.level":"WARN","log.logger":"edge.Logger"}'
check "WARN sem mensagem não quebra a revisão e é inesperado" "0 1" "$LOG_ERRORS $LOG_UNEXPECTED"

# O segredo que atravessa o corte de 400 caracteres sai inteiro como ***, nunca pela metade.
reset_secrets
secret tokenabc123xyz segredo
pad=$(printf 'p%.0s' $(seq 392))
review_log "linha crua $pad tokenabc123xyz fim"
check "segredo na linha longa atravessando o corte de 400: nem um pedaço dele sai" 0 \
    "$(cat "$T/log-unexpected" "$T/log-groups" | grep -c 'tokenabc\|abc123\|123xyz')"

# --- O redact com um valor que é prefixo de outro -------------------------------------------------------------------------
# Esperado: o valor mais longo sai inteiro como ***. Hoje o redact troca na ordem do registro: o curto vai primeiro e deixa
# o resto do longo à mostra (vazamento parcial). Vermelho de propósito (defeito da lib, ver o relatório).
reset_secrets
secret abc segredo
secret abcdef-resto-do-longo segredo
check "redact: um valor que é prefixo de outro não deixa o resto do longo à mostra" "x *** y" \
    "$(redact 'x abcdef-resto-do-longo y')"

summary
