#!/usr/bin/env bash
# Teste local do ambiente de produção por TLS (M8 E11): a mesma composição da VPS (compose.yaml + compose.prod.yaml, com o
# mesmo Caddyfile.prod), num projeto Compose próprio, com a CA interna do Caddy no lugar do Let's Encrypt.
#
#   docker/prod/run-tls-test.sh [projeto]
#
#   [projeto]  o projeto Compose do teste (padrão zeny-tls-test); nunca zeny nem zeny-front (os do usuário), nome inválido
#              ou projeto que já tenha contêiner, volume ou rede (saída 2, sem tocar em nada)
#
# Passos: (1) env sorteado pelo docker/gate/gate-env.sh num diretório temporário fora do repositório (modo 600), mais o
# domínio zeny-tls.localhost, o emissor internal e a tag das imagens do teste (a :dev do usuário nunca é regravada);
# (2) confere a composição de produção SEM o override de teste (só o proxy publica porta, exatamente 80/tcp e 443/tcp, a
# lista de chaves da api (sem ZENY_DB_MIGRATION_*, com o migrate antes dela), a rotação do log em todos os serviços, o destino dos alertas obrigatório e o TLS do SMTP fixo
# em true) e a de teste (nenhuma porta fora de 127.0.0.1), só por
# nomes e booleanos (nunca imprime valores); (3) up -d --build, copia a raiz da CA interna do volume do Caddy e espera o
# readiness por TLS; (4) o roteiro (troca da senha do admin, smoke-test.sh, busca de hóspede, anexo pela URL
# pré-assinada, FNRH sem configuração, api parada e a busca de novo, logs do proxy sem query string e dos serviços sem o
# marcador, a assinatura e segredos); (5) sempre (trap EXIT) down -v --remove-orphans, apaga o env e conta as sobras.
# Sai com 0 só sem nenhuma falha. Requer docker com o Compose v2.24.4+ (!override), curl, jq, openssl e o coreutils.
set -uo pipefail
umask 077

usage() {
    echo "uso: $0 [projeto]" >&2
    exit 2
}

