#!/usr/bin/env bash
# Autoteste (M8 E11) do docker/prod/preflight.sh, sem Docker e sem rede: parte do docker/.env.prod.example com os segredos
# sorteados num diretório temporário (modo 700, fora do repositório), estraga uma coisa por vez e confere a saída e o
# código de saída de cada recusa. Confere também que nenhum valor sai na saída e que o arquivo nunca é executado (source).
# Cobre tudo menos o "arquivo de outro usuário" (exigiria chown, ou seja, root). Sai com 0 só se tudo passa.
#
#   bash docker/prod/test/preflight-selftest.sh
set -uo pipefail
umask 077

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
prod=$(cd "$here/.." && pwd -P)
dk=$(cd "$prod/.." && pwd -P)
pre=$prod/preflight.sh
example=$dk/.env.prod.example
base=$(mktemp -d "${TMPDIR:-/tmp}/preflight-selftest.XXXXXX")
trap 'rm -rf -- "$base"' EXIT
N=0 F=0
check() {
    N=$((N + 1))
    if [ "$2" == "$3" ]; then printf 'OK     %s\n' "$1"; else
        F=$((F + 1)); printf 'FALHA  %s\n       esperado: %s\n       obtido:   %s\n' "$1" "$2" "$3"
    fi
}
has() { if [[ $1 == *"$2"* ]]; then echo sim; else echo nao; fi; }

# O script e o modelo existem (o autoteste nasce vermelho sem eles).
[ -f "$pre" ] || { echo "FALHA  não achei $pre"; exit 1; }
[ -f "$example" ] || { echo "FALHA  não achei $example"; exit 1; }

hex() { LC_ALL=C tr -dc 'a-f0-9' </dev/urandom | head -c "${1:-32}"; }
SECRETS=(ZENY_DB_ADMIN_PASSWORD ZENY_DB_MIGRATION_PASSWORD ZENY_DB_PASSWORD ZENY_ENCRYPTION_KEYS ZENY_JWT_KEYS ZENY_STORAGE_ROOT_PASSWORD
    ZENY_STORAGE_SECRET_KEY ZENY_STORAGE_MIRROR_SECRET_KEY ZENY_BACKUP_CIPHER_PASS ZENY_BACKUP_S3_SECRET_KEY
    ZENY_BACKUP_FILES_S3_SECRET_KEY)
ALLVALUES=()
# destino dos alertas (E18): a senha SMTP só não pode ser vazia (a de app do Gmail tem 16 letras, outras têm menos)
ALERT_REQ=(ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD)

# setvar <arquivo> <VAR> <valor>: troca a linha da variável (ou acrescenta); delvar <arquivo> <VAR>: tira a linha.
setvar() {
    delvar "$1" "$2"
    printf '%s=%s\n' "$2" "$3" >>"$1"
}
delvar() { grep -v "^$2=" "$1" >"$1.tmp" || true; cat "$1.tmp" >"$1"; rm -f "$1.tmp"; }

good=$base/good.env
cp "$example" "$good"
for v in "${SECRETS[@]}"; do
    val=$(hex 40); ALLVALUES+=("$val"); setvar "$good" "$v" "$val"
done
setvar "$good" ZENY_DOMAIN hotel.example.com
setvar "$good" ZENY_ACME_EMAIL ops@example.com
setvar "$good" ZENY_VERSION 2026.12.03-1
setvar "$good" ZENY_BACKUP_S3_ENDPOINT s3.example.com
setvar "$good" ZENY_BACKUP_S3_REGION us-east-1
setvar "$good" ZENY_BACKUP_S3_BUCKET zeny-hotel-backup
setvar "$good" ZENY_BACKUP_S3_ACCESS_KEY AKIAEXEMPLO0001
setvar "$good" ZENY_BACKUP_FILES_BUCKET zeny-hotel-files-mirror
setvar "$good" ZENY_BACKUP_FILES_S3_ACCESS_KEY AKIAEXEMPLO0002
setvar "$good" ZENY_ALERT_EMAIL_TO ops@example.com,dono@example.com
setvar "$good" ZENY_ALERT_EMAIL_FROM alertas@example.com
setvar "$good" ZENY_ALERT_SMTP_HOST smtp.example.com:587
setvar "$good" ZENY_ALERT_SMTP_USERNAME alertas@example.com
alertpw=$(hex 8); ALLVALUES+=("$alertpw"); setvar "$good" ZENY_ALERT_SMTP_PASSWORD "'$alertpw'"
chmod 600 "$good"

