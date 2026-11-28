#!/usr/bin/env bash
# Harness de alertas (M8 E18): prova, num projeto Compose próprio, que parar o backup e impedir um fechamento do dia fazem o
# e-mail de alerta chegar a um receptor de teste (Mailpit), pelas regras reais de docker/prometheus/alerts.yaml.
#
#   docker/alertmanager/run-alert-test.sh [projeto]
#
#   [projeto]  o projeto Compose do teste (padrão zeny-alert-test); nunca zeny nem zeny-front (os do usuário), nome inválido
#              ou projeto que já tenha contêiner, volume ou rede (saída 2, sem tocar em nada)
#
# Passos: (1) env sorteado pelo docker/gate/gate-env.sh num diretório temporário fora do repositório (modo 600), mais as
# ZENY_ALERT_* apontando o Mailpit (senha com $ " \ : e espaço, entre aspas simples no env; o Mailpit guarda só o {SHA}
# dela e o Alertmanager autentica de verdade, sem TLS) e o override docker/alertmanager/compose.alert-test.yaml;
# (2) up -d --build, readiness da api e do backup e os alvos api e backup `up` no Prometheus (consulta por exec, nunca por
# porta); (3) a composição por jq (sem depends_on de saúde, sem ports, o alertmanager fora da rede da api) e o hash SHA-256
# do arquivo de senha dentro do contêiner; (4) docker stop do backup -> e-mail ZenyBackupDown em até 5 min; um fechamento
# impedido (o horário do fechamento do hotel mais de 1 h antes do relógio e a janela de catch-up do automático em 1 min, no
# override) -> e-mail ZenyEndOfDayNotRun em até 10 min; (5) o corpo dos e-mails sem o login e a senha do admin, as ZENY_*
# secretas, a senha SMTP nem o marcador do hóspede de teste; portas publicadas; /actuator/prometheus 404 pelo proxy; a idade
# do último WAL arquivado e a contagem de .ready; (6) sempre (trap EXIT) down -v --remove-orphans, apaga o env e conta as
# sobras. Sai com 0 só sem nenhuma falha. Requer docker com o Compose v2.24.4+, curl, jq, openssl e o coreutils.
#
# Limitação: o horário do fechamento é "agora - 70 min" no fuso do hotel (America/Sao_Paulo); entre 00:00 e 01:15 nesse fuso
# o vencimento cairia no dia anterior, e o harness recusa (saída 2) em vez de esperar.
set -uo pipefail
umask 077

usage() {
    echo "uso: $0 [projeto]" >&2
    exit 2
}

