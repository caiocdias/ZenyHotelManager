#!/bin/sh
# Entrypoint do Alertmanager (M8 E18, ARCHITECTURE D19 e §16). Lê o destino dos alertas das variáveis ZENY_ALERT_* (só
# este serviço as recebe), valida cada uma, grava a senha SMTP num arquivo 600 do tmpfs /run/zeny-alert (nunca no volume
# de dados) e gera a configuração com os valores entre aspas; confere com `amtool check-config` e faz exec do
# alertmanager sem as ZENY_ALERT_* no ambiente.
#
#   ZENY_ALERT_EMAIL_TO           destinatário (um endereço ou uma lista separada por vírgula); vazio = sem entrega (só
#                                 desenvolvimento: o Alertmanager sobe com um receptor vazio e avisa no log)
#   ZENY_ALERT_EMAIL_FROM         remetente
#   ZENY_ALERT_SMTP_HOST          host:porta do servidor SMTP (ex.: smtp.gmail.com:587)
#   ZENY_ALERT_SMTP_USERNAME      usuário SMTP (vazio = sem autenticação)
#   ZENY_ALERT_SMTP_PASSWORD      senha SMTP (qualquer caractere; só vai para o arquivo)
#   ZENY_ALERT_SMTP_REQUIRE_TLS   true (padrão) ou false (só o harness de teste)
#
# Endereço, host:porta e usuário não aceitam aspas, barra invertida, espaço, quebra de linha, # nem {{ (a configuração
# seria um YAML ou um modelo injetado). A mensagem de recusa nomeia a variável e nunca traz o valor.
set -eu
umask 077

DIR=/run/zeny-alert
PASSWORD_FILE=$DIR/smtp-password
CONFIG=$DIR/alertmanager.yml
NL='
'

fail() {
    echo "alertmanager-entrypoint: $1" >&2
    exit 1
}

# plain <variável> <valor>: recusa o que quebraria o YAML ou o modelo; o valor nunca entra na mensagem.
plain() {
    case $2 in
        *'"'* | *"'"* | *'\'* | *' '* | *'#'* | *'{{'* | *"$NL"*)
            fail "$1 inválida: não pode ter aspas, barra invertida, espaço, quebra de linha, # nem {{"
            ;;
    esac
    # Qualquer outro caractere de controle ou fora do ASCII visível (tab, CR, UTF-8).
    case $2 in
        *[!\!-~]*) fail "$1 inválida: só caracteres ASCII visíveis" ;;
    esac
}

# address <variável> <valor>: um endereço usuario@dominio.
address() {
    plain "$1" "$2"
    case $2 in
        *@*@*) fail "$1 inválida: esperado um endereço usuario@dominio" ;;
        ?*@?*) ;;
        *) fail "$1 inválida: esperado um endereço usuario@dominio" ;;
    esac
}

TO=${ZENY_ALERT_EMAIL_TO:-}
FROM=${ZENY_ALERT_EMAIL_FROM:-}
HOST=${ZENY_ALERT_SMTP_HOST:-}
USERNAME=${ZENY_ALERT_SMTP_USERNAME:-}
PASSWORD=${ZENY_ALERT_SMTP_PASSWORD:-}
REQUIRE_TLS=${ZENY_ALERT_SMTP_REQUIRE_TLS:-true}

[ -d "$DIR" ] && [ -w "$DIR" ] || fail "$DIR precisa existir e ser gravável (tmpfs do compose)"

case $REQUIRE_TLS in
    true | false) ;;
    *) fail "ZENY_ALERT_SMTP_REQUIRE_TLS inválida: use true ou false" ;;
esac

if [ -z "$TO" ]; then
    echo "AVISO: ZENY_ALERT_EMAIL_TO vazio: nenhum alerta será entregue (aceitável só em desenvolvimento; em produção o override exige o destino)." >&2
    cat >"$CONFIG" <<YAML
route:
  receiver: zeny-sem-entrega
receivers:
  - name: zeny-sem-entrega