# case_env <nome>: copia o env bom (modo 600) para $base/<nome>.env e imprime o caminho.
case_env() { cp "$good" "$base/$1.env"; chmod 600 "$base/$1.env"; echo "$base/$1.env"; }
run() { out=$(timeout 30 bash "$pre" "$@" 2>&1); rc=$?; }
# refuses <rótulo> <arquivo> <VAR>: sai 1 e a saída nomeia a variável.
refuses() {
    run "$2"
    check "$1" "1:sim" "$rc:$(has "$out" "$3")"
    for s in "${ALLVALUES[@]}"; do [ "$(has "$out" "$s")" == nao ] || check "$1: a saída não traz valor secreto" nao sim; done
}

# ---------- caso limpo ----------
run "$good"
check "caso limpo passa" 0 "$rc"
check "caso limpo: nenhum ERRO" nao "$(has "$out" ERRO)"
for s in "${ALLVALUES[@]}"; do [ "$(has "$out" "$s")" == nao ] || check "caso limpo: valor secreto na saída" nao sim; done
check "caso limpo: nenhum valor de domínio/e-mail na saída" nao "$(has "$out" ops@example.com)"

# o modelo, com os segredos e o destino preenchidos pelo autoteste (e nada mais), também passa
tpl=$(case_env tpl); cp "$example" "$tpl"
for v in "${SECRETS[@]}"; do setvar "$tpl" "$v" "$(hex 40)"; done
for kv in ZENY_DOMAIN=hotel.example.com ZENY_ACME_EMAIL=ops@example.com ZENY_VERSION=2026.12.03-1 ZENY_BACKUP_S3_ENDPOINT=s3.example.com \
    ZENY_BACKUP_S3_REGION=us-east-1 ZENY_BACKUP_S3_BUCKET=b1 ZENY_BACKUP_S3_ACCESS_KEY=AKIAEXEMPLO0001 ZENY_BACKUP_FILES_BUCKET=b2 \
    ZENY_BACKUP_FILES_S3_ACCESS_KEY=AKIAEXEMPLO0002 ZENY_ALERT_EMAIL_TO=ops@example.com ZENY_ALERT_EMAIL_FROM=a@example.com \
    ZENY_ALERT_SMTP_HOST=smtp.example.com:587 ZENY_ALERT_SMTP_USERNAME=a@example.com ZENY_ALERT_SMTP_PASSWORD=curta; do setvar "$tpl" "${kv%%=*}" "${kv#*=}"; done
chmod 600 "$tpl"
run "$tpl"
check "o modelo preenchido passa" 0 "$rc"

# o modelo cru (segredos vazios) falha nomeando cada segredo
raw=$base/raw.env; cp "$example" "$raw"; chmod 600 "$raw"
run "$raw"
check "o modelo cru falha" 1 "$rc"
for v in "${SECRETS[@]}" "${ALERT_REQ[@]}" ZENY_DOMAIN ZENY_ACME_EMAIL ZENY_VERSION ZENY_BACKUP_S3_ENDPOINT; do
    [ "$v" == ZENY_BACKUP_FILES_S3_SECRET_KEY ] && continue   # opcional (cai na credencial do pgBackRest)
    check "o modelo cru nomeia $v" sim "$(has "$out" "$v")"
done

# ---------- uso ----------
run; check "sem argumento: saída 2" 2 "$rc"
run "$good" extra; check "dois argumentos: saída 2" 2 "$rc"
run "$base/nao-existe.env"; check "arquivo inexistente: saída 2" 2 "$rc"
run "$base"; check "diretório no lugar do arquivo: saída 2" 2 "$rc"

