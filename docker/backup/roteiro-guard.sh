#!/bin/sh
# Guarda do backup-roteiro.sh (E10 do M8): o roteiro apaga volumes e derruba serviços do projeto que testa, então só roda
# sob o run-backup-test.sh. Carregada por `.` (não roda sozinha).
#
#   destructive_guard <projeto> <trava> <comando que sai 0 se um projeto não existe>
#
# Sai 1, dizendo o motivo, se o projeto é zeny ou zeny-front (os do usuário), se a trava do run-backup-test.sh
# (<workdir>/.backup-test.lock, com o projeto gravado nela) não existe ou é de outro projeto, ou se o <projeto>-restore já existe.

destructive_guard() {
    _p=$1
    _lock=$2
    _empty=$3
    case "$_p" in
        zeny | zeny-front)
            echo "recusado: o roteiro de backup apaga volumes e nunca roda no projeto $_p" >&2
            return 1
            ;;
    esac
    if [ -z "$_lock" ] || [ ! -d "$_lock" ] || [ "$(cat "$_lock/project" 2>/dev/null)" != "$_p" ]; then
        echo "recusado: o roteiro de backup só roda sob docker/backup/run-backup-test.sh (trava ausente ou de outro projeto)" >&2
        return 1
    fi
    if ! $_empty "$_p-restore"; then
        echo "recusado: o projeto $_p-restore já existe; derrube-o antes" >&2
        return 1
    fi
    return 0
}
