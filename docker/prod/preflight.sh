#!/usr/bin/env bash
# Conferência prévia do docker/.env de produção (M8 E11): recusa configuração de teste ou incompleta antes do primeiro
# `up` na VPS. Lê o arquivo como texto (nunca com source ou eval: nada do arquivo é executado) e nunca imprime valores:
# cada problema é uma linha "ERRO <VARIÁVEL>: <motivo>" (ou "AVISO ..."), só com o nome da variável.
#
#   docker/prod/preflight.sh <arquivo-env>
#
# Saída 0: sem erros (os avisos não falham); 1: ao menos um erro; 2: erro de uso (sem argumento, arquivo inexistente).
# Recusa: papéis do banco com nomes repetidos (superusuário, dono dos schemas e aplicação); arquivo que não seja modo 600 e do usuário; variável obrigatória ausente ou vazia; ZENY_TLS_ISSUER definida e
# diferente de acme; COMPOSE_PROFILES com backup-target-local; destino do backup vazio, backup-target ou local;
# ZENY_BACKUP_S3_CA_FILE definida; segredo com valor público de desenvolvimento ou com menos de 16 caracteres;
# destino dos alertas (ZENY_ALERT_EMAIL_TO, _EMAIL_FROM, _SMTP_HOST, _SMTP_USERNAME e _SMTP_PASSWORD ausentes ou vazios;
# a senha SMTP não passa pelo mínimo de 16 caracteres, só não pode ser vazia) e ZENY_ALERT_SMTP_REQUIRE_TLS definida e
# diferente de true; ZENY_PAYMENTS_* ou ZENY_FNRH_* (nenhuma integração está homologada). Avisa: ZENY_ADMIN_PASSWORD preenchida (só serve na
# primeira implantação), ZENY_ACME_CA de staging, ZENY_BACKUP_S3_PORT 9000 com destino remoto, credencial do espelho
# ausente (cai na do pgBackRest). Requer bash e o stat do coreutils (GNU).
set -uo pipefail

[ "$#" -eq 1 ] || { echo "uso: $0 <arquivo-env>" >&2; exit 2; }
file=$1
[ -f "$file" ] && [ -r "$file" ] || { echo "arquivo não encontrado ou ilegível: $file" >&2; exit 2; }

errors=0
err() { errors=$((errors + 1)); printf 'ERRO %s\n' "$1"; }
warn() { printf 'AVISO %s\n' "$1"; }

# ---------- o arquivo: modo 600 e do usuário ----------
read -r mode owner < <(stat -c '%a %u' -- "$file")
[ "$mode" = 600 ] || err "arquivo: modo $mode, precisa ser 600 (chmod 600)"
[ "$owner" = "$(id -u)" ] || err "arquivo: não é do usuário que roda a conferência"

# ---------- leitura como texto: a última definição de cada variável vale (como no Compose) ----------
declare -A VAL=()
re='^[[:space:]]*(export[[:space:]]+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$'
while IFS= read -r line || [ -n "$line" ]; do
    line=${line%$'\r'}
    [[ $line =~ $re ]] || continue
    key=${BASH_REMATCH[2]}
    v=${BASH_REMATCH[3]}
    v=${v#"${v%%[![:space:]]*}"}
    case $v in
        \"*) v=${v#\"}; v=${v%%\"*} ;;
        \'*) v=${v#\'}; v=${v%%\'*} ;;
        *) v=${v%%[[:space:]]#*}; v=${v%"${v##*[![:space:]]}"} ;;
    esac
    VAL[$key]=$v
done <"$file"

isset() { [ "${VAL[$1]+x}" = x ]; }
val() { printf '%s' "${VAL[$1]-}"; }
filled() { isset "$1" && [ -n "${VAL[$1]}" ]; }

# Destino do backup que não é o S3 da nuvem: serviço do compose, loopback, host do Docker ou rede privada (o backup ficaria no
# mesmo host ou na mesma rede, sem proteger de nada).
local_endpoint() {
    case $1 in
        backup-target | storage | localhost | 0.0.0.0 | host.docker.internal | 127.* | ::1 | \[::1\] | 10.* | 192.168.*) return 0 ;;
        172.1[6-9].* | 172.2[0-9].* | 172.3[01].*) return 0 ;;
    esac
    return 1
}

# ---------- obrigatórias (identificadores, domínio, versão, destino) ----------
for v in ZENY_DOMAIN ZENY_ACME_EMAIL ZENY_VERSION ZENY_DB_ADMIN_USERNAME ZENY_DB_MIGRATION_USERNAME ZENY_DB_USERNAME ZENY_ENCRYPTION_ACTIVE_KEY_ID \
    ZENY_JWT_ACTIVE_KEY_ID ZENY_STORAGE_ROOT_USER ZENY_STORAGE_ACCESS_KEY ZENY_STORAGE_MIRROR_ACCESS_KEY ZENY_BACKUP_S3_REGION \
    ZENY_BACKUP_S3_BUCKET ZENY_BACKUP_S3_ACCESS_KEY ZENY_BACKUP_FILES_BUCKET; do
    filled "$v" || err "$v: ausente ou vazia"
done

# ---------- papéis do banco: superusuário, dono dos schemas e aplicação, distintos dois a dois (E14) ----------
if filled ZENY_DB_ADMIN_USERNAME && filled ZENY_DB_MIGRATION_USERNAME && filled ZENY_DB_USERNAME; then
    [ "$(val ZENY_DB_ADMIN_USERNAME)" != "$(val ZENY_DB_MIGRATION_USERNAME)" ] ||
        err "ZENY_DB_ADMIN_USERNAME: igual a ZENY_DB_MIGRATION_USERNAME (o dono dos schemas não pode ser o superusuário)"
    [ "$(val ZENY_DB_MIGRATION_USERNAME)" != "$(val ZENY_DB_USERNAME)" ] ||
        err "ZENY_DB_MIGRATION_USERNAME: igual a ZENY_DB_USERNAME (a aplicação não pode ser o dono dos schemas)"
    [ "$(val ZENY_DB_ADMIN_USERNAME)" != "$(val ZENY_DB_USERNAME)" ] ||
        err "ZENY_DB_ADMIN_USERNAME: igual a ZENY_DB_USERNAME (a aplicação não pode ser o superusuário)"
