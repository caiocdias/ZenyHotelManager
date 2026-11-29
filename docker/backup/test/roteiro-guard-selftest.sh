#!/usr/bin/env bash
# Autoteste da guarda do backup-roteiro.sh (sem Docker): bash docker/backup/test/roteiro-guard-selftest.sh
set -uo pipefail
d=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
. "$d/roteiro-guard.sh"
N=0
F=0
check() { N=$((N + 1)); if [ "$2" = "$3" ]; then echo "OK     $1"; else F=$((F + 1)); echo "FALHA  $1 (esperado $2, obtido $3)"; fi; }
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
mkdir "$t/lock"
echo zeny-bkt >"$t/lock/project"
empty_yes() { return 0; }
empty_no() { return 1; }
g() { destructive_guard "$@" 2>/dev/null; echo $?; }
check "projeto de teste com trava e sem -restore passa" 0 "$(g zeny-bkt "$t/lock" empty_yes)"
check "recusa zeny" 1 "$(g zeny "$t/lock" empty_yes)"
check "recusa zeny-front" 1 "$(g zeny-front "$t/lock" empty_yes)"
check "recusa sem trava" 1 "$(g zeny-bkt '' empty_yes)"
check "recusa trava inexistente" 1 "$(g zeny-bkt "$t/nada" empty_yes)"
check "recusa trava de outro projeto" 1 "$(g outro "$t/lock" empty_yes)"
check "recusa -restore já existente" 1 "$(g zeny-bkt "$t/lock" empty_no)"
printf '\n%d conferências, %d falhas\n' "$N" "$F"
[ "$F" -eq 0 ]