# ---------- modo do arquivo ----------
f=$(case_env modo); chmod 644 "$f"; refuses "modo 644 recusado" "$f" modo
f=$(case_env modo2); chmod 640 "$f"; refuses "modo 640 recusado" "$f" modo
f=$(case_env modo3); chmod 700 "$f"; refuses "modo 700 recusado" "$f" modo

# ---------- obrigatórias ----------
REQ=(ZENY_DOMAIN ZENY_ACME_EMAIL ZENY_VERSION ZENY_DB_ADMIN_USERNAME ZENY_DB_MIGRATION_USERNAME ZENY_DB_USERNAME ZENY_ENCRYPTION_ACTIVE_KEY_ID
    ZENY_JWT_ACTIVE_KEY_ID ZENY_STORAGE_ROOT_USER ZENY_STORAGE_ACCESS_KEY ZENY_STORAGE_MIRROR_ACCESS_KEY ZENY_BACKUP_S3_ENDPOINT
    ZENY_BACKUP_S3_REGION ZENY_BACKUP_S3_BUCKET ZENY_BACKUP_S3_ACCESS_KEY ZENY_BACKUP_FILES_BUCKET
    ZENY_DB_ADMIN_PASSWORD ZENY_DB_MIGRATION_PASSWORD ZENY_DB_PASSWORD ZENY_ENCRYPTION_KEYS ZENY_JWT_KEYS ZENY_STORAGE_ROOT_PASSWORD ZENY_STORAGE_SECRET_KEY
    ZENY_STORAGE_MIRROR_SECRET_KEY ZENY_BACKUP_CIPHER_PASS ZENY_BACKUP_S3_SECRET_KEY)
for v in "${REQ[@]}"; do
    f=$(case_env "falta-$v"); delvar "$f" "$v"; refuses "ausente: $v" "$f" "$v"
    f=$(case_env "vazia-$v"); setvar "$f" "$v" ""; refuses "vazia: $v" "$f" "$v"
done

# ---------- papéis do banco distintos dois a dois (E14) ----------
f=$(case_env papel-admin-dono); setvar "$f" ZENY_DB_ADMIN_USERNAME dono_x; setvar "$f" ZENY_DB_MIGRATION_USERNAME dono_x
refuses "ZENY_DB_ADMIN_USERNAME igual a ZENY_DB_MIGRATION_USERNAME recusado" "$f" ZENY_DB_ADMIN_USERNAME
f=$(case_env papel-dono-app); setvar "$f" ZENY_DB_MIGRATION_USERNAME app_x; setvar "$f" ZENY_DB_USERNAME app_x
refuses "ZENY_DB_MIGRATION_USERNAME igual a ZENY_DB_USERNAME recusado" "$f" ZENY_DB_MIGRATION_USERNAME
f=$(case_env papel-admin-app); setvar "$f" ZENY_DB_ADMIN_USERNAME app_x; setvar "$f" ZENY_DB_USERNAME app_x
refuses "ZENY_DB_ADMIN_USERNAME igual a ZENY_DB_USERNAME recusado" "$f" ZENY_DB_ADMIN_USERNAME

# ---------- destino dos alertas (E18) ----------
for v in "${ALERT_REQ[@]}"; do
    f=$(case_env "falta-$v"); delvar "$f" "$v"; refuses "ausente: $v" "$f" "$v"
    f=$(case_env "vazia-$v"); setvar "$f" "$v" ""; refuses "vazia: $v" "$f" "$v"