fi

# ---------- destino dos alertas (E18): o Alertmanager entrega por e-mail; a senha só não pode ser vazia ----------
for v in ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD; do
    filled "$v" || err "$v: ausente ou vazia (o destino dos alertas é obrigatório em produção)"
done
if isset ZENY_ALERT_SMTP_REQUIRE_TLS && [ "$(val ZENY_ALERT_SMTP_REQUIRE_TLS)" != true ]; then
    err "ZENY_ALERT_SMTP_REQUIRE_TLS: definida e diferente de true (só o harness de teste dos alertas dispensa o TLS)"
fi

# ---------- segredos: presentes, não públicos e com 16 caracteres ou mais ----------
check_secret() {
    local v=$1 s
    s=$(val "$v")
    case $s in
        zeny | zeny_admin | zeny_app | zeny-app-dev-only | minioadmin) err "$v: valor público de desenvolvimento"; return ;;
    esac
    [ "${#s}" -ge 16 ] || err "$v: menos de 16 caracteres"
}
for v in ZENY_DB_ADMIN_PASSWORD ZENY_DB_MIGRATION_PASSWORD ZENY_DB_PASSWORD ZENY_ENCRYPTION_KEYS ZENY_JWT_KEYS ZENY_STORAGE_ROOT_PASSWORD \
    ZENY_STORAGE_SECRET_KEY ZENY_STORAGE_MIRROR_SECRET_KEY ZENY_BACKUP_CIPHER_PASS ZENY_BACKUP_S3_SECRET_KEY; do
    if filled "$v"; then check_secret "$v"; else err "$v: ausente ou vazia"; fi
done
# a credencial própria do espelho é opcional (cai na do pgBackRest), mas inteira e forte quando existe
if filled ZENY_BACKUP_FILES_S3_ACCESS_KEY || filled ZENY_BACKUP_FILES_S3_SECRET_KEY; then
    filled ZENY_BACKUP_FILES_S3_ACCESS_KEY || err "ZENY_BACKUP_FILES_S3_ACCESS_KEY: ausente ou vazia (a SECRET_KEY está definida)"
    if filled ZENY_BACKUP_FILES_S3_SECRET_KEY; then check_secret ZENY_BACKUP_FILES_S3_SECRET_KEY
    else err "ZENY_BACKUP_FILES_S3_SECRET_KEY: ausente ou vazia (a ACCESS_KEY está definida)"; fi
else
    warn "ZENY_BACKUP_FILES_S3_*: ausentes, o espelho usa a credencial do pgBackRest (use duas credenciais separadas)"
fi

# ---------- valores de teste que não podem chegar à produção ----------
if isset ZENY_TLS_ISSUER && [ "$(val ZENY_TLS_ISSUER)" != acme ]; then
    err "ZENY_TLS_ISSUER: definida e diferente de acme (só o teste local usa internal)"
fi
if isset COMPOSE_PROFILES; then
    case ",$(val COMPOSE_PROFILES)," in
        *,backup-target-local,*) err "COMPOSE_PROFILES: contém backup-target-local (destino simulado, só desenvolvimento)" ;;
    esac
fi
case $(val ZENY_BACKUP_S3_ENDPOINT) in
    "") err "ZENY_BACKUP_S3_ENDPOINT: ausente ou vazia (o destino do backup é o S3 da nuvem)" ;;
    *) if local_endpoint "$(val ZENY_BACKUP_S3_ENDPOINT)"; then
        err "ZENY_BACKUP_S3_ENDPOINT: destino local, de teste ou de rede privada, precisa ser o S3 da nuvem"
    fi ;;
esac
isset ZENY_BACKUP_S3_CA_FILE && err "ZENY_BACKUP_S3_CA_FILE: definida (CA do destino de teste; em produção valem as CAs do sistema)"

# ---------- integrações: nenhuma está homologada ----------
for key in $(printf '%s\n' "${!VAL[@]}" | LC_ALL=C sort); do
    case $key in
        ZENY_PAYMENTS_* | ZENY_FNRH_*) err "$key: integração não homologada, não pode estar no .env de produção" ;;
    esac
done

# ---------- avisos ----------
filled ZENY_ADMIN_PASSWORD && warn "ZENY_ADMIN_PASSWORD: preenchida; só serve na primeira implantação, apague-a depois da troca da senha"
case $(val ZENY_ACME_CA) in
    *staging*) warn "ZENY_ACME_CA: aponta o staging do Let's Encrypt (certificado não confiável; só para o primeiro teste)" ;;
esac
if [ -n "$(val ZENY_BACKUP_S3_ENDPOINT)" ] && ! local_endpoint "$(val ZENY_BACKUP_S3_ENDPOINT)"; then
    if [ -z "$(val ZENY_BACKUP_S3_PORT)" ] || [ "$(val ZENY_BACKUP_S3_PORT)" = 9000 ]; then
        warn "ZENY_BACKUP_S3_PORT: ausente ou 9000 com destino remoto (o S3 da nuvem fala HTTPS na 443)"
    fi
fi

if [ "$errors" -gt 0 ]; then
    printf 'preflight: %s erro(s); corrija o arquivo e rode de novo\n' "$errors"
    exit 1
fi
echo "preflight: ok"
