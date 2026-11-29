#!/usr/bin/env bash
# Autoteste da lib-roteiro.sh, sem Docker e sem rede: carrega a biblioteca com um env e uma saída temporários (fora do
# repositório) e confere, um caso por linha, os controles de segredo e a revisão do log (a forma escapada na varredura,
# o @tsv, as linhas fora do JSON e a contagem de valores distintos). Sai com 0 só se todos os casos passam.
#
#   bash docker/gate/lib-selftest.sh
#
# Roda antes de cada gate de marco que mexa na lib (ou em qualquer roteiro que dependa dela). Requer bash, jq e sed (GNU).
set -uo pipefail
umask 077

work=$(mktemp -d "${TMPDIR:-/tmp}/lib-selftest.XXXXXX")
touch "$work/gate.env"
ROTEIRO=selftest
SELFTEST_ROTEIRO_OUT=$work/selftest.out
export SELFTEST_ROTEIRO_OUT
script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=docker/gate/lib-roteiro.sh
. "$script_dir/lib-roteiro.sh" http://localhost:1 selftest-gate "$work/gate.env"
# A lib arma um trap que apaga o T; este apaga também o diretório do autoteste.
trap 'rm -rf -- "$T" "$work"' EXIT

# --- A forma escapada (D5) --------------------------------------------------------------------------------------------
# O valor tem não-ASCII, aspas e barra invertida. Os arquivos são escritos à mão (nunca pelo código sob teste): uma só
# das formas por arquivo, como o encoder do log as escreveria.
VALUE='Rua das Acácias "Sul" C:\x'
secret "$VALUE" hóspede
secret 123456 PIN
secret tokenabc123 segredo

printf 'log %s fim\n' "$VALUE" >"$work/so-cru"
printf 'log %s fim\n' 'Rua das Acácias \"Sul\" C:\\x' >"$work/so-json"
printf 'log %s fim\n' 'Rua das Ac\u00e1cias \"Sul\" C:\\x' >"$work/so-ascii-min"
printf 'log %s fim\n' 'Rua das Ac\u00E1cias \"Sul\" C:\\x' >"$work/so-ascii-mai"
printf 'log sem nada de segredo, só Rua das Acacias\n' >"$work/nenhum"
printf 'pin 1234567 e x123456 não são o PIN\n' >"$work/pin-dentro"
printf 'pin 123456 inteiro\n' >"$work/pin-inteiro"

