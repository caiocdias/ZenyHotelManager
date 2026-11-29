#!/usr/bin/env bash
# Autoteste da trava do workdir do run-gate.sh e das recusas do gate-env.sh (M7 E13), sem Docker e sem rede: copia os
# scripts para uma árvore temporária (fora do repositório), põe um docker e um curl de mentira no PATH e roda o
# run-gate.sh da cópia com um roteiro m5 de mentira. Nunca toca no Docker real. Sai com 0 só se todos os casos passam.
#
#   bash docker/gate/test/run-gate-selftest.sh
#
# Requer bash, openssl (o gate-env.sh sorteia as chaves), realpath e o coreutils (GNU). Cada caso usa um workdir novo.
set -uo pipefail
umask 077

gate_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
base=$(mktemp -d "${TMPDIR:-/tmp}/run-gate-selftest.XXXXXX")
trap 'rm -rf -- "$base"' EXIT

N=0
F=0
check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then
        printf 'OK     %s\n' "$1"
    else
        F=$((F + 1))
        printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}
exists() { if [ -e "$1" ] || [ -L "$1" ]; then echo sim; else echo nao; fi; }
has() { if [[ $1 == *"$2"* ]]; then echo sim; else echo nao; fi; }

# A árvore do projeto: os scripts reais copiados, mais o modelo do env, e o roteiro m5 trocado por um de mentira.
repo=$base/repo
mkdir -p "$repo/docker/gate" "$base/bin"
cp "$gate_dir/run-gate.sh" "$gate_dir/gate-env.sh" "$repo/docker/gate/"
cp "$gate_dir/../.env.example" "$repo/docker/.env.example"
: >"$repo/docker/compose.yaml"
: >"$repo/docker/gate/compose.gate.yaml"
cat >"$repo/docker/gate/m5-roteiro.sh" <<'STUB'
#!/usr/bin/env bash
# Roteiro de mentira: <base-url> <projeto> <env-file>. O comportamento vem de STUB_MODE.
workdir=$(dirname -- "$3")
echo "roteiro rodou" >>"$STUB_LOG"
[ -f "$3" ] && echo "env presente" >>"$STUB_LOG"
case ${STUB_MODE:-ok} in
    ok) exit 0 ;;
    fail) exit 1 ;;
    foreign-lock) printf '%s\n' 99999 >"$workdir/.gate.lock/pid"; exit 0 ;;
    term-parent) kill -TERM "$PPID"; exit 0 ;;
esac
STUB
chmod +x "$repo/docker/gate/"*.sh

# O docker e o curl de mentira: registram a chamada em DOCKER_LOG; "ps/volume/network" devolvem FAKE_LEFTOVERS (uma
# linha por item) e saem com FAKE_DOCKER_RC (padrão 0).
cat >"$base/bin/docker" <<'FAKE'
#!/usr/bin/env bash
echo "docker $*" >>"$DOCKER_LOG"
case $1 in
    ps | volume | network)
        [ "${FAKE_DOCKER_RC:-0}" -eq 0 ] || exit "$FAKE_DOCKER_RC"
        [ -z "${FAKE_LEFTOVERS:-}" ] || printf '%s\n' "$FAKE_LEFTOVERS"
        ;;
esac
exit 0
FAKE
printf '#!/usr/bin/env bash\nexit 0\n' >"$base/bin/curl"
chmod +x "$base/bin/docker" "$base/bin/curl"
export PATH="$base/bin:$PATH"
export DOCKER_LOG=$base/docker.log STUB_LOG=$base/stub.log

# run_gate <workdir> [VAR=valor...]: roda o run-gate.sh da cópia; deixa o código em RC e a saída (stdout e stderr) em OUT.
run_gate() {
    local wd=$1
    shift
    : >"$DOCKER_LOG"
    : >"$STUB_LOG"
    OUT=$(env "$@" timeout 120 bash "$repo/docker/gate/run-gate.sh" "$wd" 18999 zeny-selftest m5 2>&1)
    RC=$?
}
calls() { grep -c "$1" "$DOCKER_LOG"; }
lines() { wc -l <"$1" | tr -d ' '; }
new_wd() { mktemp -d "$base/wd.XXXXXX"; }

# --- Execução normal: sobe, roda, derruba, apaga o env e solta a trava -------------------------------------------------
wd=$(new_wd)
run_gate "$wd" STUB_MODE=ok
check "normal: sai com 0" 0 "$RC"
check "normal: o roteiro rodou com o env presente" "roteiro rodou env presente" "$(paste -sd' ' "$STUB_LOG")"
check "normal: down -v chamado uma vez" 1 "$(calls 'compose .* down -v')"
check "normal: o gate.env foi apagado" nao "$(exists "$wd/gate.env")"
check "normal: a trava foi solta" nao "$(exists "$wd/.gate.lock")"
run_gate "$wd" STUB_MODE=ok
check "normal: uma segunda execução no mesmo workdir, depois da primeira, funciona" 0 "$RC"