[ "$#" -le 1 ] || usage
PROJECT=${1:-zeny-alert-test}
if ! [[ $PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || [ "$PROJECT" = zeny ] || [ "$PROJECT" = zeny-front ]; then
    echo "recusado: projeto inválido ou de outra sessão/usuário: $PROJECT" >&2
    exit 2
fi

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
ROOT=$(cd "$script_dir/../.." && pwd -P)
gate_env=$ROOT/docker/gate/gate-env.sh
started_at=$SECONDS

# O fechamento impedido: o horário "agora - 70 min" no fuso do hotel só existe no mesmo dia depois das 01:15.
local_min=$((10#$(TZ=America/Sao_Paulo date +%H) * 60 + 10#$(TZ=America/Sao_Paulo date +%M)))
if [ "$local_min" -lt 75 ]; then
    echo "recusado: entre 00:00 e 01:15 em America/Sao_Paulo o vencimento do fechamento cairia no dia anterior; rode depois" >&2
    exit 2
fi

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

WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/zeny-alert-test.XXXXXX") || exit 2
chmod 700 "$WORKDIR"

pick_port() {
    local p i
    for i in $(seq 1 60); do
        p=$((18900 + RANDOM % 500))
        if ! ss -ltnH "sport = :$p" 2>/dev/null | grep -q .; then
            echo "$p"
            return 0
        fi
    done
    return 1
}
HTTP_PORT=$(pick_port) || { echo "sem porta livre" >&2; rm -rf -- "$WORKDIR"; exit 2; }

ENV_FILE=$("$gate_env" "$WORKDIR" "$HTTP_PORT") || { rm -rf -- "$WORKDIR"; exit 2; }
EXTRA_ENV=$WORKDIR/alert-test.env

# A senha SMTP do teste: $ " \ : e espaço no meio (nunca ' dentro das aspas simples do env), mais um sufixo sorteado.
SMTP_USER=zeny-alert@example.com
SMTP_PASS='a$b "c" \d:e f '$(openssl rand -hex 6)
SMTP_PASS_SHA256=$(printf '%s' "$SMTP_PASS" | sha256sum | cut -d' ' -f1)
# O Mailpit guarda a senha como {SHA} (base64 do SHA-1), sem espaço no valor.
MAILPIT_AUTH="$SMTP_USER:{SHA}$(printf '%s' "$SMTP_PASS" | openssl dgst -sha1 -binary | base64)"
ADMIN_LOGIN=alerttest-$(openssl rand -hex 4)
{
    echo "ZENY_ADMIN_LOGIN=$ADMIN_LOGIN"
    echo 'ZENY_ALERT_EMAIL_TO=ops-alert@example.com,second-alert@example.com'
    echo 'ZENY_ALERT_EMAIL_FROM=zeny-alert@example.com'
    echo 'ZENY_ALERT_SMTP_HOST=mailpit:1025'
    echo "ZENY_ALERT_SMTP_USERNAME=$SMTP_USER"
    printf "ZENY_ALERT_SMTP_PASSWORD='%s'\n" "$SMTP_PASS"
    printf "ZENY_ALERT_TEST_MAILPIT_AUTH='%s'\n" "$MAILPIT_AUTH"
} >"$EXTRA_ENV"
DC=(docker compose -p "$PROJECT" --env-file "$ENV_FILE" --env-file "$EXTRA_ENV" -f "$ROOT/docker/compose.yaml"
    -f "$ROOT/docker/alertmanager/compose.alert-test.yaml")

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

N=0
F=0
check() { # <rótulo> <esperado> <obtido>: o valor só é impresso na falha (nunca um segredo: só contagens e nomes).
    N=$((N + 1))
    if [ "$2" = "$3" ]; then
        printf 'ok     %s\n' "$1"
    else
        F=$((F + 1))
        printf 'FALHA  %s (esperado: %s; obtido: %s)\n' "$1" "$2" "$3"
    fi
}
jq_ok() { # <json> <filtro> [args jq]: sim/não, sem imprimir o JSON (pode ter segredo).
    local json=$1 filter=$2
    shift 2
    if jq -e "$filter" "$@" <<<"$json" >/dev/null 2>&1; then echo sim; else echo não; fi
}
# until_ok <limite s> <passo s> <comando...>: repete até o comando sair com 0 ou o limite estourar.
until_ok() {
    local limit=$1 step=$2 deadline
    shift 2
    deadline=$((SECONDS + limit))
    while :; do
        "$@" && return 0
        [ "$SECONDS" -lt "$deadline" ] || return 1
        sleep "$step"
    done
}
prom_query() { # <expressão PromQL>: o JSON da consulta, por exec no prometheus (nenhuma porta publicada).
    "${DC[@]}" exec -T prometheus wget -qO- "http://127.0.0.1:9090/api/v1/query?query=$(jq -rn --arg q "$1" '$q|@uri')"
}
mail_api() { # <caminho>: a API HTTP do Mailpit, pelo alertmanager (que está na rede alerting).
    "${DC[@]}" exec -T alertmanager wget -qO- "http://mailpit:8025$1"
}
mail_count() { # <alertname>: quantos e-mails com o alerta no assunto.
    mail_api "/api/v1/search?query=$(jq -rn --arg q "subject:$1" '$q|@uri')" 2>/dev/null | jq -r '.messages_count // 0'
}
have_mail() { [ "$(mail_count "$1")" -ge 1 ] 2>/dev/null; }
healthy() { # <serviço>
    [ "$("${DC[@]}" ps --format json "$1" 2>/dev/null | jq -rs 'map(.Health) | first // ""')" = healthy ]
}
eod_overdue() {
    [ "$(prom_query 'zeny_endofday_overdue_seconds > 3600' | jq -r '.data.result | length')" = 1 ]
}
targets_up() {
    local out
    out=$(prom_query 'up') || return 1
    [ "$(jq -r '[.data.result[] | select(.metric.job == "api" or .metric.job == "backup") | select(.value[1] == "1")] | length' <<<"$out")" = 2 ]
}

echo "== config (composição, sem imprimir valores)"
CONFIG_JSON=$("${DC[@]}" config --format json) || { echo "config falhou"; exit 1; }
check "config: prometheus e alertmanager existem" sim "$(jq_ok "$CONFIG_JSON" '.services | has("prometheus") and has("alertmanager")')"
for svc in prometheus alertmanager mailpit; do
    check "config: $svc sem ports" sim "$(jq_ok "$CONFIG_JSON" --arg s "$svc" '(.services[$s].ports // []) | length == 0')"
    check "config: $svc sem depends_on com condição de saúde" sim \
        "$(jq_ok "$CONFIG_JSON" --arg s "$svc" '[(.services[$s].depends_on // {}) | to_entries[] | select(.value.condition == "service_healthy")] | length == 0')"
    check "config: $svc sem dependência de api ou backup" sim \
        "$(jq_ok "$CONFIG_JSON" --arg s "$svc" '[(.services[$s].depends_on // {}) | keys[] | select(. == "api" or . == "backup")] | length == 0')"
done
check "config: prometheus e alertmanager com restart unless-stopped" sim \
    "$(jq_ok "$CONFIG_JSON" '[.services.prometheus.restart, .services.alertmanager.restart] | all(. == "unless-stopped")')"
check "config: alertmanager só na rede alerting" sim "$(jq_ok "$CONFIG_JSON" '(.services.alertmanager.networks | keys) == ["alerting"]')"
check "config: a api fora da rede alerting" sim "$(jq_ok "$CONFIG_JSON" '(.services.api.networks // {default: {}}) | has("alerting") | not')"
check "config: só prometheus e mailpit na rede alerting com o alertmanager" sim \
    "$(jq_ok "$CONFIG_JSON" '[.services | to_entries[] | select((.value.networks // {}) | has("alerting")) | .key] | sort == ["alertmanager","mailpit","prometheus"]')"
check "config: alertmanager com o tmpfs da senha" sim "$(jq_ok "$CONFIG_JSON" '.services.alertmanager.tmpfs | any(startswith("/run/zeny-alert"))')"
check "config: janela de catch-up do automático reduzida só no teste" PT1M \
    "$(jq -r '.services.api.environment.ZENY_ENDOFDAY_TRIGGER_CATCHUPWINDOW // ""' <<<"$CONFIG_JSON")"
CONFIG_JSON=

echo "== up -d --build"
"${DC[@]}" up -d --build >"$WORKDIR/up.log" 2>&1 || { tail -40 "$WORKDIR/up.log"; echo "up falhou"; exit 1; }
echo "up ok ($(grep -c . "$WORKDIR/up.log") linhas de saída em $WORKDIR/up.log, apagado no fim)"

echo "== readiness"
BASE=http://127.0.0.1:$HTTP_PORT
check "readiness da api pelo proxy (até 300 s)" sim \
    "$(until_ok 300 5 curl -fs -o /dev/null --max-time 5 "$BASE/actuator/health/readiness" && echo sim || echo não)"
check "backup saudável (até 420 s)" sim "$(until_ok 420 5 healthy backup && echo sim || echo não)"
check "alertmanager saudável (até 120 s)" sim "$(until_ok 120 3 healthy alertmanager && echo sim || echo não)"
check "prometheus saudável (até 120 s)" sim "$(until_ok 120 3 healthy prometheus && echo sim || echo não)"
check "mailpit saudável (até 60 s)" sim "$(until_ok 60 3 healthy mailpit && echo sim || echo não)"
check "alvos api e backup up no Prometheus (até 180 s)" sim "$(until_ok 180 5 targets_up && echo sim || echo não)"

echo "== senha SMTP no contêiner (só o hash)"
check "senha: SHA-256 do arquivo = o esperado (byte a byte, sem \\n final)" "$SMTP_PASS_SHA256" \
    "$("${DC[@]}" exec -T alertmanager sha256sum /run/zeny-alert/smtp-password | cut -d' ' -f1)"
check "senha: arquivo com modo 600" 600 "$("${DC[@]}" exec -T alertmanager stat -c %a /run/zeny-alert/smtp-password)"
check "senha: ausente do ambiente do processo do alertmanager" 0 \
    "$("${DC[@]}" exec -T alertmanager sh -c 'tr "\0" "\n" </proc/1/environ | grep -c "^ZENY_ALERT_"')"

echo "== alerta de teste (o comando do procedimento)"
test_out=$("${DC[@]}" exec -T alertmanager amtool alert add ZenyAlertTest severity=warning \
    --annotation='summary="Alerta de teste do Zeny"' --alertmanager.url=http://localhost:9093 2>&1)
check "amtool alert add sai com 0 e sem aviso do parser" "0 0" "$? $(grep -c -i 'WARN' <<<"$test_out")"
check "alerta de teste com a anotação summary íntegra no Alertmanager" "Alerta de teste do Zeny" \
    "$("${DC[@]}" exec -T alertmanager wget -qO- http://localhost:9093/api/v2/alerts | jq -r '[.[] | select(.labels.alertname == "ZenyAlertTest")][0].annotations.summary')"
check "e-mail com ZenyAlertTest no Mailpit (até 2 min)" sim "$(until_ok 120 5 have_mail ZenyAlertTest && echo sim || echo não)"

# --- O fechamento impedido, em paralelo à espera do ZenyBackupDown --------------------------------------------------------
echo "== backup parado"
backup_cid=$("${DC[@]}" ps -q backup)
docker stop "$backup_cid" >/dev/null || echo "docker stop do backup falhou"
backup_stopped_at=$SECONDS

echo "== fechamento impedido (admin, horário do fechamento 70 min antes de agora)"
T=$WORKDIR/api
mkdir -p "$T"
ADMIN_INITIAL=$(grep -m1 '^ZENY_ADMIN_PASSWORD=' "$ENV_FILE" | cut -d= -f2-)
ADMIN_NEW=$(openssl rand -hex 16)
api() { # <método> <caminho> <corpo|-> [cabeçalhos...]: HTTP em $T/body, status em $ST; o token vem de $T/auth se existir.
    local method=$1 path=$2 body=$3 args=() h
    shift 3
    args=(-s --max-time 60 -o "$T/body" -D "$T/headers" -w '%{http_code}' -X "$method")
    [ -f "$T/auth" ] && args+=(-H "@$T/auth")
    [ "$body" != - ] && args+=(-H 'Content-Type: application/json' --data-binary "@$body")
    if [ "$method" = POST ] && [ "${NO_IDEM:-}" != 1 ]; then args+=(-H "Idempotency-Key: $(cat /proc/sys/kernel/random/uuid)"); fi
    for h in "$@"; do args+=(-H "$h"); done
    ST=$(curl "${args[@]}" "$BASE/api/v1$path") || true
    [ -n "$ST" ] || ST=000
}
login() { # <senha>
    L=$ADMIN_LOGIN P=$1 jq -n '{login: env.L, password: env.P, device: {id: "alert-test", name: "Harness de alertas"}}' >"$T/login.json"
    rm -f "$T/auth"
    NO_IDEM=1 api POST /auth/login "$T/login.json"
    [ "$ST" = 200 ] && printf 'Authorization: Bearer %s\n' "$(jq -r .accessToken "$T/body")" >"$T/auth"
}
login "$ADMIN_INITIAL"
check "admin: login com a senha inicial" 200 "$ST"
C=$ADMIN_INITIAL N2=$ADMIN_NEW jq -n '{currentPassword: env.C, newPassword: env.N2}' >"$T/pw.json"
NO_IDEM=1 api POST /auth/password "$T/pw.json"
check "admin: troca de senha obrigatória" 204 "$ST"
login "$ADMIN_NEW"
check "admin: login com a senha nova" 200 "$ST"
api GET /hotel/operational-settings -
check "hotel: parâmetros operacionais lidos" 200 "$ST"
ETAG=$(grep -i '^etag:' "$T/headers" | tail -n 1 | cut -d: -f2- | sed 's/^ *//' | tr -d '\r')
# 70 min antes de agora, no fuso do hotel: o vencimento da data corrente fica 70 min no passado (> 1 h, o limiar da regra).
DUE_TIME=$(TZ=America/Sao_Paulo date -d '70 minutes ago' +%H:%M)
jq --arg t "$DUE_TIME" '. + {endOfDayTime: $t}' "$T/body" >"$T/settings.json"
api PUT /hotel/operational-settings "$T/settings.json" "If-Match: $ETAG"
check "hotel: horário do fechamento 70 min antes de agora" 200 "$ST"
eod_set_at=$SECONDS

# O hóspede de teste (o marcador de dado pessoal): nenhum e-mail pode citá-lo.
GUEST_MARK=MarcadorPessoal$(openssl rand -hex 5)
G_NAME="$GUEST_MARK Alerttest" G_EMAIL="$GUEST_MARK@example.com" jq -n \
    '{profile: {fullName: env.G_NAME, socialName: null, nationality: "BR", birthDate: "1990-07-21", gender: "FEMALE",
        email: env.G_EMAIL, phone: "+55 11 98765-4321", residenceCountry: "BR",
        address: {street: "Rua das Acácias", number: "742", complement: "Apto 12", district: "Jardim Paulista",
                  city: "São Paulo", state: "SP", postalCode: "01407-000", ibgeCityCode: "3550308"},
        preferences: {floor: "Alto", bed: "Casal", pillow: "Baixo"}, vip: false, notes: "Harness de alertas", companyId: null},
      documents: [{type: "CPF", issuingCountry: null, number: "11144477735"}],
      sensitiveData: {raceColor: "BROWN"}}' >"$T/guest.json"
api POST /guests "$T/guest.json"
check "hóspede de teste (marcador de dado pessoal) gravado" 201 "$ST"

echo "== e-mails"
check "ZenyEndOfDayNotRun no Prometheus (overdue > 3600, até 180 s)" sim \
    "$(until_ok 180 5 eod_overdue && echo sim || echo não)"
# Os dois e-mails são esperados no mesmo laço, cada um com o próprio prazo, e o instante da chegada fica registrado.
got_backup=; got_eod=
deadline_backup=$((backup_stopped_at + 300))
deadline_eod=$((eod_set_at + 600))
while [ -z "$got_backup" ] || [ -z "$got_eod" ]; do
    now=$SECONDS
    if [ -z "$got_backup" ] && have_mail ZenyBackupDown; then got_backup=$((SECONDS - backup_stopped_at)); fi
    if [ -z "$got_eod" ] && have_mail ZenyEndOfDayNotRun; then got_eod=$((SECONDS - eod_set_at)); fi
    [ "$now" -lt "$deadline_eod" ] && { [ -n "$got_backup" ] || [ "$now" -lt "$deadline_backup" ]; } || break
    [ -n "$got_backup" ] && [ -n "$got_eod" ] || sleep 5
done
check "e-mail com ZenyBackupDown no Mailpit (até 5 min do docker stop)" sim \
    "$([ -n "$got_backup" ] && [ "$got_backup" -le 300 ] && echo sim || echo não)"
echo "       (ZenyBackupDown em ~${got_backup:-n/d} s depois do docker stop)"
check "e-mail com ZenyEndOfDayNotRun no Mailpit (até 10 min do horário gravado)" sim \
    "$([ -n "$got_eod" ] && [ "$got_eod" -le 600 ] && echo sim || echo não)"
echo "       (ZenyEndOfDayNotRun em ~${got_eod:-n/d} s depois do horário gravado)"

echo "== corpo dos e-mails sem segredo nem dado pessoal"
NEEDLES=$WORKDIR/needles
{
    printf '%s\n' "$ADMIN_LOGIN" "$ADMIN_INITIAL" "$ADMIN_NEW" "$GUEST_MARK" "$SMTP_PASS" "$MAILPIT_AUTH" 11144477735
    # As ZENY_* secretas do env do gate (senhas, chaves, cifra), sem imprimir nenhuma.
    grep -E '^ZENY_[A-Z_]*(PASSWORD|SECRET|CIPHER|KEYS)=.' "$ENV_FILE" | cut -d= -f2-
} | grep -v '^$' >"$NEEDLES"
MAILS=$WORKDIR/mails.txt
: >"$MAILS"
ids=$(mail_api /api/v1/messages | jq -r '.messages[].ID')
for id in $ids; do
    mail_api "/api/v1/message/$id" >>"$MAILS"
    mail_api "/api/v1/message/$id/raw" >>"$MAILS"
done
check "e-mails recebidos lidos (≥ 2)" sim "$([ "$(wc -w <<<"$ids")" -ge 2 ] && echo sim || echo não)"
check "corpo dos e-mails: nenhum login, senha, segredo ZENY_*, senha SMTP ou marcador" 0 "$(grep -c -F -f "$NEEDLES" "$MAILS")"
check "e-mails: remetente e os dois destinatários" 2 \
    "$(mail_api /api/v1/messages | jq -r '[.messages[0].To[].Address] | map(select(. == "ops-alert@example.com" or . == "second-alert@example.com")) | length')"
check "e-mails: assunto com [Zeny]" sim \
    "$(mail_api /api/v1/messages | jq -r 'if ([.messages[].Subject | startswith("[Zeny] ")] | all) then "sim" else "não" end')"

echo "== logs sem a senha SMTP nem o login do admin"
LEAKS=0
for svc in alertmanager prometheus mailpit; do
    "${DC[@]}" logs --no-color "$svc" >"$WORKDIR/log-$svc.txt" 2>&1
    leaks=$(grep -c -F -f "$NEEDLES" "$WORKDIR/log-$svc.txt")
    LEAKS=$((LEAKS + leaks))
    check "log de $svc sem a senha SMTP, o login e a senha do admin" 0 "$leaks"
done
# Uma tentativa que falha e é repetida com sucesso não reprova (os e-mails chegaram). A causa só é impressa (e o log só é
# copiado) se a varredura de segredos acima saiu limpa.
echo "       (tentativas de notificação com falha no log do alertmanager: $(grep -c 'Notify attempt failed' "$WORKDIR/log-alertmanager.txt"))"
if [ "$LEAKS" -eq 0 ]; then
    grep 'Notify attempt failed' "$WORKDIR/log-alertmanager.txt" | cut -c1-400 | sed 's/^/       /'
    cp "$WORKDIR/log-alertmanager.txt" "${ALERT_TEST_KEEP_LOG:-/dev/null}" 2>/dev/null || true
fi
check "mailpit autenticado entregou os e-mails do alertmanager (caso positivo: a senha certa passa)" sim \
    "$([ "$(mail_count ZenyBackupDown)" -ge 1 ] && echo sim || echo não)"

echo "== AUTH de verdade: um segundo alertmanager com a senha errada não entrega"
NEG=$PROJECT-am-negative
"${DC[@]}" run -d --no-deps --name "$NEG" -e ZENY_ALERT_SMTP_PASSWORD=senha-errada-do-teste alertmanager >/dev/null 2>&1
neg_ready() { docker exec "$NEG" wget -q -O /dev/null http://127.0.0.1:9093/-/ready 2>/dev/null; }
check "alertmanager de senha errada sobe (até 60 s)" sim "$(until_ok 60 2 neg_ready && echo sim || echo não)"
docker exec "$NEG" amtool alert add ZenyAuthNegative severity=warning --annotation='summary="AUTH com senha errada"' \
    --alertmanager.url=http://localhost:9093 >/dev/null 2>&1
# A recusa do Mailpit (e não o "unencrypted connection" do mecanismo PLAIN, que também falha uma tentativa de vez em quando).
neg_failed() { docker logs "$NEG" 2>&1 | grep 'Notify attempt failed' | grep -qv 'unencrypted connection'; }
check "senha errada: o Mailpit recusa a credencial (Notify attempt failed por outro motivo que TLS, até 180 s)" sim "$(until_ok 180 5 neg_failed && echo sim || echo não)"
echo "       ($(docker logs "$NEG" 2>&1 | grep 'Notify attempt failed' | grep -v 'unencrypted connection' | head -1 | grep -o 'err=.*' | cut -c1-160))"
check "senha errada: nenhum e-mail ZenyAuthNegative entregue" 0 "$(mail_count ZenyAuthNegative)"
docker rm -f "$NEG" >/dev/null 2>&1

echo "== portas, proxy e WAL"
PS_JSON=$("${DC[@]}" ps -a --format json | jq -s '.')
for svc in prometheus alertmanager mailpit; do
    check "$svc: nenhuma porta publicada fora de 127.0.0.1" sim \
        "$(jq_ok "$PS_JSON" --arg s "$svc" '[.[] | select(.Service == $s) | (.Publishers // [])[] | select(.PublishedPort > 0 and .URL != "127.0.0.1")] | length == 0')"
    check "$svc: nenhuma porta publicada (o ideal)" sim \
        "$(jq_ok "$PS_JSON" --arg s "$svc" '[.[] | select(.Service == $s) | (.Publishers // [])[] | select(.PublishedPort > 0)] | length == 0')"
done
check "/actuator/prometheus pelo proxy responde 404" 404 "$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$BASE/actuator/prometheus")"

wal_age=$(prom_query 'time() - last_over_time(zeny_backup_wal_last_archived_timestamp_seconds[30m])' | jq -r '.data.result[0].value[1] // "n/d"')
wal_ready=$(prom_query 'last_over_time(zeny_backup_wal_ready_count[30m])' | jq -r '.data.result[0].value[1] // "n/d"')
echo "       idade do último WAL arquivado: ${wal_age%.*} s; segmentos .ready pendentes: ${wal_ready%.*} (o último valor raspado do backup)"
check "banco ocioso: ZenyBackupWalArchiveStuck e ZenyBackupWalArchiveFailing não dispararam" 0 \
    "$(prom_query 'count(ALERTS{alertname=~"ZenyBackupWalArchiveStuck|ZenyBackupWalArchiveFailing",alertstate="firing"}) or vector(0)' | jq -r '.data.result[0].value[1]')"

echo "----"
echo "alertas por e-mail: $((N - F))/$N OK, $F falha(s)"
[ "$F" -eq 0 ]
