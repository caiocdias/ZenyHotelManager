#!/usr/bin/env bash
# Smoke test do ambiente de produção por TLS (M8 E11): só leitura, além do login.
#
#   ZENY_SMOKE_LOGIN=... ZENY_SMOKE_PASSWORD=... docker/prod/smoke-test.sh <base-url-https>
#
#   <base-url-https>  a URL pública, ex.: https://hotel.example.com (sem porta e sem barra final)
#
# Ambiente (nunca argumentos de processo):
#   ZENY_SMOKE_LOGIN, ZENY_SMOKE_PASSWORD  as credenciais do login (obrigatórias)
#   ZENY_SMOKE_CACERT      arquivo da CA que assina o certificado (só o teste local, com a CA interna do Caddy)
#   ZENY_SMOKE_CONNECT_TO  um ou mais (separados por vírgula) host:porta:ip:porta, repassados ao --connect-to do curl:
#                          só o teste local, para o domínio de teste cair em 127.0.0.1 sem mudar o Host nem a URL
#                          (ex.: hotel.localhost:443:127.0.0.1:18443,hotel.localhost:80:127.0.0.1:18080)
#
# A verificação do certificado fica sempre ligada (nunca -k). Imprime uma linha "ok" ou "FALHA" por item, sem token nem
# senha, e sai com 0 só se tudo deu ok. Requer bash, curl e jq.
set -uo pipefail
umask 077

[ "$#" -eq 1 ] || { echo "uso: $0 <base-url-https>" >&2; exit 2; }
BASE=${1%/}
case $BASE in
    https://*) ;;
    *)
        echo "recusado: a base precisa ser https:// ($BASE)" >&2
        exit 2
        ;;
esac
[ -n "${ZENY_SMOKE_LOGIN:-}" ] && [ -n "${ZENY_SMOKE_PASSWORD:-}" ] || {
    echo "defina ZENY_SMOKE_LOGIN e ZENY_SMOKE_PASSWORD no ambiente" >&2
    exit 2
}