done
f=$(case_env alertpw-curta); setvar "$f" ZENY_ALERT_SMTP_PASSWORD "'abc123'"; run "$f"
check "ZENY_ALERT_SMTP_PASSWORD curta (sem o mínimo de 16) passa" 0 "$rc"
f=$(case_env alertpw-vazia-aspas); setvar "$f" ZENY_ALERT_SMTP_PASSWORD "''"; refuses "ZENY_ALERT_SMTP_PASSWORD só aspas (vazia) recusada" "$f" ZENY_ALERT_SMTP_PASSWORD
f=$(case_env tls-false); setvar "$f" ZENY_ALERT_SMTP_REQUIRE_TLS false; refuses "ZENY_ALERT_SMTP_REQUIRE_TLS=false recusado" "$f" ZENY_ALERT_SMTP_REQUIRE_TLS
f=$(case_env tls-vazia); setvar "$f" ZENY_ALERT_SMTP_REQUIRE_TLS ""; refuses "ZENY_ALERT_SMTP_REQUIRE_TLS vazia (definida) recusada" "$f" ZENY_ALERT_SMTP_REQUIRE_TLS
f=$(case_env tls-true); setvar "$f" ZENY_ALERT_SMTP_REQUIRE_TLS true; run "$f"; check "ZENY_ALERT_SMTP_REQUIRE_TLS=true passa" 0 "$rc"
f=$(case_env tls-ausente); delvar "$f" ZENY_ALERT_SMTP_REQUIRE_TLS; run "$f"; check "ZENY_ALERT_SMTP_REQUIRE_TLS ausente (vale true) passa" 0 "$rc"

# ---------- ZENY_TLS_ISSUER ----------
f=$(case_env tls1); setvar "$f" ZENY_TLS_ISSUER internal; refuses "ZENY_TLS_ISSUER=internal recusado" "$f" ZENY_TLS_ISSUER
f=$(case_env tls2); setvar "$f" ZENY_TLS_ISSUER ""; refuses "ZENY_TLS_ISSUER vazia (definida) recusada" "$f" ZENY_TLS_ISSUER
f=$(case_env tls3); delvar "$f" ZENY_TLS_ISSUER; run "$f"; check "ZENY_TLS_ISSUER ausente vale acme" 0 "$rc"
f=$(case_env tls4); setvar "$f" ZENY_TLS_ISSUER acme; run "$f"; check "ZENY_TLS_ISSUER=acme passa" 0 "$rc"
f=$(case_env tls5); setvar "$f" ZENY_TLS_ISSUER '"internal"'; refuses "ZENY_TLS_ISSUER entre aspas também é lido" "$f" ZENY_TLS_ISSUER

# ---------- COMPOSE_PROFILES ----------
f=$(case_env prof1); setvar "$f" COMPOSE_PROFILES backup-target-local; refuses "COMPOSE_PROFILES=backup-target-local recusado" "$f" COMPOSE_PROFILES
f=$(case_env prof2); setvar "$f" COMPOSE_PROFILES "outro,backup-target-local"; refuses "COMPOSE_PROFILES com o perfil na lista recusado" "$f" COMPOSE_PROFILES
f=$(case_env prof3); setvar "$f" COMPOSE_PROFILES "outro"; run "$f"; check "COMPOSE_PROFILES sem o perfil de teste passa" 0 "$rc"

# ---------- destino do backup ----------
for ep in backup-target localhost storage 0.0.0.0 host.docker.internal 10.0.0.5 172.16.0.1 172.31.255.254 192.168.1.10 127.0.0.1; do
    f=$(case_env "ep-$ep"); setvar "$f" ZENY_BACKUP_S3_ENDPOINT "$ep"; refuses "ZENY_BACKUP_S3_ENDPOINT=$ep recusado" "$f" ZENY_BACKUP_S3_ENDPOINT
done
for ep in 172.15.0.1 172.32.0.1 11.0.0.1 192.169.1.1 s3.example.com; do
    f=$(case_env "epok-$ep"); setvar "$f" ZENY_BACKUP_S3_ENDPOINT "$ep"; run "$f"; check "ZENY_BACKUP_S3_ENDPOINT=$ep (não é privado) passa" 0 "$rc"
