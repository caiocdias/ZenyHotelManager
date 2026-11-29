#!/bin/sh
# Cria o dono dos schemas no PostgreSQL, sem superusuário (M8 E14; ARCHITECTURE §11).
#
# Três papéis, todos distintos: o POSTGRES_USER da imagem é o superusuário, que só prepara o banco (estes scripts); o
# dono dos schemas, criado aqui (ZENY_DB_MIGRATION_USERNAME e ZENY_DB_MIGRATION_PASSWORD), roda as migrações no
# container de migração; a aplicação conecta com o papel do 10-create-app-role.sh (ZENY_DB_USERNAME), só com DML.
#
# O dono não é superusuário nem dono do banco: tem CONNECT, CREATE (os schemas dos módulos) e TEMPORARY no banco e
# CREATE no schema public, onde ficam as extensões confiáveis das migrações (pg_trgm e btree_gist).
#
# Sem as duas variáveis, não faz nada: o dono dos schemas fica sendo o POSTGRES_USER (Testcontainers e o banco de
# desenvolvimento antigo). A imagem postgres roda os scripts de /docker-entrypoint-initdb.d/ só na primeira
# inicialização, com o volume de dados vazio; num banco que já existe, veja o README.md. A senha vem do ambiente e
# nunca é gravada no repositório nem no log.
set -eu

owner="${ZENY_DB_MIGRATION_USERNAME:-}"
owner_password="${ZENY_DB_MIGRATION_PASSWORD:-}"

if [ -z "$owner" ] && [ -z "$owner_password" ]; then
    echo "ZENY_DB_MIGRATION_USERNAME e ZENY_DB_MIGRATION_PASSWORD ausentes: o dono dos schemas é o POSTGRES_USER"
else
    if [ -z "$owner" ] || [ -z "$owner_password" ]; then
        echo "defina ZENY_DB_MIGRATION_USERNAME e ZENY_DB_MIGRATION_PASSWORD juntas (dono dos schemas), ou nenhuma das duas" >&2
        exit 1
    fi
    if [ "$owner" = "$POSTGRES_USER" ]; then
        echo "ZENY_DB_MIGRATION_USERNAME não pode ser o POSTGRES_USER (superusuário): use um papel próprio para o dono dos schemas" >&2
        exit 1
    fi

    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
        --set owner="$owner" \
        --set owner_password="$owner_password" \
        --set db_name="$POSTGRES_DB" <<'SQL'
-- Só login: nada de superusuário, criação de papéis ou bancos, replicação nem RLS ignorada.
CREATE ROLE :"owner" LOGIN PASSWORD :'owner_password'
    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
-- Cria os schemas dos módulos (o Flyway os cria antes de migrar) e usa tabelas temporárias; o 10-create-app-role.sh
-- tira TEMPORARY de PUBLIC, e este GRANT explícito continua valendo.
GRANT CONNECT, CREATE, TEMPORARY ON DATABASE :"db_name" TO :"owner";
-- As extensões confiáveis (CREATE EXTENSION … WITH SCHEMA public) pedem CREATE no schema de destino.
GRANT CREATE ON SCHEMA public TO :"owner";
SQL

    echo "Dono dos schemas criado: $owner"
fi
