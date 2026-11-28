#!/usr/bin/env bash
# Autoteste (M8 E18) do entrypoint do Alertmanager (docker/alertmanager/alertmanager-entrypoint.sh), pela imagem
# oficial fixada, sem compose e sem rede de saída (os contêineres sobem na rede padrão do Docker e nada é enviado).
# Ataca: (a) destino completo (config válida no amtool, senha só no arquivo 600 do tmpfs, sem \n final, fora do YAML, do
# log e do ambiente do processo do Alertmanager); (b) senha com $ " ' \ : e espaço (também nas pontas) byte a byte;
# (c) cada variável do destino com aspas, barra invertida, espaço, quebra de linha, # ou {{ recusa a partida nomeando a
# variável, sem o valor; (d) sem ZENY_ALERT_EMAIL_TO: receptor sem integração e aviso no log. Sai com 0 só se tudo passa.
#
#   bash docker/alertmanager/test/alertmanager-entrypoint-selftest.sh
set -uo pipefail
umask 077

ALERTMANAGER_IMAGE=${ALERTMANAGER_IMAGE:-prom/alertmanager:v0.35.1}
am=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
ENTRYPOINT=$am/alertmanager-entrypoint.sh
[ -f "$ENTRYPOINT" ] || { echo "FALHA  não achei $ENTRYPOINT (red)"; exit 1; }
PREFIX=zeny-am-selftest-$$
N=0 F=0 SEQ=0

check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then printf 'OK     %s\n' "$1"; else
        F=$((F + 1)); printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}

cleanup() {
    local ids
    ids=$(docker ps -aq --filter "name=^${PREFIX}-" 2>/dev/null)
    [ -z "$ids" ] || docker rm -f $ids >/dev/null 2>&1
}
trap cleanup EXIT

# Uma variável por nome, vinda do ambiente do shell (docker run -e NOME): o valor nunca vai para a linha de comando.
VARS=(ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD
    ZENY_ALERT_SMTP_REQUIRE_TLS)
reset_env() {
    export ZENY_ALERT_EMAIL_TO=ops@example.com,second@example.com ZENY_ALERT_EMAIL_FROM=zeny@example.com
    export ZENY_ALERT_SMTP_HOST=smtp.example.com:587 ZENY_ALERT_SMTP_USERNAME=zeny@example.com
    export ZENY_ALERT_SMTP_PASSWORD=senha-simples ZENY_ALERT_SMTP_REQUIRE_TLS=true
}

docker_run() { # <nome> <opções extras...>: o entrypoint, com o tmpfs de senha, a partir do ambiente atual.
    local name=$1
    shift
    local env_args=() v
    for v in "${VARS[@]}"; do [ -z "${!v+x}" ] || env_args+=(-e "$v"); done
    docker run --name "${PREFIX}-$name" --entrypoint /bin/sh \
        --tmpfs /run/zeny-alert:rw,mode=700,uid=65534,gid=65534 \
        -v "$ENTRYPOINT:/zeny/alertmanager-entrypoint.sh:ro" "${env_args[@]}" "$@" \
        "$ALERTMANAGER_IMAGE" /zeny/alertmanager-entrypoint.sh
}

# start_bg <nome>: sobe em segundo plano e espera (até 40 s) o /-/ready ou o fim do contêiner; devolve ready|exited|timeout.
start_bg() {
    local name=${PREFIX}-$1 deadline=$((SECONDS + 40))
    docker_run "$1" -d >/dev/null
    while [ "$SECONDS" -lt "$deadline" ]; do
        if [ "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null)" != true ]; then echo exited; return; fi
        if docker exec "$name" wget -q -O /dev/null http://127.0.0.1:9093/-/ready 2>/dev/null; then echo ready; return; fi
        sleep 1
    done
    echo timeout
}
ex() { local n=${PREFIX}-$1; shift; docker exec "$n" "$@"; }
sha() { sha256sum | cut -d' ' -f1; }

