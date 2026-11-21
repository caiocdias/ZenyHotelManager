#!/usr/bin/env bash
# Ciclo completo do gate de marco (M5 E12, M6 E12): env sorteado, compose isolado, readiness, roteiro e down -v, sempre.
#
#   docker/gate/run-gate.sh <workdir> <porta> [projeto] [roteiro]
#
#   <workdir>  diretório de trabalho fora do repositório (o gate-env.sh recusa um dentro do projeto ou de um repositório
#              git); recebe o gate.env (apagado no fim) e o <roteiro>-roteiro.out (a saída do roteiro, sem segredo)
#   <porta>    porta livre do proxy em 127.0.0.1, ex.: 18112
#   [projeto]  o projeto Compose do gate (padrão zeny-gate); nunca zeny, o do usuário
#   [roteiro]  o roteiro do marco: m5 (padrão, o docker/gate/m5-roteiro.sh) ou m6 (o docker/gate/m6-roteiro.sh)
#
# Gera o env pelo gate-env.sh, confere a composição (config -q), sobe com up -d --build, espera o readiness, roda o
# roteiro escolhido e, na saída (também em falha, erro ou Ctrl+C, por trap EXIT), faz down -v, apaga o env, solta a
# trava do workdir e conta as sobras do projeto (contêineres, volumes e redes). Uma trava atômica (<workdir>/.gate.lock,
# um diretório criado por mkdir) garante uma execução por workdir: com a trava presente, sai com 2 antes de gerar o env
# ou chamar o docker, e nunca apaga a trava de outra execução. Recusa (saída 2) um projeto que já tenha contêiner, volume ou rede:
# o roteiro precisa de um banco novo e o down -v do fim nunca apaga o que não subiu. Sai com o código do roteiro (0 sem
# falhas, 1 com falhas) ou 1 se o ambiente não subiu. Requer docker com o Compose v2, curl, jq, openssl e o coreutils.
set -uo pipefail
umask 077

usage() {
    echo "uso: $0 <workdir fora do repositório> <porta> [projeto] [m5|m6]" >&2
    exit 2
}

[ "$#" -ge 2 ] && [ "$#" -le 4 ] || usage
WORKDIR=$1
PORT=$2
PROJECT=${3:-zeny-gate}
ROTEIRO=${4:-m5}

case $ROTEIRO in
    m5 | m6) ;;
    *)
        echo "recusado: roteiro desconhecido: $ROTEIRO (use m5 ou m6)" >&2
        exit 2
        ;;
esac

