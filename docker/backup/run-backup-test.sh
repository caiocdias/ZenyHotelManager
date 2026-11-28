#!/usr/bin/env bash
# Ciclo completo do teste de backup do M8 (E10): env sorteado, projeto Compose isolado, readiness, roteiro e down -v, sempre.
#
#   docker/backup/run-backup-test.sh <workdir> <porta> [projeto]
#
#   <workdir>  diretório de trabalho fora do repositório (o gate-env.sh recusa um dentro do projeto ou de um repositório
#              git); recebe o gate.env (apagado no fim) e o backup-roteiro.out (a saída do roteiro, sem segredo)
#   <porta>    porta livre do proxy em 127.0.0.1, ex.: 18210; a <porta>+1 também tem de estar livre (o proxy do
#              ambiente restaurado)
#   [projeto]  o projeto Compose do teste (padrão zeny-backup-test); nunca zeny nem zeny-front (os do usuário). A
#              restauração usa o projeto <projeto>-restore, que também não pode existir
#
# No padrão do docker/gate/run-gate.sh: gera o env pelo gate-env.sh (com os segredos do backup sorteados), confere a
# composição (config -q), sobe com up -d --build (imagens com a tag :gate, nunca a :dev do usuário), espera o readiness
# da api e a base completa do serviço backup, roda o backup-roteiro.sh e, na saída (também em falha, erro ou Ctrl+C, por
# trap EXIT), faz down -v --remove-orphans do projeto restaurado e depois do de origem, apaga o env, solta a trava do
# workdir (<workdir>/.backup-test.lock, um diretório criado por mkdir: uma execução por workdir) e conta as sobras dos dois
# projetos. Recusa (saída 2) um projeto, o de origem ou o -restore, que já tenha contêiner, volume ou rede. Sai com o código do roteiro (0 sem falhas) ou 1 se o ambiente não subiu. O ciclo leva
# ~10 min nesta máquina (a build da api, a base completa, a espera do RPO de até 6 min e a restauração). Requer docker com o Compose v2,
# curl, jq, openssl e o coreutils.
set -uo pipefail
umask 077

usage() {
    echo "uso: $0 <workdir fora do repositório> <porta> [projeto]" >&2
    exit 2
}

[ "$#" -ge 2 ] && [ "$#" -le 3 ] || usage
WORKDIR=$1
PORT=$2
PROJECT=${3:-zeny-backup-test}

if ! [[ $PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || [ "$PROJECT" = zeny ] || [ "$PROJECT" = zeny-front ]; then
    echo "recusado: projeto inválido ou de outra sessão/usuário: $PROJECT" >&2
    exit 2
fi

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
ROOT=$(cd "$script_dir/../.." && pwd -P)
gate_env=$ROOT/docker/gate/gate-env.sh

RESTORE_PROJECT=$PROJECT-restore

# leftovers [projeto]: "contêineres N, volumes N, redes N" do projeto (padrão: o de origem); se o docker falhar, a
# função falha em vez de imprimir um 0.
leftovers() {
    local label="label=com.docker.compose.project=${1:-$PROJECT}" containers volumes networks
    containers=$(docker ps -aq --filter "$label") || return 1
    volumes=$(docker volume ls -q --filter "$label") || return 1
    networks=$(docker network ls -q --filter "$label") || return 1
    printf 'contêineres %s, volumes %s, redes %s' \
        "$(printf '%s' "$containers" | grep -c .)" \
        "$(printf '%s' "$volumes" | grep -c .)" \
        "$(printf '%s' "$networks" | grep -c .)"
}

# O destino do env confere antes de a trava criar qualquer coisa nele.
"$gate_env" --check-dir "$WORKDIR" "$PORT" || exit 2

LOCK=$(realpath -m -- "$WORKDIR")/.backup-test.lock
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
    # A prova, para o roteiro (que apaga volumes), de que roda sob este script.
    export ZENY_BACKUP_TEST_LOCK=$LOCK
else
    if [ -d "$LOCK" ]; then
        echo "recusado: outra execução do teste de backup usa o workdir $WORKDIR (trava $LOCK: pid $(cat -- "$LOCK/pid" 2>/dev/null || echo ?), projeto $(cat -- "$LOCK/project" 2>/dev/null || echo ?))" >&2
    else
        echo "recusado: não consegui criar a trava $LOCK" >&2
    fi
    exit 2
fi

for p in "$PROJECT" "$RESTORE_PROJECT"; do
    existing=$(leftovers "$p") || { echo "recusado: não consegui consultar o docker" >&2; exit 2; }
    if [ "$existing" != "contêineres 0, volumes 0, redes 0" ]; then
        echo "recusado: o projeto $p já existe ($existing); use outro nome ou derrube-o antes" >&2
        exit 2
    fi
done

ENV_FILE=$("$gate_env" "$WORKDIR" "$PORT") || exit 2
PORT=$(grep -m1 '^ZENY_HTTP_PORT=' "$ENV_FILE" | cut -d= -f2-)
DC=(docker compose -p "$PROJECT" --env-file "$ENV_FILE" -f "$ROOT/docker/compose.yaml" -f "$ROOT/docker/gate/compose.gate.yaml")
# O projeto restaurado (seções de restauração do roteiro): a rede e o volume de certificados do de origem entram como externos.
DC_RESTORE=(env COMPOSE_PROFILES= "ZENY_RESTORE_SOURCE_PROJECT=$PROJECT" ZENY_POSTGRES_IMAGE=zeny-postgres:gate
    docker compose -p "$RESTORE_PROJECT" --env-file "$ENV_FILE" -f "$ROOT/docker/compose.yaml"
    -f "$ROOT/docker/gate/compose.gate.yaml" -f "$ROOT/docker/backup/compose.restore.yaml"
    -f "$ROOT/docker/backup/compose.restore-local.yaml")
export BACKUP_RESTORE_PORT=$((PORT + 1))

cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    # O restaurado primeiro: ele usa a rede e o volume de certificados do de origem.
    echo "== down -v (restaurado)"
    "${DC_RESTORE[@]}" down -v --remove-orphans
    echo "down exit=$?"
    echo "== down -v"
    "${DC[@]}" down -v --remove-orphans
    echo "down exit=$?"
    rm -f -- "$ENV_FILE"
    release_lock
    local left left_restore
    if left=$(leftovers) && left_restore=$(leftovers "$RESTORE_PROJECT"); then
        echo "sobras: $left; restaurado: $left_restore"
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

echo "== readiness e base completa"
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
# O serviço backup fica saudável quando o repositório tem a base completa (healthcheck do compose).
deadline=$((SECONDS + 300))
until [ "$("${DC[@]}" ps --format '{{.Health}}' backup 2>/dev/null)" = healthy ]; do
    if [ "$SECONDS" -ge "$deadline" ]; then
        echo "backup sem ficar saudável em 300 s"
        "${DC[@]}" logs --no-color --tail 40 backup
        exit 1
    fi
    sleep 5
done
echo "backup saudável após ~$((SECONDS - started))s"
"${DC[@]}" ps -a --format 'table {{.Service}}\t{{.State}}\t{{.Status}}'

echo "== roteiro backup"
"$script_dir/backup-roteiro.sh" "$BASE" "$PROJECT" "$ENV_FILE"
rc=$?
echo "roteiro exit=$rc"
exit "$rc"
