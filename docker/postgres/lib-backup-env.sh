#!/bin/sh
# Conferências das variáveis do backup, em sh puro; usada (com ".") pelo zeny-entrypoint.sh do db e pelo
# backup-entrypoint.sh do backup, para as duas recusarem do mesmo jeito.

# require_int_range <variável> <valor> <mínimo> <máximo> [explicação]: o valor é um inteiro decimal no intervalo; senão,
# a mensagem (em stderr) nomeia a variável e o retorno é 1. Os zeros à esquerda valem (007 = 7), nunca como octal.
require_int_range() {
    case "$2" in
        '' | *[!0-9]*)
            echo "$1 inválida ('$2'): use um inteiro de $3 a $4${5:+ ($5)}" >&2
            return 1
            ;;
    esac
    n=$(printf '%s' "$2" | sed 's/^0*//')
    n=${n:-0}
    if [ "${#n}" -gt 6 ] || [ "$n" -lt "$3" ] || [ "$n" -gt "$4" ]; then
        echo "$1 fora do intervalo ('$2'): use um inteiro de $3 a $4${5:+ ($5)}" >&2
        return 1
    fi
}

# require_archive_timeout: ZENY_BACKUP_ARCHIVE_TIMEOUT (segundos) de 1 a 3600; vazia vale o padrão do compose (300).
require_archive_timeout() {
    require_int_range ZENY_BACKUP_ARCHIVE_TIMEOUT "${ZENY_BACKUP_ARCHIVE_TIMEOUT:-300}" 1 3600 "segundos; o RPO é de no máximo 1h, RNF-07"
}