[ "$#" -le 1 ] || usage
PROJECT=${1:-zeny-tls-test}
if ! [[ $PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || [ "$PROJECT" = zeny ] || [ "$PROJECT" = zeny-front ]; then
    echo "recusado: projeto inválido ou de outra sessão/usuário: $PROJECT" >&2
    exit 2
fi

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
ROOT=$(cd "$script_dir/../.." && pwd -P)
gate_env=$ROOT/docker/gate/gate-env.sh
started_at=$SECONDS

DOMAIN=zeny-tls.localhost
VERSION=tls-test
# As chaves da api na composição de produção (nomes, nunca valores): uma a mais ou a menos reprova. Nenhuma é
# ZENY_DB_MIGRATION_*: o dono dos schemas é só do container migrate (E14).
API_KEYS=(SPRING_PROFILES_ACTIVE ZENY_DB_URL ZENY_DB_USERNAME ZENY_DB_PASSWORD ZENY_FLYWAY_MODE
    ZENY_ENCRYPTION_KEYS ZENY_ENCRYPTION_ACTIVE_KEY_ID ZENY_JWT_KEYS ZENY_JWT_ACTIVE_KEY_ID
    ZENY_ADMIN_LOGIN ZENY_ADMIN_PASSWORD ZENY_STORAGE_ENDPOINT ZENY_STORAGE_PUBLIC_ENDPOINT ZENY_STORAGE_BUCKET
    ZENY_STORAGE_ACCESS_KEY ZENY_STORAGE_SECRET_KEY ZENY_FCM_CREDENTIALS ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE)

# leftovers: "contêineres N, volumes N, redes N" do projeto; se o docker falhar, a função falha em vez de imprimir um 0.
leftovers() {
    local label="label=com.docker.compose.project=$PROJECT" containers volumes networks
    containers=$(docker ps -aq --filter "$label") || return 1
    volumes=$(docker volume ls -q --filter "$label") || return 1
    networks=$(docker network ls -q --filter "$label") || return 1
    printf 'contêineres %s, volumes %s, redes %s' \
        "$(printf '%s' "$containers" | grep -c .)" \
        "$(printf '%s' "$volumes" | grep -c .)" \
        "$(printf '%s' "$networks" | grep -c .)"
}

existing=$(leftovers) || { echo "recusado: não consegui consultar o docker" >&2; exit 2; }
if [ "$existing" != "contêineres 0, volumes 0, redes 0" ]; then
    echo "recusado: o projeto $PROJECT já existe ($existing); use outro nome ou derrube-o antes" >&2
    exit 2
fi

# O diretório do env fica fora do repositório (o gate-env.sh recusa um dentro de um repositório git).
WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/zeny-tls-test.XXXXXX") || exit 2
chmod 700 "$WORKDIR"

# pick_port <outra>: uma porta livre em 18300..18899, diferente de <outra>.
pick_port() {
    local p i
    for i in $(seq 1 60); do
        p=$((18300 + RANDOM % 600))
        [ "$p" != "${1:-}" ] || continue
        if ! ss -ltnH "sport = :$p" 2>/dev/null | grep -q .; then
            echo "$p"
            return 0
        fi
    done
    return 1
}
HTTP_PORT=$(pick_port) && HTTPS_PORT=$(pick_port "$HTTP_PORT") || { echo "sem portas livres" >&2; rm -rf -- "$WORKDIR"; exit 2; }

ENV_FILE=$("$gate_env" "$WORKDIR" "$HTTP_PORT") || { rm -rf -- "$WORKDIR"; exit 2; }
EXTRA_ENV=$WORKDIR/tls-test.env
cat >"$EXTRA_ENV" <<EOT
ZENY_DOMAIN=$DOMAIN
ZENY_ACME_EMAIL=tls-test@example.com
ZENY_TLS_ISSUER=internal
ZENY_VERSION=$VERSION
ZENY_TLS_TEST_HTTP_PORT=$HTTP_PORT
ZENY_TLS_TEST_HTTPS_PORT=$HTTPS_PORT
EOT
# O destino dos alertas (E18) é obrigatório no override de produção: valores falsos, que nunca se imprimem. A entrega não
# precisa funcionar aqui (o SMTP não existe); só a composição e o smoke contam.
ALERT_VARS=(ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME ZENY_ALERT_SMTP_PASSWORD)
cat >>"$EXTRA_ENV" <<'EOT'
ZENY_ALERT_EMAIL_TO=tls-test@example.com
ZENY_ALERT_EMAIL_FROM=zeny-tls-test@example.com
ZENY_ALERT_SMTP_HOST=smtp.invalid:587
ZENY_ALERT_SMTP_USERNAME=zeny-tls-test@example.com
ZENY_ALERT_SMTP_PASSWORD='senha-falsa-do-teste-tls'
EOT
# O profile do destino do backup simulado vem do gate.env (COMPOSE_PROFILES); o segundo --env-file vale sobre o primeiro.
DC_PROD=(docker compose -p "$PROJECT" --env-file "$ENV_FILE" --env-file "$EXTRA_ENV" -f "$ROOT/docker/compose.yaml"
    -f "$ROOT/docker/compose.prod.yaml")
DC=("${DC_PROD[@]}" -f "$ROOT/docker/prod/compose.tls-local.yaml")
CA_FILE=$WORKDIR/caddy-root.crt
CONNECT_TO="$DOMAIN:443:127.0.0.1:$HTTPS_PORT,$DOMAIN:80:127.0.0.1:$HTTP_PORT"

cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    echo "== down -v"
    "${DC[@]}" down -v --remove-orphans
    echo "down exit=$?"
    rm -rf -- "$WORKDIR"
    local left
    if left=$(leftovers); then
        echo "sobras: $left"
    else
        echo "sobras: não consegui consultar o docker (confira o projeto $PROJECT à mão)"
        rc=2
    fi
    echo "tempo total: $((SECONDS - started_at)) s"
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# --- 1. A composição, só por nomes e booleanos ---------------------------------------------------------------------

PRE_N=0
PRE_F=0
pre_check() {
    PRE_N=$((PRE_N + 1))
    if [ "$2" = ok ]; then
        printf 'ok     %s\n' "$1"
    else
        PRE_F=$((PRE_F + 1))
        printf 'FALHA  %s\n' "$1"
    fi
}
# jq_ok <json> <filtro> [--args nomes...]: ok se o filtro dá true; nunca imprime o JSON nem valores.
jq_ok() {
    local json=$1 filter=$2
    shift 2
    if jq -e "$filter" "$@" <<<"$json" >/dev/null 2>&1; then echo ok; else echo falha; fi
}

echo "== config (composição de produção, sem o override de teste)"
"${DC_PROD[@]}" --profile '*' config -q || { echo "FALHA  config -q da composição de produção"; exit 1; }
prod_json=$("${DC_PROD[@]}" --profile '*' config --format json 2>/dev/null)
[ -n "$prod_json" ] || { echo "FALHA  config --format json da composição de produção"; exit 1; }
pre_check "produção: só o proxy publica porta" \
    "$(jq_ok "$prod_json" '[.services | to_entries[] | select((.value.ports // []) | length > 0) | .key] == ["proxy"]')"
pre_check "produção: o proxy publica exatamente 80/tcp e 443/tcp, sem endereço do host" \
    "$(jq_ok "$prod_json" '([.services.proxy.ports[] | "\(.published)/\(.protocol)->\(.target)"] | sort) == ["443/tcp->443", "80/tcp->80"]
        and all(.services.proxy.ports[]; (.host_ip // "") == "")')"
pre_check "produção: a lista de chaves da api é exatamente a fixada (${#API_KEYS[@]})" \
    "$(jq_ok "$prod_json" '(.services.api.environment | keys) == ($ARGS.positional | sort)' --args "${API_KEYS[@]}")"
pre_check "produção: a api sem nenhuma ZENY_DB_MIGRATION_* e com ZENY_FLYWAY_MODE=validate" \
    "$(jq_ok "$prod_json" '(.services.api.environment | keys | map(select(startswith("ZENY_DB_MIGRATION_"))) | length == 0)
        and .services.api.environment.ZENY_FLYWAY_MODE == "validate"')"
pre_check "produção: o migrate usa a imagem da api, não reinicia e a api espera a conclusão dele" \
    "$(jq_ok "$prod_json" --arg v "$VERSION" '.services.migrate.image == "zeny-hotel-manager:\($v)" and .services.migrate.restart == "no"
        and .services.api.depends_on.migrate.condition == "service_completed_successfully"')"
pre_check "produção: a api no profile prod e com o endereço público HTTPS dos anexos" \
    "$(jq_ok "$prod_json" --arg d "$DOMAIN" '.services.api.environment.SPRING_PROFILES_ACTIVE == "prod"
        and .services.api.environment.ZENY_STORAGE_PUBLIC_ENDPOINT == "https://\($d)"')"
pre_check "produção: o expurgo dos dados sensíveis da FNRH nasce em SIMULATE (ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE)" \
    "$(jq_ok "$prod_json" '.services.api.environment.ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE == "SIMULATE"')"
pre_check "produção: rotação do log (json-file, 10m, 5 arquivos) em todos os serviços" \
    "$(jq_ok "$prod_json" '[.services[] | .logging.driver == "json-file" and .logging.options["max-size"] == "10m"
        and .logging.options["max-file"] == "5"] | (length > 0) and all')"
pre_check "produção: imagens versionadas pela ZENY_VERSION (api, db, backup, backup-target-certs)" \
    "$(jq_ok "$prod_json" --arg v "$VERSION" '.services.api.image == "zeny-hotel-manager:\($v)"
        and ([.services.db.image, .services.backup.image, .services["backup-target-certs"].image] | all(. == "zeny-postgres:\($v)"))')"
pre_check "produção: o proxy monta o Caddyfile.prod e o trecho de rotas, só leitura" \
    "$(jq_ok "$prod_json" '[.services.proxy.volumes[] | select(.target == "/etc/caddy/Caddyfile" or .target == "/etc/caddy/routes.caddy")
        | select(.read_only == true) | .source | split("/") | last] | sort == ["Caddyfile.prod", "routes.caddy"]')"
pre_check "produção: prometheus e alertmanager existem, ambos sem porta publicada" \
    "$(jq_ok "$prod_json" '(.services | has("prometheus") and has("alertmanager"))
        and ([.services.prometheus, .services.alertmanager] | all((.ports // []) | length == 0))')"
pre_check "produção: ZENY_ALERT_SMTP_REQUIRE_TLS do alertmanager é \"true\" (fixo no override)" \
    "$(jq_ok "$prod_json" '.services.alertmanager.environment.ZENY_ALERT_SMTP_REQUIRE_TLS == "true"')"
unset prod_json

# Sem cada variável do destino dos alertas, a composição de produção recusa e a mensagem nomeia a variável (só o nome sai).
for v in "${ALERT_VARS[@]}"; do
    grep -v "^$v=" "$EXTRA_ENV" >"$WORKDIR/sem-alerta.env"
    msg=$(docker compose -p "$PROJECT" --env-file "$ENV_FILE" --env-file "$WORKDIR/sem-alerta.env" \
        -f "$ROOT/docker/compose.yaml" -f "$ROOT/docker/compose.prod.yaml" --profile '*' config -q 2>&1)
    rc=$?
    if [ "$rc" -ne 0 ] && [[ $msg == *"$v"* ]]; then pre_check "produção: sem $v a composição recusa e nomeia a variável" ok
    else pre_check "produção: sem $v a composição recusa e nomeia a variável" falha; fi
done
rm -f "$WORKDIR/sem-alerta.env"

echo "== config (composição do teste)"
"${DC[@]}" config -q || { echo "FALHA  config -q da composição do teste"; exit 1; }
test_json=$("${DC[@]}" config --format json 2>/dev/null)
pre_check "teste: toda porta publicada fica em 127.0.0.1 (e há as duas do proxy)" \
    "$(jq_ok "$test_json" '[.services[] | (.ports // [])[] | .host_ip == "127.0.0.1"] | (length == 2) and all')"
unset test_json
echo "$PRE_N conferências da composição, $PRE_F falhas"
[ "$PRE_F" -eq 0 ] || exit 1

# --- 2. Sobe, pega a CA interna e espera o readiness por TLS ---------------------------------------------------------

echo "== up -d --build"
"${DC[@]}" up -d --build || exit 1

echo "== CA interna do Caddy"
deadline=$((SECONDS + 120))
until "${DC[@]}" cp proxy:/data/caddy/pki/authorities/local/root.crt "$CA_FILE" >/dev/null 2>&1 && [ -s "$CA_FILE" ]; do
    if [ "$SECONDS" -ge "$deadline" ]; then
        echo "a CA interna não apareceu em 120 s"
        "${DC[@]}" logs --no-color --tail 30 proxy
        exit 1
    fi
    sleep 2
done
echo "raiz da CA copiada"

echo "== readiness por TLS"
ready_started=$SECONDS
deadline=$((SECONDS + 420))
until curl -fs -o /dev/null --max-time 5 --cacert "$CA_FILE" --connect-to "$DOMAIN:443:127.0.0.1:$HTTPS_PORT" \
    "https://$DOMAIN/actuator/health/readiness"; do
    if [ "$SECONDS" -ge "$deadline" ]; then
        echo "readiness por TLS sem 200 em 420 s"
        "${DC[@]}" ps --format 'table {{.Service}}\t{{.State}}\t{{.Status}}'
        exit 1
    fi
    sleep 5
done
echo "readiness por TLS (HTTP 200) após ~$((SECONDS - ready_started))s"
"${DC[@]}" ps -a --format 'table {{.Service}}\t{{.State}}\t{{.Status}}'

# E14: o migrate terminou com 0 e o ambiente da api (docker inspect, só nomes) não tem nenhuma ZENY_DB_MIGRATION_*.
migrate_id=$("${DC[@]}" ps -a -q migrate 2>/dev/null)
api_id=$("${DC[@]}" ps -q api 2>/dev/null)
if [ -n "$migrate_id" ] && [ "$(docker inspect -f '{{.State.Status}}:{{.State.ExitCode}}' "$migrate_id" 2>/dev/null)" = "exited:0" ]; then
    echo "ok     o migrate terminou com saída 0"
else
    echo "FALHA  o migrate não terminou com saída 0"
    exit 1
fi
if [ -n "$api_id" ] && ! docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$api_id" 2>/dev/null | cut -d= -f1 | grep -q '^ZENY_DB_MIGRATION_'; then
    echo "ok     o ambiente da api não tem ZENY_DB_MIGRATION_*"
else
    echo "FALHA  o ambiente da api tem ZENY_DB_MIGRATION_* (ou não consegui inspecioná-lo)"
    exit 1
fi

# --- 3. O roteiro (num subshell: a biblioteca arma o próprio trap e a saída para o .out) --------------------------------

echo "== roteiro tls"
(
    ROTEIRO=tls
    TEST_DC=("${DC[@]}")
    # shellcheck source=docker/gate/lib-roteiro.sh
    . "$ROOT/docker/gate/lib-roteiro.sh" "https://$DOMAIN" "$PROJECT" "$ENV_FILE"
    # A biblioteca aponta o DC para o override do gate (com o fnrh-mock): aqui vale a composição do teste.
    DC=("${TEST_DC[@]}")
    SWEEP_SERVICES=(api migrate db proxy storage storage-init)
    SWEEP_MOCK=0
    OPERATORS=(admin)

    # Toda chamada do curl (as da lib e as deste roteiro) leva a CA interna e o --connect-to: a verificação do certificado
    # nunca se desliga.
    curl() {
        local c args=(--cacert "$CA_FILE")
        IFS=, read -r -a cts <<<"$CONNECT_TO"
        for c in "${cts[@]}"; do args+=(--connect-to "$c"); done
        command curl "${args[@]}" "$@"
    }

    LOGO_PNG='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=='

    # is_presigned <url>: HTTPS no domínio público e com a assinatura na query (sem a URL em argumento de processo).
    is_presigned() {
        [[ $1 == "https://$DOMAIN/"* && $1 == *X-Amz-Signature=* ]]
    }

    is_marked_email() {
        [[ $1 == "$MARKER".* ]]
    }

    s1_admin() {
        section "1. O admin inicial troca a senha (como o gate faz) e entra com a senha nova"
        local admin_login admin_initial
        admin_login=$(env_value ZENY_ADMIN_LOGIN)
        admin_login=${admin_login:-admin}
        admin_initial=$(env_value ZENY_ADMIN_PASSWORD)
        secret "$admin_initial" "senha do admin"
        LOGIN_OF[admin]=$admin_login
        PASSWORD_OF[admin]=$(openssl rand -hex 16)
        secret "${PASSWORD_OF[admin]}" "senha do admin"
        login admin "$admin_login" "$admin_initial"
        check_http "[1] login do admin com a senha inicial, por TLS" 200
        change_password admin "$admin_initial" "${PASSWORD_OF[admin]}"
        check_http "[1] troca da senha do admin" 204
        login admin "$admin_login" "${PASSWORD_OF[admin]}"
        check_http "[1] login do admin com a senha nova" 200
        LOGIN_AT=$SECONDS
    }

    s2_smoke() {
        section "2. smoke-test.sh pelo proxy com TLS"
        local rc
        ZENY_SMOKE_LOGIN=${LOGIN_OF[admin]} ZENY_SMOKE_PASSWORD=${PASSWORD_OF[admin]} ZENY_SMOKE_CACERT=$CA_FILE \
            ZENY_SMOKE_CONNECT_TO=$CONNECT_TO "$ROOT/docker/prod/smoke-test.sh" "https://$DOMAIN" >"$T/smoke.out" 2>&1
        rc=$?
        # Passa pelo redact antes de ir à saída (nunca imprime token nem senha, mas a regra é uma só).
        redact "$(<"$T/smoke.out")"
        echo
        check "[2] smoke-test.sh sai com 0" 0 "$rc"
        check "[2] smoke-test.sh: nenhuma linha FALHA" 0 "$(grep -c '^FALHA' "$T/smoke.out")"
        check "[2] smoke-test.sh: ao menos 15 itens ok" true "$(bool [ "$(grep -c '^ok ' "$T/smoke.out")" -ge 15 ])"
        # O logout do smoke encerra a sessão dele: o roteiro entra de novo.
        login admin "${LOGIN_OF[admin]}" "${PASSWORD_OF[admin]}"
        check_http "[2] login do admin depois do smoke" 200
        LOGIN_AT=$SECONDS
    }

    MARKER=""
    s3_guest_search() {
        section "3. Busca de hóspede por nome e e-mail pelo proxy (o marcador vai na query string)"
        local label email
        label=Mrk$(openssl rand -hex 6)
        MARKER=${label,,}
        secret "$MARKER" marcador
        GUEST_ACTOR=admin new_guest "$label"
        check_http "[3] hóspede cadastrado com o marcador no nome e no e-mail" 201
        email=$(jq -r '[.. | .email? // empty][0] // empty' "$T/body" 2>/dev/null)
        secret "$email" hóspede
        check "[3] o e-mail do hóspede leva o marcador" true "$(bool is_marked_email "$email")"
        SEARCH_PATH="/guests?name=$MARKER&email=$email"
        req GET "$SEARCH_PATH" admin
        check_http "[3] busca de hóspede por nome e e-mail" 200
        check "[3] a busca acha o hóspede cadastrado" true "$(bool grep -qF "$GUEST_ID" "$T/body")"
    }

    s4_attachment() {
        section "4. Anexo comum pela URL pré-assinada através do proxy (200 e o mesmo sha256)"
        local want url got file_id
        printf '%s' "$LOGO_PNG" | openssl base64 -d -A >"$T/logo.png"
        # Bytes depois do IEND tornam o arquivo único nesta execução (o sha256 é conferido de ponta a ponta).
        openssl rand -hex 16 >>"$T/logo.png"
        want=$(sha256sum <"$T/logo.png" | cut -d' ' -f1)
        ST=$(curl -s --max-time 60 -o "$T/body" -D "$T/headers" -w '%{http_code}' -H "@$T/auth-admin" \
            -H "Idempotency-Key: $(uuid)" -F "file=@$T/logo.png;type=image/png;filename=logotipo.png" \
            -F "purpose=hotel.logo" "$API/files") || true
        [ -n "$ST" ] || ST=000
        check_http "[4] upload do anexo comum (hotel.logo)" 201
        file_id=$(jb .id)
        req GET "/files/$file_id/download-url" admin
        check_http "[4] URL de download do anexo comum" 200
        url=$(jb .url)
        secret "$url" "URL assinada de download"
        check "[4] a URL é pré-assinada (X-Amz-Signature) e usa o domínio público em HTTPS" true "$(bool is_presigned "$url")"
        # A URL vai num arquivo de configuração do curl (modo 600), nunca num argumento de processo.
        URL=$url jq -rn '"url = \(env.URL | @json)"' >"$T/url.cfg"
        ST=$(curl -s --max-time 60 -o "$T/body" -w '%{http_code}' -K "$T/url.cfg") || true
        rm -f -- "$T/url.cfg"
        check "[4] download pela URL pré-assinada através do proxy → 200" 200 "$ST"
        got=$(sha256sum <"$T/body" | cut -d' ' -f1)
        check "[4] o conteúdo baixado tem o mesmo sha256 do enviado" "$want" "$got"
    }

    # sensitive_download_url <file_id> [host]: pede a URL de download e deixa em $URL e em $ST o que a API devolveu; com
    # [host], manda o cabeçalho Host sobrescrito (o --connect-to continua levando ao proxy).
    sensitive_download_url() {
        local hostargs=()
        [ -n "${2:-}" ] && hostargs=(-H "Host: $2")
        ST=$(curl -s --max-time 60 -o "$T/body" -w '%{http_code}' -H "@$T/auth-admin" "${hostargs[@]}" \
            "$API/files/$1/download-url") || true
        [ -n "$ST" ] || ST=000
        URL=$(jb .url)
        [ -z "$URL" ] || secret "$URL" "URL assinada de download"
    }

    # url_starts <prefixo>: a URL devolvida ($URL) começa com o prefixo (sem a URL em argumento de processo além do prefixo).
    url_starts() {
        [[ $URL == "$1"* ]]
    }

    s4b_sensitive_attachment() {
        section "4b. Anexo sensível: a URL devolvida pela API (/content, via proxy de produção) e o efeito do Host com porta"
        local want got file_id odd_port=8443
        # PDF mínimo (sem reencode) com bytes únicos: o sha256 confere o conteúdo decifrado de ponta a ponta.
        printf '%%PDF-1.4\n1 0 obj<</Type/Catalog>>endobj\ntrailer<</Root 1 0 R>>\n%%%%EOF\n%%%s\n' "$(openssl rand -hex 16)" \
            >"$T/doc.pdf"
        want=$(sha256sum <"$T/doc.pdf" | cut -d' ' -f1)
        ST=$(curl -s --max-time 60 -o "$T/body" -D "$T/headers" -w '%{http_code}' -H "@$T/auth-admin" \
            -H "Idempotency-Key: $(uuid)" -F "file=@$T/doc.pdf;type=application/pdf;filename=doc.pdf" \
            -F "purpose=guests.document-pdf" "$API/files") || true
        [ -n "$ST" ] || ST=000
        check_http "[4b] upload do anexo sensível (guests.document-pdf)" 201
        file_id=$(jb .id)
        # (b) primeiro o pedido com a porta estranha no Host: a porta aparece só na URL devolvida a quem pediu.
        sensitive_download_url "$file_id" "$DOMAIN:$odd_port"
        check_http "[4b] URL de download com Host de porta estranha" 200
        check "[4b] a URL do pedido com Host :$odd_port leva a porta" true \
            "$(bool url_starts "https://$DOMAIN:$odd_port/api/v1/files/$file_id/content?token=")"
        # (a) depois o pedido normal: a URL sai no domínio sem porta (nada contaminado pelo pedido anterior).
        sensitive_download_url "$file_id"
        check_http "[4b] URL de download do anexo sensível" 200
        check "[4b] a URL do pedido seguinte (Host sem porta) não leva a porta do outro" true \
            "$(bool url_starts "https://$DOMAIN/api/v1/files/$file_id/content?token=")"
        URL=$URL jq -rn '"url = \(env.URL | @json)"' >"$T/url.cfg"
        ST=$(curl -s --max-time 60 -o "$T/body" -w '%{http_code}' -K "$T/url.cfg") || true
        rm -f -- "$T/url.cfg"
        check "[4b] download do anexo sensível pela URL devolvida, pelo proxy de produção → 200" 200 "$ST"
        got=$(sha256sum <"$T/body" | cut -d' ' -f1)
        check "[4b] o conteúdo baixado (decifrado) tem o mesmo sha256 do enviado" "$want" "$got"
    }

    s5_fnrh() {
        section "5. A FNRH segue sem configuração (nada de integração ligado por engano)"
        req GET /fnrh/status admin
        check_http "[5] estado da FNRH" 200
        check "[5] a FNRH não está configurada" false "$(jb .configured)"
        check "[5] a integração com a FNRH não está ligada" false "$(jb .enabled)"
    }

    s6_api_down() {
        section "6. Com a api parada, o proxy responde 502 e a busca (com o marcador) continua fora dos logs"
        "${DC[@]}" stop api >/dev/null 2>&1
        check "[6] api parada" 0 "$?"
        req GET "$SEARCH_PATH" admin
        check "[6] a busca com a api parada → 502 do proxy" 502 "$ST"
    }

    s7_proxy_log() {
        section "7. Log do proxy: a linha da busca existe, sem query string e sem cabeçalhos"
        "${DC[@]}" logs --no-color --no-log-prefix proxy >"$T/proxy.log" 2>/dev/null
        check "[7] log do proxy não vazio" true "$(bool [ -s "$T/proxy.log" ])"
        jq -R 'fromjson? | select(type == "object" and .request != null)' "$T/proxy.log" >"$T/proxy-req.json" 2>/dev/null
        count() { jq -s "$1" "$T/proxy-req.json" 2>/dev/null; }
        check "[7] há a linha de acesso de /api/v1/guests (200)" true \
            "$(count '[.[] | select(.logger | startswith("http.log.access")) | select(.request.uri == "/api/v1/guests" and .status == 200)] | length > 0')"
        check "[7] há a linha de acesso de /api/v1/guests com a api parada (502)" true \
            "$(count '[.[] | select(.logger | startswith("http.log.access")) | select(.request.uri == "/api/v1/guests" and .status == 502)] | length > 0')"
        check "[7] há a linha do log de erro do servidor HTTP (http.log.error) de /api/v1/guests, sem query" true \
            "$(count '[.[] | select(.logger | startswith("http.log.error")) | select(.request.uri == "/api/v1/guests")] | length > 0')"
        check "[7] há a linha de acesso do anexo pré-assinado (200), sem query" true \
            "$(count '[.[] | select(.logger | startswith("http.log.access")) | select((.request.uri | startswith("/zeny-files/")) and .status == 200)] | length > 0')"
        check "[7] nenhuma linha com query string no request.uri" 0 "$(count '[.[] | select(.request.uri | contains("?"))] | length')"
        check "[7] nenhuma linha com os cabeçalhos da requisição" 0 "$(count '[.[] | select(.request | has("headers"))] | length')"
        check "[7] nenhuma linha com os cabeçalhos da resposta" 0 "$(count '[.[] | select(has("resp_headers"))] | length')"
        rm -f -- "$T/proxy.log" "$T/proxy-req.json"
    }

    s8_no_marker() {
        section "8. O marcador e a assinatura não aparecem nos logs de nenhum serviço"
        local svc services
        services=$("${DC[@]}" config --services 2>/dev/null)
        check "[8] lista de serviços lida (≥ 10)" true "$(bool [ "$(printf '%s\n' "$services" | grep -c .)" -ge 10 ])"
        for svc in $services; do
            "${DC[@]}" logs --no-color "$svc" >"$T/svc.log" 2>/dev/null
            check "[8] logs do $svc: sem o marcador da busca" 0 "$(grep -ciF "$MARKER" "$T/svc.log")"
            check "[8] logs do $svc: sem X-Amz-Signature" 0 "$(grep -ciF X-Amz-Signature "$T/svc.log")"
        done
        rm -f -- "$T/svc.log"
    }

    s9_sweep() {
        leak_sweep 9 12
    }

    SECTIONS=(s1_admin s2_smoke s3_guest_search s4_attachment s4b_sensitive_attachment s5_fnrh s6_api_down s7_proxy_log s8_no_marker s9_sweep)
    run_sections
)
rc=$?
echo "roteiro exit=$rc"
[ "$rc" -eq 0 ] && [ "$PRE_F" -eq 0 ]