# --- Roteiro com falha: o código passa, e o ciclo limpa do mesmo jeito -----------------------------------------------
wd=$(new_wd)
run_gate "$wd" STUB_MODE=fail
check "roteiro falho: sai com 1" 1 "$RC"
check "roteiro falho: down -v chamado" 1 "$(calls 'compose .* down -v')"
check "roteiro falho: env apagado e trava solta" "nao nao" "$(exists "$wd/gate.env") $(exists "$wd/.gate.lock")"

# --- Sinal: o TERM no meio do roteiro derruba o projeto e solta a trava -------------------------------------------------
wd=$(new_wd)
run_gate "$wd" STUB_MODE=term-parent
check "TERM: sai com 143" 143 "$RC"
check "TERM: down -v chamado" 1 "$(calls 'compose .* down -v')"
check "TERM: env apagado e trava solta" "nao nao" "$(exists "$wd/gate.env") $(exists "$wd/.gate.lock")"

# --- Trava alheia: nada é tocado ---------------------------------------------------------------------------------------
wd=$(new_wd)
mkdir "$wd/.gate.lock"
echo 4242 >"$wd/.gate.lock/pid"
echo zeny-outro >"$wd/.gate.lock/project"
echo m6 >"$wd/.gate.lock/roteiro"
run_gate "$wd" STUB_MODE=ok
check "trava alheia: sai com 2" 2 "$RC"
check "trava alheia: a mensagem diz pid, projeto e roteiro da outra execução" sim \
    "$(has "$OUT" 'pid 4242, projeto zeny-outro, roteiro m6')"
check "trava alheia: nenhuma chamada ao docker (nem a consulta das sobras)" 0 "$(lines "$DOCKER_LOG")"
check "trava alheia: o roteiro não rodou e nenhum gate.env foi criado" "0 nao" \
    "$(lines "$STUB_LOG") $(exists "$wd/gate.env")"
check "trava alheia: a trava e o pid dela ficam intactos" 4242 "$(cat "$wd/.gate.lock/pid" 2>/dev/null)"

# A trava sem pid (a outra execução caiu entre o mkdir e a gravação) também recusa, com "?", e fica no lugar.
wd=$(new_wd)
mkdir "$wd/.gate.lock"
run_gate "$wd" STUB_MODE=ok
check "trava sem pid: sai com 2, diz pid ? e a deixa no lugar" "2 sim sim" \
    "$RC $(has "$OUT" 'pid ?') $(exists "$wd/.gate.lock")"

# Um arquivo no lugar da trava: recusa sem apagá-lo.
wd=$(new_wd)
echo x >"$wd/.gate.lock"
run_gate "$wd" STUB_MODE=ok
check "trava que é arquivo: sai com 2, sem docker, e o arquivo fica" "2 0 x" \
    "$RC $(lines "$DOCKER_LOG") $(cat "$wd/.gate.lock")"

# --- Trava própria solta no fim, mesmo quando o gate recusa depois de tomá-la ------------------------------------------
wd=$(new_wd)
run_gate "$wd" STUB_MODE=ok FAKE_LEFTOVERS=abc123
check "projeto já existente: sai com 2 e não derruba nada" "2 0" "$RC $(calls 'down')"
check "projeto já existente: a trava foi solta e nenhum env foi gerado" "nao nao" \
    "$(exists "$wd/.gate.lock") $(exists "$wd/gate.env")"

wd=$(new_wd)
run_gate "$wd" STUB_MODE=ok FAKE_DOCKER_RC=1
check "docker que não responde: sai com 2, sem roteiro e sem down" "2 0 0" "$RC $(lines "$STUB_LOG") $(calls 'down')"
check "docker que não responde: a trava foi solta" nao "$(exists "$wd/.gate.lock")"

wd=$(new_wd)
echo "ZENY_DB_PASSWORD=de-outra-execucao" >"$wd/gate.env"
run_gate "$wd" STUB_MODE=ok
check "gate.env existente: sai com 2, sem roteiro e sem down" "2 0 0" "$RC $(lines "$STUB_LOG") $(calls 'down')"
check "gate.env existente: o arquivo da outra execução fica intacto" "ZENY_DB_PASSWORD=de-outra-execucao" \
    "$(cat "$wd/gate.env")"
check "gate.env existente: a trava foi solta" nao "$(exists "$wd/.gate.lock")"

# --- release_lock com pid alheio: a trava de outro dono nunca é apagada -----------------------------------------------
wd=$(new_wd)
run_gate "$wd" STUB_MODE=foreign-lock
check "pid alheio na trava no fim: a trava continua (não é desta execução)" "sim 99999" \
    "$(exists "$wd/.gate.lock") $(cat "$wd/.gate.lock/pid" 2>/dev/null)"