# --- (a) destino completo --------------------------------------------------------------------------------------------
echo "== (a) destino completo"
reset_env
PASS_A='S3cr$t"x'\''y\z:w'
export ZENY_ALERT_SMTP_PASSWORD=$PASS_A
check "a: sobe e responde /-/ready" ready "$(start_bg a)"
check "a: amtool check-config da config gerada" 0 "$(ex a amtool check-config /run/zeny-alert/alertmanager.yml >/dev/null 2>&1; echo $?)"
check "a: arquivo da senha com modo 600" 600 "$(ex a stat -c %a /run/zeny-alert/smtp-password)"
check "a: o diretório da senha é tmpfs" tmpfs "$(ex a stat -f -c %T /run/zeny-alert)"
check "a: a senha nunca no volume de dados (/alertmanager)" 0 \
    "$(ex a grep -rlF -e 'S3cr$t' /alertmanager 2>/dev/null | grep -c .)"
check "a: senha sem \\n final (sha256 do arquivo = o da senha)" "$(printf '%s' "$PASS_A" | sha)" \
    "$(ex a sha256sum /run/zeny-alert/smtp-password | cut -d' ' -f1)"
check "a: senha fora do YAML gerado" 0 "$(ex a grep -cF -e 'S3cr$t' /run/zeny-alert/alertmanager.yml)"
check "a: YAML aponta o auth_password_file" 1 "$(ex a grep -c 'smtp_auth_password_file: "/run/zeny-alert/smtp-password"' /run/zeny-alert/alertmanager.yml)"
check "a: senha fora do log e da saída" 0 "$(docker logs "${PREFIX}-a" 2>&1 | grep -cF -e 'S3cr$t')"
env1=$(ex a cat /proc/1/environ | tr '\0' '\n')
check "a: PID 1 é o alertmanager" alertmanager "$(ex a cat /proc/1/comm)"
check "a: ambiente do processo sem a senha" 0 "$(grep -cF -e 'S3cr$t' <<<"$env1")"
check "a: ambiente do processo sem nenhuma ZENY_ALERT_*" 0 "$(grep -c '^ZENY_ALERT_' <<<"$env1")"
check "a: dois destinatários na config" 1 "$(ex a grep -c 'to: "ops@example.com,second@example.com"' /run/zeny-alert/alertmanager.yml)"
check "a: rota agrupa por alertname, 30s/5m/4h" 4 \
    "$(ex a grep -cE 'group_by: \[alertname\]|group_wait: 30s|group_interval: 5m|repeat_interval: 4h' /run/zeny-alert/alertmanager.yml)"
check "a: send_resolved true" 1 "$(ex a grep -c 'send_resolved: true' /run/zeny-alert/alertmanager.yml)"
check "a: assunto com [Zeny] e o alertname" 1 "$(ex a grep -c "Subject: '\[Zeny\].*GroupLabels.alertname" /run/zeny-alert/alertmanager.yml)"
check "a: instância única (sem porta de cluster)" 1 "$(ex a cat /proc/1/cmdline | tr '\0' ' ' | grep -c -e '--cluster.listen-address= ')"
check "a: external-url coerente" 1 "$(ex a cat /proc/1/cmdline | tr '\0' ' ' | grep -c -e '--web.external-url=http://alertmanager:9093 ')"
docker stop -t 10 "${PREFIX}-a" >/dev/null
check "a: parar o alertmanager sai com 0" 0 "$(docker inspect -f '{{.State.ExitCode}}' "${PREFIX}-a")"

# --- (b) senha com caracteres especiais e espaço nas pontas ------------------------------------------------------------
echo "== (b) senha com \$ \" ' \\ : e espaço (nas pontas também)"
reset_env
PASS_B=' a $b "c" '\''d'\'' \e :f  '
export ZENY_ALERT_SMTP_PASSWORD=$PASS_B
check "b: sobe" ready "$(start_bg b)"
check "b: arquivo byte a byte (sha256), espaços das pontas incluídos" "$(printf '%s' "$PASS_B" | sha)" \
    "$(ex b sha256sum /run/zeny-alert/smtp-password | cut -d' ' -f1)"
check "b: tamanho do arquivo = tamanho da senha" "${#PASS_B}" "$(ex b stat -c %s /run/zeny-alert/smtp-password)"
check "b: aviso (sem o valor) de que o Alertmanager apara os espaços das pontas" 1 \
    "$(docker logs "${PREFIX}-b" 2>&1 | grep -c 'AVISO.*ZENY_ALERT_SMTP_PASSWORD.*espaço' | sed 's/^[1-9].*/1/')"