done
f=$(case_env ca); setvar "$f" ZENY_BACKUP_S3_CA_FILE /zeny/certs/ca.crt; refuses "ZENY_BACKUP_S3_CA_FILE definida recusada" "$f" ZENY_BACKUP_S3_CA_FILE
f=$(case_env ca2); setvar "$f" ZENY_BACKUP_S3_CA_FILE ""; refuses "ZENY_BACKUP_S3_CA_FILE definida e vazia recusada" "$f" ZENY_BACKUP_S3_CA_FILE

# ---------- segredos de desenvolvimento e curtos ----------
for v in "${SECRETS[@]}"; do
    for dev in zeny zeny_admin zeny_app zeny-app-dev-only minioadmin; do
        f=$(case_env "dev-$v-$dev"); setvar "$f" "$v" "$dev"; refuses "$v=$dev (valor público) recusado" "$f" "$v"
    done
    f=$(case_env "curto-$v"); setvar "$f" "$v" "$(hex 15)"; refuses "$v com 15 caracteres recusado" "$f" "$v"
    f=$(case_env "ok16-$v"); setvar "$f" "$v" "$(hex 16)"; run "$f"; check "$v com 16 caracteres passa" 0 "$rc"
done
# o valor de dev entre aspas também é reconhecido
f=$(case_env aspas); setvar "$f" ZENY_DB_PASSWORD '"zeny_app"'; refuses "valor de dev entre aspas recusado" "$f" ZENY_DB_PASSWORD
# a credencial própria do espelho é opcional, mas, se existe, é um segredo (e a saída avisa a ausência)
f=$(case_env filesopt); delvar "$f" ZENY_BACKUP_FILES_S3_ACCESS_KEY; delvar "$f" ZENY_BACKUP_FILES_S3_SECRET_KEY
run "$f"; check "sem credencial própria do espelho passa, com aviso" "0:sim" "$rc:$(has "$out" "AVISO ZENY_BACKUP_FILES_S3_")"

# ---------- integrações ----------
for v in ZENY_PAYMENTS_ALLOW_FAKE_PROVIDER ZENY_PAYMENTS_PIX_PROVIDER ZENY_FNRH_URL ZENY_FNRH_TOKEN_URL; do
    f=$(case_env "int-$v"); setvar "$f" "$v" x; refuses "$v presente recusada" "$f" "$v"
    f=$(case_env "int2-$v"); setvar "$f" "$v" ""; refuses "$v presente e vazia recusada" "$f" "$v"
done

# ---------- avisos (não falham) ----------
f=$(case_env adm); setvar "$f" ZENY_ADMIN_PASSWORD "$(hex 20)"; run "$f"
check "ZENY_ADMIN_PASSWORD preenchida: passa com aviso" "0:sim" "$rc:$(has "$out" "AVISO ZENY_ADMIN_PASSWORD")"
run "$good"; check "sem a senha do admin: nenhum aviso dela" nao "$(has "$out" "AVISO ZENY_ADMIN_PASSWORD")"
f=$(case_env stg); setvar "$f" ZENY_ACME_CA https://acme-staging-v02.api.letsencrypt.org/directory; run "$f"
check "ZENY_ACME_CA de staging: passa com aviso" "0:sim" "$rc:$(has "$out" "AVISO ZENY_ACME_CA")"
f=$(case_env prt); setvar "$f" ZENY_BACKUP_S3_PORT 9000; run "$f"
check "ZENY_BACKUP_S3_PORT=9000 com endpoint remoto: passa com aviso" "0:sim" "$rc:$(has "$out" "AVISO ZENY_BACKUP_S3_PORT")"
run "$good"; check "porta 443: nenhum aviso de porta" nao "$(has "$out" "AVISO ZENY_BACKUP_S3_PORT")"