check "pid alheio na trava no fim: o env próprio foi apagado e o down rodou" "nao 1" \
    "$(exists "$wd/gate.env") $(calls 'compose .* down -v')"

# --- Entradas recusadas antes de qualquer coisa ------------------------------------------------------------------------
run_gate "$repo/dentro" STUB_MODE=ok
check "workdir dentro do projeto: sai com 2, sem docker e sem criar o diretório" "2 0 nao" \
    "$RC $(lines "$DOCKER_LOG") $(exists "$repo/dentro")"

mkdir -p "$base/repogit/.git"
run_gate "$base/repogit/sub" STUB_MODE=ok
check "workdir dentro de um repositório git: sai com 2 e não cria o diretório" "2 nao" \
    "$RC $(exists "$base/repogit/sub")"

wd=$(new_wd)
timeout 60 bash "$repo/docker/gate/run-gate.sh" "$wd" 18999 zeny m5 >/dev/null 2>&1
check "projeto zeny (o do usuário): sai com 2 e não toma a trava" "2 nao" "$? $(exists "$wd/.gate.lock")"
timeout 60 bash "$repo/docker/gate/run-gate.sh" "$wd" 18999 zeny-selftest m9 >/dev/null 2>&1
check "roteiro desconhecido: sai com 2 e não toma a trava" "2 nao" "$? $(exists "$wd/.gate.lock")"
timeout 60 bash "$repo/docker/gate/run-gate.sh" "$wd" 0 zeny-selftest m5 >/dev/null 2>&1
check "porta 0: sai com 2 e não toma a trava" "2 nao" "$? $(exists "$wd/.gate.lock")"

# --- gate-env.sh sozinho ---------------------------------------------------------------------------------------------
genv=$repo/docker/gate/gate-env.sh
wd=$(new_wd)
ln -s "$base/alvo-do-link" "$wd/gate.env"
timeout 60 bash "$genv" "$wd" 8080 >/dev/null 2>&1
check "gate.env que é link solto: recusa (2) e não escreve através do link" "2 nao" "$? $(exists "$base/alvo-do-link")"

wd=$(new_wd)
OUT=$(timeout 60 bash "$genv" "$wd" 0080 2>/dev/null)
check "gate-env: imprime só o caminho do arquivo" "$wd/gate.env" "$OUT"
check "gate-env: porta 0080 vira 80 em base 10" "ZENY_HTTP_PORT=80" "$(grep -m1 '^ZENY_HTTP_PORT=' "$wd/gate.env")"
check "gate-env: modo do arquivo 600 e nenhum temporário sobra no diretório" "600 gate.env" \
    "$(stat -c %a "$wd/gate.env") $(ls -A "$wd" | paste -sd' ')"
check "gate-env: sorteia os segredos do backup (48 hex, distintos) e liga o destino simulado" "sim sim 1" \
    "$(grep -qE '^ZENY_BACKUP_CIPHER_PASS=[0-9a-f]{48}$' "$wd/gate.env" && grep -qE '^ZENY_BACKUP_S3_SECRET_KEY=[0-9a-f]{48}$' "$wd/gate.env" && grep -qE '^ZENY_BACKUP_TARGET_ROOT_PASSWORD=[0-9a-f]{48}$' "$wd/gate.env" && grep -qE '^ZENY_STORAGE_MIRROR_SECRET_KEY=[0-9a-f]{48}$' "$wd/gate.env" && echo sim || echo nao) \
$([ "$(grep -E '^ZENY_BACKUP_(CIPHER_PASS|S3_SECRET_KEY|TARGET_ROOT_PASSWORD)=|^ZENY_STORAGE_MIRROR_SECRET_KEY=' "$wd/gate.env" | cut -d= -f2 | sort -u | wc -l)" -eq 4 ] && echo sim || echo nao) \
$(grep -c '^COMPOSE_PROFILES=backup-target-local$' "$wd/gate.env")"
before=$(cksum <"$wd/gate.env")
timeout 60 bash "$genv" "$wd" 8080 >/dev/null 2>&1
check "gate-env: segunda geração no mesmo diretório recusa (2) sem trocar os segredos" "2 sim" \
    "$? $([ "$before" = "$(cksum <"$wd/gate.env")" ] && echo sim || echo nao)"
for p in 65536 abc -1 ''; do
    timeout 20 bash "$genv" "$(new_wd)" "$p" >/dev/null 2>&1
    check "gate-env: porta inválida '$p' recusa com 2" 2 "$?"
done

printf '\n%d conferências, %d falhas\n' "$N" "$F"
[ "$F" -eq 0 ]
