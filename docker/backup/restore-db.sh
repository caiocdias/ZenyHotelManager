#!/bin/sh
# Restauração do banco (serviço de uso único restore-db do docker/backup/compose.restore.yaml; E10 do M8, RNF-07):
# recupera o cluster do repositório do pgBackRest no volume db-data (vazio) até o instante ZENY_RESTORE_TARGET
# (ponto no tempo, ex.: "2026-11-28 14:30:00+00") ou, sem ele, até o fim do WAL arquivado. O banco restaurado, ao subir,
# lê o WAL do repositório (restore_command) até o alvo e promove (--target-action=promote).
# A configuração do repositório (PGBACKREST_*) e a senha de cifragem vêm do ambiente, como no serviço backup.
# Recusa (saída 1) um volume que já tem um cluster: restaurar por cima de um banco vivo nunca é o pedido.
set -eu

path=${PGBACKREST_PG1_PATH:?defina PGBACKREST_PG1_PATH}
target=${ZENY_RESTORE_TARGET:-}

if [ -e "$path/PG_VERSION" ]; then
    echo "restore-db: $path já tem um cluster; use um volume db-data vazio" >&2
    exit 1
fi

# Confirmado no teste: num volume novo e vazio o pgBackRest cria o diretório do cluster e os pais dele (18/docker).
if [ -n "$target" ]; then
    echo "restore-db: restaurando até $target (ponto no tempo)"
    exec pgbackrest --stanza=zeny restore --type=time "--target=$target" --target-action=promote
fi
echo "restore-db: restaurando até o fim do WAL arquivado"
exec pgbackrest --stanza=zeny restore