check "b: log sem a senha" 0 "$(docker logs "${PREFIX}-b" 2>&1 | grep -cF -e '$b "c"')"
check "b: senha fora do YAML gerado" 0 "$(ex b grep -cF -e '$b "c"' /run/zeny-alert/alertmanager.yml)"
check "b: senha fora do ambiente do processo" 0 "$(ex b cat /proc/1/environ | tr '\0' '\n' | grep -cF -e '$b "c"')"
docker rm -f "${PREFIX}-b" >/dev/null

# --- (c) variáveis do destino inválidas ---------------------------------------------------------------------------------
echo "== (c) valores recusados nomeando a variável"
NL=$'\n'
bad() { # <variável> <rótulo> <valor com MARK>: a partida deve falhar, nomear a variável e não ecoar o valor.
    local var=$1 label=$2 value=$3 out rc
    reset_env
    export "$var=$value"
    SEQ=$((SEQ + 1))
    out=$(timeout 60 bash -c "$(declare -f docker_run); PREFIX=$PREFIX; ALERTMANAGER_IMAGE=$ALERTMANAGER_IMAGE; ENTRYPOINT=$ENTRYPOINT; VARS=(${VARS[*]}); docker_run c$SEQ --rm" 2>&1)
    rc=$?
    check "c: $var com $label: saída ≠ 0" sim "$([ "$rc" -ne 0 ] && [ "$rc" -ne 124 ] && echo sim || echo "não (rc=$rc)")"
    check "c: $var com $label: a mensagem nomeia a variável" 1 "$(grep -c -F -e "$var" <<<"$out" | sed 's/^[1-9].*/1/')"
    check "c: $var com $label: a mensagem não traz o valor" 0 "$(grep -c -F -e 'MARK' <<<"$out")"
}
for var in ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_HOST; do
    case $var in
        ZENY_ALERT_SMTP_HOST) pre=h; post=.example.com:587 ;;
        ZENY_ALERT_SMTP_USERNAME) pre=u; post=@example.com ;;
        *) pre=a; post=@example.com ;;
    esac
    bad "$var" "aspas duplas" "${pre}\"MARK${post}"
    bad "$var" "aspa simples" "${pre}'MARK${post}"
    bad "$var" "barra invertida" "${pre}\\MARK${post}"
    bad "$var" "espaço" "${pre} MARK${post}"
    bad "$var" "quebra de linha" "${pre}${NL}MARK${post}"
    bad "$var" "quebra de linha no fim" "${pre}MARK${post}${NL}"
    bad "$var" "#" "${pre}#MARK${post}"
    bad "$var" "{{" "${pre}{{MARK}}${post}"
done
bad ZENY_ALERT_EMAIL_TO "destinatário inválido na lista" "ok@example.com,MARK-sem-arroba"
bad ZENY_ALERT_SMTP_HOST "host sem porta" "smtp.MARK.example.com"
bad ZENY_ALERT_SMTP_HOST "porta fora do intervalo" "smtp.example.com:MARK99999"
bad ZENY_ALERT_SMTP_REQUIRE_TLS "valor que não é true/false" "talvezMARK"

# --- (d) sem destinatário -----------------------------------------------------------------------------------------------
echo "== (d) sem ZENY_ALERT_EMAIL_TO"
reset_env
unset ZENY_ALERT_EMAIL_TO ZENY_ALERT_SMTP_PASSWORD ZENY_ALERT_SMTP_USERNAME
check "d: sobe" ready "$(start_bg d)"
check "d: config válida no amtool" 0 "$(ex d amtool check-config /run/zeny-alert/alertmanager.yml >/dev/null 2>&1; echo $?)"
check "d: receptor sem integração (nenhuma email_configs)" 0 "$(ex d grep -c 'email_configs' /run/zeny-alert/alertmanager.yml)"
check "d: aviso no log nomeando a variável" 1 "$(docker logs "${PREFIX}-d" 2>&1 | grep -c 'AVISO.*ZENY_ALERT_EMAIL_TO' | sed 's/^[1-9].*/1/')"
check "d: nenhum arquivo de senha" 0 "$(ex d sh -c 'ls /run/zeny-alert | grep -c smtp-password')"
docker stop -t 10 "${PREFIX}-d" >/dev/null
check "d: saída 0" 0 "$(docker inspect -f '{{.State.ExitCode}}' "${PREFIX}-d")"

echo "----"
echo "entrypoint do alertmanager: $((N - F))/$N OK, $F falha(s)"
[ "$F" -eq 0 ]