if ! [[ $PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || [ "$PROJECT" = zeny ]; then
    echo "recusado: projeto inválido ou do usuário: $PROJECT" >&2
    exit 2
fi

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
ROOT=$(cd "$script_dir/../.." && pwd -P)

# leftovers: "contêineres N, volumes N, redes N" do projeto. Cada consulta roda numa variável, com o código de saída
# conferido: se o docker falhar, a função falha (saída 1) em vez de imprimir um 0 que esconderia um projeto existente.
leftovers() {
    local label="label=com.docker.compose.project=$PROJECT" containers volumes networks
    containers=$(docker ps -aq --filter "$label") || return 1
    volumes=$(docker volume ls -q --filter "$label") || return 1
    networks=$(docker network ls -q --filter "$label") || return 1
    printf 'contêineres %s, volumes %s, redes %s' \
        "$(printf '%s' "$containers" | grep -c .)" \
        "$(printf '%s' "$volumes" | grep -c .)" \
        "$(printf '%s' "$networks" | grep -c .)"
}

# O destino do env confere antes de a trava criar qualquer coisa nele (dentro do projeto ou de um repositório git, recusa).
"$script_dir/gate-env.sh" --check-dir "$WORKDIR" "$PORT" || exit 2

# A trava do workdir (D3): mkdir é atômico, então só uma execução a toma. Quem a toma a solta no fim (trap), inclusive
# em erro e Ctrl+C; quem não a toma sai sem tocar em nada (nem no env, nem na saída, nem no projeto da outra).
LOCK=$(realpath -m -- "$WORKDIR")/.gate.lock
LOCK_HELD=0
release_lock() {
    # Só apaga a trava se ela ainda for desta execução (o pid gravado nela é o deste processo).
    if [ "$LOCK_HELD" -eq 1 ] && [ "$(cat -- "$LOCK/pid" 2>/dev/null)" = "$$" ]; then
        rm -rf -- "$LOCK"
    fi
    LOCK_HELD=0
}
mkdir -p -- "$WORKDIR"
if mkdir -- "$LOCK" 2>/dev/null; then
    LOCK_HELD=1
    trap release_lock EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    printf '%s\n' "$$" >"$LOCK/pid"
    printf '%s\n' "$PROJECT" >"$LOCK/project"
    printf '%s\n' "$ROTEIRO" >"$LOCK/roteiro"
else
    if [ -d "$LOCK" ]; then
        lock_pid=$(cat -- "$LOCK/pid" 2>/dev/null || echo ?)
        lock_project=$(cat -- "$LOCK/project" 2>/dev/null || echo ?)
        lock_roteiro=$(cat -- "$LOCK/roteiro" 2>/dev/null || echo ?)
        echo "recusado: outra execução do gate usa o workdir $WORKDIR (trava $LOCK: pid $lock_pid, projeto $lock_project, roteiro $lock_roteiro)" >&2
        echo "se ela caiu sem limpar, confira que o processo morreu e derrube o projeto dela, na raiz do repositório:" >&2
        printf '  ps -p %q\n' "$lock_pid" >&2
        printf '  docker compose -p %q --env-file %q -f docker/compose.yaml -f docker/gate/compose.gate.yaml down -v\n' \
            "$lock_project" "$(realpath -m -- "$WORKDIR")/gate.env" >&2
        echo "depois apague o gate.env do workdir e a trava:" >&2
        printf '  rm -r -- %q %q\n' "$LOCK" "$(realpath -m -- "$WORKDIR")/gate.env" >&2
    else
        echo "recusado: não consegui criar a trava $LOCK" >&2
    fi
    exit 2
fi

# Antes de gerar o env e de armar o trap: um projeto já existente fica intocado, e um docker que não responde recusa.
existing=$(leftovers) || { echo "recusado: não consegui consultar o docker" >&2; exit 2; }
if [ "$existing" != "contêineres 0, volumes 0, redes 0" ]; then
    echo "recusado: o projeto $PROJECT já existe ($existing); use outro nome ou derrube-o antes" >&2
    exit 2
fi

ENV_FILE=$("$script_dir/gate-env.sh" "$WORKDIR" "$PORT") || exit 2
# A porta como o gate-env.sh a gravou (em base 10).
PORT=$(grep -m1 '^ZENY_HTTP_PORT=' "$ENV_FILE" | cut -d= -f2-)
DC=(docker compose -p "$PROJECT" --env-file "$ENV_FILE" -f "$ROOT/docker/compose.yaml" -f "$ROOT/docker/gate/compose.gate.yaml")

cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    echo "== down -v"
    "${DC[@]}" down -v --remove-orphans
    echo "down exit=$?"
    rm -f -- "$ENV_FILE"
    release_lock
    local left
    if left=$(leftovers); then
        echo "sobras: $left"
    else
        echo "sobras: não consegui consultar o docker (confira o projeto $PROJECT à mão)"
        rc=2
    fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "== config -q"
"${DC[@]}" config -q || exit 1
echo "config ok"

echo "== up -d --build"
"${DC[@]}" up -d --build || exit 1

echo "== readiness"
BASE=http://localhost:$PORT
started=$SECONDS
deadline=$((SECONDS + 300))
until curl -fs -o /dev/null --max-time 5 "$BASE/actuator/health/readiness"; do
    if [ "$SECONDS" -ge "$deadline" ]; then
        echo "readiness sem 200 em 300 s"
        "${DC[@]}" ps --format 'table {{.Service}}\t{{.State}}\t{{.Status}}'
        exit 1
    fi
    sleep 5
done
echo "readiness HTTP 200 após ~$((SECONDS - started))s"
"${DC[@]}" ps -a --format 'table {{.Service}}\t{{.State}}\t{{.Status}}'

echo "== roteiro $ROTEIRO"
# A saída fica em <workdir>/<roteiro>-roteiro.out (o roteiro a grava ao lado do env).
"$script_dir/$ROTEIRO-roteiro.sh" "$BASE" "$PROJECT" "$ENV_FILE"
rc=$?
echo "roteiro exit=$rc"

echo "== logs da api: níveis"
# Os logs do profile prod são JSON (ECS): conta o log.level de cada linha (o WARN do PDFBox é esperado, D-E11-4).
"${DC[@]}" logs --no-color --no-log-prefix api 2>/dev/null |
    jq -Rr 'fromjson? // {} | (.log.level? // ."log.level"? // "não-JSON")' | sort | uniq -c

exit "$rc"
