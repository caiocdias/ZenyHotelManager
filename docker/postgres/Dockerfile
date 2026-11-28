# Imagem do PostgreSQL do Zeny (db, backup e os serviços de uso único do backup): postgres:18 oficial mais o
# pgBackRest do repositório PGDG que a imagem já traz configurado (pacote assinado; nada baixado do GitHub).
# O embrulho do docker-entrypoint.sh recusa um ZENY_BACKUP_ARCHIVE_TIMEOUT fora de 1..3600 antes de iniciar o
# PostgreSQL, para o RPO (RNF-07: ≤ 1h) nunca estourar em silêncio.
FROM postgres:18

# O ca-certificates dá ao pgBackRest as CAs do sistema (o storage S3 da nuvem tem certificado público); o openssl
# gera a CA do destino simulado (docker/backup/backup-target-certs.sh).
# A versão fica fixada: uma atualização do pgBackRest é uma decisão (o repositório e o cliente precisam combinar).
ARG PGBACKREST_VERSION=2.60.1-1.pgdg13+1
RUN apt-get update \
    && apt-get install -y --no-install-recommends "pgbackrest=${PGBACKREST_VERSION}" ca-certificates openssl \
    && rm -rf /var/lib/apt/lists/*

COPY zeny-entrypoint.sh /usr/local/bin/zeny-entrypoint.sh
COPY lib-backup-env.sh /usr/local/share/zeny/lib-backup-env.sh
RUN chmod 0755 /usr/local/bin/zeny-entrypoint.sh

ENTRYPOINT ["zeny-entrypoint.sh"]
CMD ["postgres"]