T=$(mktemp -d "${TMPDIR:-/tmp}/zeny-smoke.XXXXXX")
SSE_PID=
cleanup() {
    [ -z "$SSE_PID" ] || kill "$SSE_PID" 2>/dev/null
    rm -rf -- "$T"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

CURL=(curl -sS --max-time 30)
[ -z "${ZENY_SMOKE_CACERT:-}" ] || CURL+=(--cacert "$ZENY_SMOKE_CACERT")
if [ -n "${ZENY_SMOKE_CONNECT_TO:-}" ]; then
    IFS=, read -r -a connect_to <<<"$ZENY_SMOKE_CONNECT_TO"
    for c in "${connect_to[@]}"; do
        CURL+=(--connect-to "$c")
    done
fi

N=0
F=0
# item <descrição> <esperado> <obtido>
item() {
    N=$((N + 1))
    if [ "$2" = "$3" ]; then
        printf 'ok     %s\n' "$1"
    else
        F=$((F + 1))
        printf 'FALHA  %s (esperado: %s, obtido: %s)\n' "$1" "$2" "$3"
    fi
}

# status <caminho> [curl args...]: o código HTTP da requisição (000 se falhou), sem corpo.
status() {
    local path=$1
    shift
    "${CURL[@]}" -o /dev/null -w '%{http_code}' "$@" "$BASE$path" 2>/dev/null || true
}

# 1. http:// redireciona para https://
http_base=http://${BASE#https://}
redirect=$("${CURL[@]}" -o /dev/null -w '%{http_code} %{redirect_url}' "$http_base/actuator/health/readiness" 2>/dev/null || true)
code=${redirect%% *}
location=${redirect#* }
item "http:// redireciona para https://" "redireciona" \
    "$([[ $code =~ ^30[1278]$ && $location == "$BASE"/* ]] && echo redireciona || echo "$code")"

# 2. readiness UP por TLS, com o HSTS
"${CURL[@]}" -o "$T/readiness" -D "$T/readiness.h" -w '%{http_code}' "$BASE/actuator/health/readiness" >"$T/readiness.code" 2>/dev/null || true
item "readiness responde 200 por TLS" 200 "$(cat "$T/readiness.code" 2>/dev/null)"
item "readiness é {\"status\":\"UP\"}" '{"status":"UP"}' "$(jq -c . "$T/readiness" 2>/dev/null)"
hsts=$(grep -i '^strict-transport-security:' "$T/readiness.h" 2>/dev/null | tr -d '\r' | cut -d: -f2- | sed 's/^ *//')
item "cabeçalho Strict-Transport-Security: max-age=31536000" "max-age=31536000" "$hsts"

# 3. login (o corpo da requisição e o token ficam em arquivos modo 600, nunca em argumento)
jq -n '{login: env.ZENY_SMOKE_LOGIN, password: env.ZENY_SMOKE_PASSWORD,
        device: {id: "smoke-test", name: "Smoke test de produção"}}' >"$T/login.json"
login_code=$("${CURL[@]}" -o "$T/login.out" -w '%{http_code}' -H 'Content-Type: application/json' \
    --data-binary "@$T/login.json" "$BASE/api/v1/auth/login" 2>/dev/null || true)
rm -f -- "$T/login.json"
token=$(jq -r '.accessToken // empty' "$T/login.out" 2>/dev/null)
rm -f -- "$T/login.out"
item "login devolve 200 e um access token" "200 sim" "$login_code $([ -n "$token" ] && echo sim || echo nao)"

if [ -n "$token" ]; then
    printf 'Authorization: Bearer %s\n' "$token" >"$T/auth"
    unset token

    # 4. SSE pelo proxy: event: ready em até 10 s e um heartbeat em até 25 s (o servidor manda um a cada 15 s)
    "${CURL[@]}" -N --max-time 28 -H "@$T/auth" -H 'Accept: text/event-stream' "$BASE/api/v1/stream?topics=rooms" >"$T/sse" 2>/dev/null &
    SSE_PID=$!
    ready=nao
    heartbeat=nao
    started=$SECONDS
    while [ $((SECONDS - started)) -lt 25 ]; do
        if [ "$ready" = nao ] && grep -q '^event: \?ready' "$T/sse" 2>/dev/null; then
            ready=sim
            ready_at=$((SECONDS - started))
        fi
        if grep -q '^: \?heartbeat' "$T/sse" 2>/dev/null; then
            heartbeat=sim
            break
        fi
        sleep 1
    done
    kill "$SSE_PID" 2>/dev/null
    wait "$SSE_PID" 2>/dev/null
    sse_rc=$?
    SSE_PID=
    item "SSE: event: ready em até 10 s" sim "$([ "$ready" = sim ] && [ "$ready_at" -le 10 ] && echo sim || echo nao)"
    item "SSE: : heartbeat em até 25 s" sim "$heartbeat"
    if [ "$ready" != sim ] || [ "$heartbeat" != sim ]; then
        # Diagnóstico: o fim do curl (143 = encerrado por este script) e o começo do que o servidor mandou (só protocolo SSE).
        printf '       curl saiu com %s; %s bytes recebidos; começo: %s\n' "$sse_rc" "$(wc -c <"$T/sse")" \
            "$(head -c 200 "$T/sse" | tr '\r\n' '  ')"
    fi

    # encerra a sessão (best effort: o contrato tem POST /auth/logout)
    logout=$(status /api/v1/auth/logout -X POST -H "@$T/auth" -H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)")
    item "logout encerra a sessão" 204 "$logout"
else
    N=$((N + 3))
    F=$((F + 3))
    printf 'FALHA  SSE, heartbeat e logout não conferidos: sem token\n'
fi

# 5. superfície sensível fechada
for path in /swagger-ui.html /swagger-ui/index.html /v3/api-docs /actuator/prometheus /actuator/health /actuator/env /actuator/heapdump; do
    code=$(status "$path")
    item "$path não responde 200" sim "$([ "$code" != 200 ] && echo sim || echo nao)"
done

printf '\n%d conferências, %d falhas\n' "$N" "$F"
[ "$F" -eq 0 ]