# ---------- o arquivo nunca é executado, e a saída nunca traz valor ----------
f=$(case_env exec); marker=$base/EXECUTADO
{
    printf 'ZENY_INJECAO=$(touch %s)\n' "$marker"
    printf '`touch %s`\n' "$marker"
    printf 'touch %s; ZENY_X=1\n' "$marker"
    printf 'export ZENY_Y="a b" ; touch %s\n' "$marker"
} >>"$f"
run "$f"
check "arquivo com comandos: nunca executa" nao "$([ -e "$marker" ] && echo sim || echo nao)"
f=$(case_env cmt); printf '# ZENY_PAYMENTS_PIX_PROVIDER=x\n   # ZENY_FNRH_URL=y\n' >>"$f"; run "$f"
check "variável só comentada não conta" 0 "$rc"
f=$(case_env crlf); sed -i 's/$/\r/' "$f"; run "$f"
check "arquivo com fim de linha CRLF é lido" 0 "$rc"
f=$(case_env cmtfim); setvar "$f" ZENY_TLS_ISSUER 'acme # só produção'; run "$f"
check "comentário no fim da linha é descartado" 0 "$rc"

# ---------- o .env de desenvolvimento do gate-env.sh é recusado ----------
if command -v openssl >/dev/null 2>&1 && [ -x "$dk/gate/gate-env.sh" ]; then
    gdir=$base/gate; mkdir -p "$gdir"
    genv=$(bash "$dk/gate/gate-env.sh" "$gdir" 18080 2>/dev/null | tail -1)
    if [ -f "$genv" ]; then
        run "$genv"
        check "env do gate-env.sh (desenvolvimento) falha" 1 "$rc"
        for v in COMPOSE_PROFILES ZENY_BACKUP_S3_ENDPOINT ZENY_BACKUP_S3_CA_FILE ZENY_DOMAIN; do
            check "env do gate-env.sh: nomeia $v" sim "$(has "$out" "$v")"
        done
        # com o emissor interno (como o harness local), nomeia também ZENY_TLS_ISSUER
        cp "$genv" "$base/g2.env"; chmod 600 "$base/g2.env"; setvar "$base/g2.env" ZENY_TLS_ISSUER internal
        run "$base/g2.env"; check "env do gate-env.sh com emissor internal: nomeia ZENY_TLS_ISSUER" sim "$(has "$out" ZENY_TLS_ISSUER)"
    else
        check "gate-env.sh gerou o env" sim nao
    fi
fi

# ---------- estáticos ----------
check "o script não usa source nem eval" "" "$(grep -nE '(^|[;&| ])(source|eval)( |$)|^\s*\. ' "$pre" | grep -v '^\s*[0-9]*:\s*#' || true)"
check "o modelo não traz segredo literal" "" \
    "$(grep -E "^($(IFS='|'; echo "${SECRETS[*]}"))=.+" "$example" || true)"
check "o modelo não define ZENY_PROFILE" "" "$(grep -E '^ZENY_PROFILE=' "$example" || true)"
check "o modelo não traz ZENY_PAYMENTS_*/ZENY_FNRH_*" "" "$(grep -E '^(ZENY_PAYMENTS_|ZENY_FNRH_)' "$example" || true)"
check "o modelo não define ZENY_BACKUP_S3_CA_FILE" "" "$(grep -E '^ZENY_BACKUP_S3_CA_FILE=' "$example" || true)"
check "o modelo não traz valor do destino dos alertas" "" \
    "$(grep -E "^($(IFS='|'; echo "${ALERT_REQ[*]}"))=.+" "$example" || true)"
check "o modelo liga ZENY_ALERT_SMTP_REQUIRE_TLS=true" ZENY_ALERT_SMTP_REQUIRE_TLS=true "$(grep -E '^ZENY_ALERT_SMTP_REQUIRE_TLS=' "$example")"
check "o modelo liga ZENY_TLS_ISSUER=acme" ZENY_TLS_ISSUER=acme "$(grep -E '^ZENY_TLS_ISSUER=' "$example")"
check "o modelo deixa COMPOSE_PROFILES vazio" COMPOSE_PROFILES= "$(grep -E '^COMPOSE_PROFILES=' "$example")"

printf '\n%s casos, %s falhas\n' "$N" "$F"
[ "$F" -eq 0 ]
