#!/usr/bin/env bash
# Autoteste adicional (M8 E18, testador) do entrypoint do Alertmanager: bordas que o autoteste principal não cobre.
# Todas as recusas devem sair com código ≠ 0 e nomear a variável, sem ecoar o valor; os valores com $(...) e `...` não podem
# ser executados nem expandidos; a senha com {{ }} só vai para o arquivo; um diretório que não é tmpfs recusa a senha.
#
#   bash docker/alertmanager/test/alertmanager-entrypoint-extra-selftest.sh
set -uo pipefail
umask 077

ALERTMANAGER_IMAGE=${ALERTMANAGER_IMAGE:-prom/alertmanager:v0.35.1}
am=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
ENTRYPOINT=$am/alertmanager-entrypoint.sh
PREFIX=zeny-am-extra-$$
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

base_env() {
    unset ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD ZENY_ALERT_SMTP_REQUIRE_TLS
    export ZENY_ALERT_EMAIL_TO=ops@example.com ZENY_ALERT_EMAIL_FROM=zeny@example.com ZENY_ALERT_SMTP_HOST=smtp.example.com:587
    export ZENY_ALERT_SMTP_USERNAME=zeny@example.com ZENY_ALERT_SMTP_PASSWORD=senha-simples
}
# run_ep <comando shell depois do entrypoint, ou vazio> [opções docker]: roda o entrypoint e devolve a saída; rc em $RC.
RC=0 OUT=
run_ep() { # <opções docker...>; usa o ambiente atual; a execução termina sozinha (recusa) ou pelo timeout de 15 s
    local env_args=() v
    for v in ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD ZENY_ALERT_SMTP_REQUIRE_TLS; do
        [ -z "${!v+x}" ] || env_args+=(-e "$v")
    done
    SEQ=$((SEQ + 1))
    OUT=$(timeout 40 docker run --rm --name "${PREFIX}-$SEQ" --entrypoint /bin/sh "${env_args[@]}" \
        -v "$ENTRYPOINT:/zeny/alertmanager-entrypoint.sh:ro" "$@" "$ALERTMANAGER_IMAGE" /zeny/alertmanager-entrypoint.sh 2>&1)
    RC=$?
}
TMPFS=(--tmpfs /run/zeny-alert:rw,mode=700,uid=65534,gid=65534)

refused() { # <rótulo> <variável a nomear>: a última execução deve ter recusado, nomeado a variável e não ecoado MARK
    local out=$3
    check "recusa: $1: saída ≠ 0 (e não timeout)" sim "$([ "$RC" -ne 0 ] && [ "$RC" -ne 124 ] && echo sim || echo "não (rc=$RC)")"
    check "recusa: $1: nomeia $2" 1 "$(grep -c -F -e "$2" <<<"$out" | sed 's/^[1-9].*/1/')"
    check "recusa: $1: sem o valor" 0 "$(grep -c -F -e MARK <<<"$out")"
}

echo "== endereços malformados"
while IFS='|' read -r label var value; do
    base_env
    export "$var=$value"
    run_ep "${TMPFS[@]}"; out=$OUT
    refused "$label" "$var" "$out"