check "escapada: forma crua acusada" hóspede "$(leaked_kinds "$work/so-cru")"
check "escapada: forma do encoder (aspas, barra e não-ASCII crus) acusada" hóspede "$(leaked_kinds "$work/so-json")"
check "escapada: \\uXXXX em minúsculas acusado" hóspede "$(leaked_kinds "$work/so-ascii-min")"
check "escapada: \\uXXXX em maiúsculas acusado" hóspede "$(leaked_kinds "$work/so-ascii-mai")"
check "escapada: arquivo sem nenhuma das formas dá nenhum" nenhum "$(leaked_kinds "$work/nenhum")"
check "PIN dentro de outro número não é acusado (palavra inteira)" nenhum "$(leaked_kinds "$work/pin-dentro")"
check "PIN como palavra inteira é acusado" PIN "$(leaked_kinds "$work/pin-inteiro")"
check "redact troca a forma escapada por ***" "log *** fim" "$(redact 'log Rua das Ac\u00e1cias \"Sul\" C:\\x fim')"
check "valores distintos contam valores, não formas (3 valores, várias formas)" 3 "$(distinct_secret_values)"
secret tokenabc123 segredo
check "valores distintos: o mesmo valor registrado duas vezes conta uma" 3 "$(distinct_secret_values)"
secret abc
secret abcdef-resto-do-longo
check "redact: segredo que é prefixo de outro não deixa o resto do longo" "x *** y" "$(redact 'x abcdef-resto-do-longo y')"
check "formas de um valor simples: só a crua (sem duplicar)" 1 \
    "$(
        n=${#SECRETS[@]}
        secret simples-sem-escape.x
        echo $((${#SECRETS[@]} - n))
    )"

# --- O @tsv e a revisão do log (D4) ----------------------------------------------------------------------------------
review_log() {
    printf '%s\n' "$@" >"$work/api.log"
    log_review "$work/api.log"
}

WARN_ALLOWED=('selftest.Logger|Falha em C:\tmp\x')
review_log '{"log.level":"WARN","log.logger":"selftest.Logger","message":"Falha em C:\\tmp\\x (id 7)"}'
check "@tsv: WARN com C:\\tmp\\x casa com a entrada escrita com uma barra" 0 "$LOG_UNEXPECTED"
check "@tsv: a mensagem chega à lista com uma barra só" true \
    "$(bool grep -qF 'WARN selftest.Logger: Falha em C:\tmp\x (id {n})' "$T/log-groups")"
check "@tsv: nenhuma barra dobrada na lista" 0 "$(grep -cF 'C:\\tmp' "$T/log-groups")"

# Um campo vazio (logger "") não desloca a mensagem para o logger: o separador não é espaço em branco.
WARN_ALLOWED=()
review_log '{"log.level":"WARN","log.logger":"","message":"mensagem do campo vazio"}'
check "campo vazio: o logger vazio não desloca a mensagem" 1 "$(grep -cF 'WARN : mensagem do campo vazio' "$T/log-groups")"
WARN_ALLOWED=('|mensagem do campo')
review_log '{"log.level":"WARN","log.logger":"","message":"mensagem do campo vazio"}'
check "campo vazio: casa com a entrada de logger vazio" 0 "$LOG_UNEXPECTED"

# Um log sintético: uma linha JSON válida, um WARNING da JVM permitido, uma exceção crua e uma linha crua com segredo.
WARN_ALLOWED=()
review_log \
    '{"log.level":"INFO","log.logger":"selftest.Logger","message":"tudo bem"}' \
    'WARNING: A restricted method in java.lang.System has been called' \
    'Exception in thread "main" java.lang.IllegalStateException: boom' \
    'linha crua com tokenabc123 dentro' \
    ''
check "fora do JSON: 3 linhas não JSON contadas (a em branco não conta)" 3 "$LOG_NON_JSON"
check "fora do JSON: o WARNING da JVM é aceito; a exceção e a linha com segredo são inesperadas" 2 "$LOG_UNEXPECTED"
check "fora do JSON: nenhum ERROR do nível JSON" 0 "$LOG_ERRORS"
check "fora do JSON: a exceção crua está na lista dos inesperados" 1 \
    "$(grep -cF 'Exception in thread' "$T/log-unexpected")"
check "fora do JSON: o WARNING aceito não está na lista dos inesperados" 0 "$(grep -cF 'WARNING:' "$T/log-unexpected")"
check "fora do JSON: o WARNING aceito está nos grupos" 1 "$(grep -cF 'WARNING: A restricted method' "$T/log-groups")"
check "fora do JSON: o segredo vai redigido na lista" 1 "$(grep -cF 'linha crua com *** dentro' "$T/log-unexpected")"
check "fora do JSON: o segredo não aparece na lista nem nos grupos" 0 \
    "$(cat "$T/log-unexpected" "$T/log-groups" | grep -cF tokenabc123)"
check "fora do JSON: a varredura acusa o segredo na linha crua" segredo "$(leaked_kinds "$work/api.log")"

review_log '{"log.level":"ERROR","log.logger":"selftest.Logger","message":"quebrou"}' 'ERROR cru fora do JSON'
check "ERROR em JSON conta em LOG_ERRORS" 1 "$LOG_ERRORS"
check "ERROR cru fora do JSON conta como inesperado (o ERROR em JSON só em LOG_ERRORS)" 1 "$LOG_UNEXPECTED"

review_log 'WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning for callers in this module'
check "fora do JSON: o aviso de acesso nativo da JVM é aceito" "1 0" "$LOG_NON_JSON $LOG_UNEXPECTED"

# --- O login nunca em subshell ----------------------------------------------------------------------------------------
# Com o login trocado por um stub que cria um marcador e o LOGIN_AT vencido: em $(...) o ensure_tokens não loga (o
# registro dos tokens com secret se perderia no subshell); no shell principal, loga.
login() { : >"$work/login-marker"; }
OPERATORS=(admin)
LOGIN_OF[admin]=admin
PASSWORD_OF[admin]=senha
LOGIN_AT=-100000
rm -f "$work/login-marker"
: "$(ensure_tokens)"
check "ensure_tokens em subshell não faz login" ausente "$([ -e "$work/login-marker" ] && echo presente || echo ausente)"
ensure_tokens
check "ensure_tokens no shell principal faz login" presente "$([ -e "$work/login-marker" ] && echo presente || echo ausente)"

# --- Pontos de variação da varredura e os segredos do backup no env ------------------------------------------------------
check "varredura: serviços e mock dos gates por padrão (os roteiros m5 e m6 não mudam)" "api migrate db proxy storage storage-init 1" \
    "${SWEEP_SERVICES[*]} $SWEEP_MOCK"
printf 'ZENY_BACKUP_CIPHER_PASS=cifra-backup-xyz\nZENY_BACKUP_S3_SECRET_KEY=chave-destino-xyz\nZENY_BACKUP_TARGET_ROOT_PASSWORD=root-destino-xyz\nZENY_STORAGE_MIRROR_SECRET_KEY=leitura-espelho-xyz\n' >"$work/gate.env"
SECRETS=()
SECRET_KINDS=()
SECRET_VALUES=()
register_env_secrets
printf 'um log com cifra-backup-xyz e chave-destino-xyz e root-destino-xyz e leitura-espelho-xyz\n' >"$work/log-backup"
check "env: os quatro segredos do backup e do espelho entram na varredura" "chave de leitura do espelho dos anexos,chave do destino do backup,senha de cifragem do backup,senha do destino do backup" \
    "$(leaked_kinds "$work/log-backup")"

summary
