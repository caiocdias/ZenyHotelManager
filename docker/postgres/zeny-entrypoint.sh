#!/bin/sh
# Embrulho do docker-entrypoint.sh oficial do postgres: recusa (saída 1, mensagem nomeando a variável) um
# ZENY_BACKUP_ARCHIVE_TIMEOUT fora de 1..3600 antes de iniciar o PostgreSQL, e segue com o entrypoint oficial.
set -eu

. /usr/local/share/zeny/lib-backup-env.sh
require_archive_timeout || exit 1

exec docker-entrypoint.sh "$@"