YAML
else
    # A lista de destinatários, um endereço por vez.
    rest=$TO
    while :; do
        one=${rest%%,*}
        address ZENY_ALERT_EMAIL_TO "$one"
        [ "$one" != "$rest" ] || break
        rest=${rest#*,}
    done
    [ -n "$FROM" ] || fail "ZENY_ALERT_EMAIL_FROM é obrigatória com ZENY_ALERT_EMAIL_TO"
    address ZENY_ALERT_EMAIL_FROM "$FROM"
    [ -n "$HOST" ] || fail "ZENY_ALERT_SMTP_HOST é obrigatória com ZENY_ALERT_EMAIL_TO"
    plain ZENY_ALERT_SMTP_HOST "$HOST"
    case $HOST in *:*) ;; *) fail "ZENY_ALERT_SMTP_HOST inválida: esperado host:porta" ;; esac
    port=${HOST##*:}
    host=${HOST%:*}
    case $host in '' | *[!A-Za-z0-9.-]*) fail "ZENY_ALERT_SMTP_HOST inválida: esperado host:porta (nome ou IPv4)" ;; esac
    case $port in '' | *[!0-9]*) fail "ZENY_ALERT_SMTP_HOST inválida: porta numérica depois dos dois pontos" ;; esac
    [ "${#port}" -le 5 ] && [ "$port" -ge 1 ] && [ "$port" -le 65535 ] ||
        fail "ZENY_ALERT_SMTP_HOST inválida: porta de 1 a 65535"

    auth=
    if [ -n "$USERNAME" ]; then
        plain ZENY_ALERT_SMTP_USERNAME "$USERNAME"
        [ -n "$PASSWORD" ] || fail "ZENY_ALERT_SMTP_PASSWORD é obrigatória com ZENY_ALERT_SMTP_USERNAME"
        # A senha só vai para tmpfs (RAM): num volume ela sobreviveria ao contêiner.
        case $(stat -f -c %T "$DIR") in
            tmpfs | ramfs) ;;
            *) fail "$DIR precisa ser um tmpfs: a senha SMTP não pode ir para um volume" ;;
        esac
        # O Alertmanager apara os espaços das pontas do conteúdo do arquivo (conferido na v0.35.1): avisa, sem o valor.
        case $PASSWORD in
            [[:space:]]* | *[[:space:]]) echo "AVISO: ZENY_ALERT_SMTP_PASSWORD começa ou termina com espaço: o Alertmanager descarta esses espaços ao ler o arquivo; use uma senha sem eles." >&2 ;;
        esac
        # printf %s: byte a byte, sem \n final.
        printf '%s' "$PASSWORD" >"$PASSWORD_FILE"
        chmod 600 "$PASSWORD_FILE"
        auth="  smtp_auth_username: \"$USERNAME\"
  smtp_auth_password_file: \"$PASSWORD_FILE\"
"
    elif [ -n "$PASSWORD" ]; then
        fail "ZENY_ALERT_SMTP_PASSWORD sem ZENY_ALERT_SMTP_USERNAME: defina o usuário"
    fi

    cat >"$CONFIG" <<YAML
global:
  resolve_timeout: 5m
  smtp_smarthost: "$HOST"
  smtp_from: "$FROM"
  smtp_require_tls: $REQUIRE_TLS
${auth}route:
  receiver: zeny-email
  group_by: [alertname]
  group_wait: 30s
  group_interval: 5m
  repeat_interval: 4h
receivers:
  - name: zeny-email
    email_configs:
      - to: "$TO"
        send_resolved: true
        headers:
          Subject: '[Zeny] {{ .Status | toUpper }}: {{ .GroupLabels.alertname }}'
YAML
fi

# A saída do amtool pode citar trechos da configuração (nunca a senha, que fica só no arquivo); mesmo assim só o código conta.
/bin/amtool check-config "$CONFIG" >/dev/null 2>&1 || fail "a configuração gerada não passou no amtool check-config"

unset ZENY_ALERT_EMAIL_TO ZENY_ALERT_EMAIL_FROM ZENY_ALERT_SMTP_HOST ZENY_ALERT_SMTP_USERNAME \
    ZENY_ALERT_SMTP_PASSWORD ZENY_ALERT_SMTP_REQUIRE_TLS PASSWORD

# Uma instância só (sem porta de cluster); o link dos e-mails aponta o nome do serviço na rede do compose.
exec /bin/alertmanager \
    --config.file="$CONFIG" \
    --storage.path=/alertmanager \
    --cluster.listen-address= \
    --web.external-url=http://alertmanager:9093