done <<'CASES'
TO duas arrobas|ZENY_ALERT_EMAIL_TO|a@MARK@example.com
TO sem usuário|ZENY_ALERT_EMAIL_TO|@MARK.example.com
TO sem domínio|ZENY_ALERT_EMAIL_TO|MARK@
TO vírgula no fim|ZENY_ALERT_EMAIL_TO|MARK@example.com,
TO elemento vazio no meio|ZENY_ALERT_EMAIL_TO|MARK@example.com,,b@example.com
TO só vírgula|ZENY_ALERT_EMAIL_TO|,
FROM sem arroba|ZENY_ALERT_EMAIL_FROM|MARKzeny
FROM duas arrobas|ZENY_ALERT_EMAIL_FROM|a@MARK@b
HOST com duas portas|ZENY_ALERT_SMTP_HOST|smtp.MARK.com:587:1
HOST IPv6|ZENY_ALERT_SMTP_HOST|[::1MARK]:587
HOST porta zero|ZENY_ALERT_SMTP_HOST|smtp.MARK.com:0
HOST porta 65536|ZENY_ALERT_SMTP_HOST|smtp.MARK.com:65536
HOST porta com letra|ZENY_ALERT_SMTP_HOST|smtp.MARK.com:587x
HOST porta vazia|ZENY_ALERT_SMTP_HOST|smtp.MARK.com:
HOST sem nome|ZENY_ALERT_SMTP_HOST|:587MARK
HOST com sublinhado|ZENY_ALERT_SMTP_HOST|smtp_MARK.com:587
CASES
# Caracteres de controle e UTF-8 (não cabem no here-doc acima).
base_env; export ZENY_ALERT_EMAIL_TO=$'a\tMARK@example.com'; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO com tab" ZENY_ALERT_EMAIL_TO "$out"
base_env; export ZENY_ALERT_EMAIL_TO=$'a\rMARK@example.com'; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO com CR" ZENY_ALERT_EMAIL_TO "$out"
base_env; export ZENY_ALERT_EMAIL_TO='áMARK@example.com'; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO com UTF-8" ZENY_ALERT_EMAIL_TO "$out"
base_env; export ZENY_ALERT_SMTP_USERNAME=$'u\tMARK'; run_ep "${TMPFS[@]}"; out=$OUT; refused "USERNAME com tab" ZENY_ALERT_SMTP_USERNAME "$out"
base_env; export ZENY_ALERT_EMAIL_TO='ok@example.com,{{MARK}}@example.com'; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO com {{ no segundo item" ZENY_ALERT_EMAIL_TO "$out"
base_env; export ZENY_ALERT_EMAIL_TO='ok@example.com,b"MARK@example.com'; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO com aspas no segundo item" ZENY_ALERT_EMAIL_TO "$out"

echo "== combinações obrigatórias"
base_env; unset ZENY_ALERT_EMAIL_FROM; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO sem FROM" ZENY_ALERT_EMAIL_FROM "$out"
base_env; unset ZENY_ALERT_SMTP_HOST; run_ep "${TMPFS[@]}"; out=$OUT; refused "TO sem HOST" ZENY_ALERT_SMTP_HOST "$out"
base_env; unset ZENY_ALERT_SMTP_PASSWORD; run_ep "${TMPFS[@]}"; out=$OUT; refused "USERNAME sem PASSWORD" ZENY_ALERT_SMTP_PASSWORD "$out"
base_env; unset ZENY_ALERT_SMTP_USERNAME; run_ep "${TMPFS[@]}"; out=$OUT; refused "PASSWORD sem USERNAME" ZENY_ALERT_SMTP_USERNAME "$out"
check "recusa: PASSWORD sem USERNAME não ecoa a senha" 0 "$(grep -c -F -e senha-simples <<<"$out")"

echo "== a senha nunca num volume que não é tmpfs"
base_env; export ZENY_ALERT_SMTP_PASSWORD=SEGREDO-MARK-VOLUME
run_ep --user 0 -v /run/zeny-alert; out=$OUT
check "volume: recusa (≠ 0, não timeout)" sim "$([ "$RC" -ne 0 ] && [ "$RC" -ne 124 ] && echo sim || echo "não (rc=$RC)")"
check "volume: a mensagem cita tmpfs" 1 "$(grep -c -i tmpfs <<<"$out" | sed 's/^[1-9].*/1/')"
check "volume: a saída não traz a senha" 0 "$(grep -c -F -e SEGREDO-MARK-VOLUME <<<"$out")"

echo "== \$(...), crase e \${...} nos valores aceitos não são executados nem expandidos"
base_env
export ZENY_ALERT_EMAIL_TO='$(touch</tmp/PWNED)@example.com,`id`@example.com,${HOME}@example.com'
export ZENY_ALERT_SMTP_PASSWORD='{{ .Receiver }} $(touch /tmp/PWNED) `id` ${HOME} %s %d'
SEQ=$((SEQ + 1)); name=${PREFIX}-q$SEQ
docker run -d --name "$name" --entrypoint /bin/sh -e ZENY_ALERT_EMAIL_TO -e ZENY_ALERT_EMAIL_FROM -e ZENY_ALERT_SMTP_HOST \
    -e ZENY_ALERT_SMTP_USERNAME -e ZENY_ALERT_SMTP_PASSWORD "${TMPFS[@]}" -v "$ENTRYPOINT:/zeny/alertmanager-entrypoint.sh:ro" \
    "$ALERTMANAGER_IMAGE" /zeny/alertmanager-entrypoint.sh >/dev/null
sleep 4
check "expansão: o contêiner segue rodando" true "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null)"
check "expansão: o destinatário saiu literal no YAML" 1 \
    "$(docker exec "$name" grep -cF -e 'to: "$(touch</tmp/PWNED)@example.com,`id`@example.com,${HOME}@example.com"' /run/zeny-alert/alertmanager.yml)"
check "expansão: nada foi executado (/tmp/PWNED não existe)" 0 "$(docker exec "$name" sh -c 'ls /tmp/PWNED 2>/dev/null | wc -l')"
exp=$(printf '%s' "$ZENY_ALERT_SMTP_PASSWORD" | sha256sum | cut -d' ' -f1)
check "expansão: a senha com {{ }} e \$() está byte a byte no arquivo" "$exp" "$(docker exec "$name" sha256sum /run/zeny-alert/smtp-password | cut -d' ' -f1)"
check "expansão: a senha fora do YAML" 0 "$(docker exec "$name" grep -cF -e '.Receiver' /run/zeny-alert/alertmanager.yml)"
check "expansão: a senha fora do log" 0 "$(docker logs "$name" 2>&1 | grep -cF -e '.Receiver')"
check "expansão: a senha fora do ambiente do processo" 0 "$(docker exec "$name" cat /proc/1/environ | tr '\0' '\n' | grep -cF -e '.Receiver')"
docker rm -f "$name" >/dev/null 2>&1

echo "----"
echo "entrypoint do alertmanager (extra): $((N - F))/$N OK, $F falha(s)"
[ "$F" -eq 0 ]
