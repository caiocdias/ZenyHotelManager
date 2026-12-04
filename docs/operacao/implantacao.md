# Implantação na VPS (produção)

Procedimento de implantação do Zeny Hotel Manager na VPS do hotel (M8 E11, decisão D20 da ARCHITECTURE §2: servidor na nuvem, HTTPS pelo Caddy com Let's Encrypt). O ambiente é o `docker/compose.yaml` mais o override `docker/compose.prod.yaml`, com o `docker/.env` do host como única fonte de segredos. Quem executa é o usuário (ou a sessão, só com autorização explícita). Os comandos rodam na raiz do repositório, na VPS.

Documentos ligados: [`backup-e-restauracao.md`](backup-e-restauracao.md) (destino do backup, imutabilidade, restauração, chaves) e [`checklist-inauguracao-minima.md`](checklist-inauguracao-minima.md) (o que o usuário prepara e o que o sistema não faz em 03/12).

Resumo do que sobe: `proxy` (Caddy, **única** peça com porta publicada: 80/tcp e 443/tcp), `api`, `db` (PostgreSQL 18 com pgBackRest), `storage` (MinIO) e `storage-init`, `backup` e `storage-mirror`, mais `prometheus` e `alertmanager` (alertas por e-mail, sem porta publicada; seção "Alertas"). O `docker/compose.prod.yaml` fixa o profile `prod` da `api` (sem Swagger UI nem `/v3/api-docs`, actuator só com liveness, readiness e prometheus, nenhum provedor falso, FNRH não configurada), a rotação do log do Docker (10 MB × 5 arquivos por serviço) e a tag das imagens (`ZENY_VERSION`).

## Pré-requisitos

- **VPS** com Linux, **pelo menos 4 GB de RAM** e espaço em disco para o banco, os anexos, o `pg_wal` (cresce se o destino do backup cair) e as imagens. Os 4 GB vêm da construção da imagem da `api` na VPS: o Gradle roda com `-Xmx2g` (`GRADLE_OPTS` do `docker/Dockerfile`, o mesmo valor de `org.gradle.jvmargs` no `gradle.properties`), e na atualização ele roda com o `db`, o `storage` e a `api` no ar. Relógio sincronizado (NTP): `timedatectl` mostra `System clock synchronized: yes` (o fuso da VPS não importa; a data operacional usa o fuso do hotel).
- **Docker Engine e Docker Compose v2 2.24.4 ou mais** (o override usa `!override`), instalados pelo repositório oficial do Docker para a distribuição da VPS, conforme <https://docs.docker.com/engine/install/> (no Ubuntu, <https://docs.docker.com/engine/install/ubuntu/>: os pacotes `docker-ce`, `docker-ce-cli`, `containerd.io`, `docker-buildx-plugin` e `docker-compose-plugin`). Confira com `docker version` e `docker compose version`.
- **Ferramentas na VPS:** `git`, `curl`, `jq`, `openssl` e `dig`. No Debian ou Ubuntu: `sudo apt-get install -y git curl jq openssl dnsutils` (o `dig` vem no `dnsutils`, ou `bind9-dnsutils` nas versões novas; no RHEL ou Fedora, `bind-utils`). Sem o `dig`, `getent ahosts <domínio>` ou `host <domínio>` servem para o DNS.
- **`nmap` numa máquina fora da VPS** (a sua), para conferir as portas abertas vistas de fora: `sudo apt-get install -y nmap` (ou o instalador de <https://nmap.org/download>). Sem o `nmap`, teste porta a porta de fora: `nc -vz -w 5 <ip> 5432` (e 8080, 9000) tem de falhar, e `curl -sI http://<domínio>` responder.
- **Domínio com o DNS apontado para a VPS antes de subir** (registro A, e AAAA se a VPS tiver IPv6): sem isso o Let's Encrypt não emite o certificado e o limite de tentativas falhas do provedor pode travar a emissão por um tempo. Confira: `dig +short hotel.exemplo.com.br` (ou `getent ahosts hotel.exemplo.com.br`) devolve o IP da VPS.
- **Firewall do provedor e do host: só 80, 443 e o SSH do usuário** (de preferência o SSH restrito ao IP do usuário). Aviso: o Docker publica portas escrevendo regras próprias no `iptables`, que **contornam o `ufw`**; um `ufw deny` numa porta publicada pelo Docker não a fecha. A barreira real é a composição publicar só 80 e 443 (o `docker/compose.prod.yaml` troca a lista de portas do `proxy` com `!override`, e `api`, `db`, `storage` e o backup não publicam nenhuma). Use o firewall do provedor (grupo de segurança) como segunda camada.
- **Bucket S3 do backup** (repositório do pgBackRest e espelho dos anexos), com versionamento, expiração de 30 dias das versões não correntes e duas credenciais sem `s3:DeleteObjectVersion` (seção "Destino na nuvem (produção)" de `backup-e-restauracao.md`).
- **Cofre de senhas** (fora da VPS) para as chaves e senhas (seção "Chaves fora do servidor" de `backup-e-restauracao.md`).
- **O commit a implantar:** o da `main` com o gate verde. A imagem é construída na instalação (passo 6), a partir dele.

## Instalação

1. **Clone** o repositório na VPS no commit da versão: `git clone <url> zeny && cd zeny && git checkout <commit>`.
2. **Defina `DC`**, a composição de produção, usada por todos os comandos seguintes deste documento. Rode-a na raiz do repositório e **de novo em cada sessão de shell nova** na VPS (atualização, verificação, rollback):

   ```bash
   DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"
   ```

3. **Crie o `.env`** a partir do modelo, com modo 600 desde a criação, e preencha-o (cada segredo tem o comando `openssl` no cabeçalho do modelo; domínio, e-mail, `ZENY_VERSION` os dados do bucket e o destino dos alertas são seus):

   ```bash
   install -m 600 docker/.env.prod.example docker/.env
   # edite docker/.env: ZENY_DOMAIN, ZENY_ACME_EMAIL, ZENY_VERSION, ZENY_BACKUP_S3_*/ZENY_BACKUP_FILES_* do provedor
   # e as ZENY_ALERT_* (seção "Alertas", abaixo);
   # depois gere os segredos com os comandos do cabeçalho do modelo
   ```

   O banco tem três papéis, com nomes e senhas diferentes: o superusuário `ZENY_DB_ADMIN_*` (só `db`, `backup` e restauração), o dono dos schemas `ZENY_DB_MIGRATION_*` (só o serviço `migrate`) e o papel da aplicação `ZENY_DB_*` (só a `api`); o pré-voo recusa nomes repetidos. O `migrate` usa a mesma imagem da `api` (`zeny-hotel-manager:${ZENY_VERSION}`), construída ou carregada na VPS como ela (sem `pull`). Um volume de banco criado antes dessa separação não migra: na VPS de ensaio, sem dado real, recrie o banco (README, "Banco de dados").

   **Copie as chaves e senhas para o cofre agora** (`ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS`, as senhas dos três papéis do banco e as credenciais do bucket). O `.env` nunca vai ao Git; não o cole em chat, issue ou e-mail.
4. **Rode a conferência prévia:** `docker/prod/preflight.sh docker/.env`. Ela lê o arquivo sem executá-lo, não imprime valores e recusa (saída 1, uma linha por problema) modo diferente de 600, variável obrigatória faltando (inclusive o destino dos alertas, `ZENY_ALERT_*`), `ZENY_ALERT_SMTP_REQUIRE_TLS` diferente de `true`, segredo de desenvolvimento ou com menos de 16 caracteres, `ZENY_TLS_ISSUER` diferente de `acme`, `COMPOSE_PROFILES` com `backup-target-local`, destino do backup de teste, `ZENY_BACKUP_S3_CA_FILE` definida e qualquer `ZENY_PAYMENTS_*`/`ZENY_FNRH_*`. **Só siga com saída 0.** Os avisos (`AVISO`) merecem leitura (senha do admin preenchida, staging, porta 9000, credencial do espelho igual à do repositório).
5. **Valide a composição sem imprimir valores:** `$DC config -q` (sai 0 e nada na tela; o `config` sem `-q` imprime segredos, não o use).
6. **Construa as imagens.** A composição usa `zeny-hotel-manager:<ZENY_VERSION>` (a `api`, `docker/Dockerfile`) e `zeny-postgres:<ZENY_VERSION>` (o `db`, o `backup`, `docker/postgres/Dockerfile`), construídas do commit em que o clone está. Duas formas:
   - **Na própria VPS** (a mais simples; o build da `api` compila o projeto e leva alguns minutos e os 4 GB de RAM dos pré-requisitos): `$DC build`. Ele lê o `ZENY_VERSION` do `docker/.env`.
   - **Na sua máquina**, mandando as imagens prontas, no mesmo commit e com o mesmo `ZENY_VERSION` no shell (sem precisar de um `.env` de produção lá):

     ```bash
     git checkout <commit>
     docker build -f docker/Dockerfile -t "zeny-hotel-manager:$ZENY_VERSION" .
     docker build -t "zeny-postgres:$ZENY_VERSION" docker/postgres
     docker save "zeny-hotel-manager:$ZENY_VERSION" "zeny-postgres:$ZENY_VERSION" | gzip > "$HOME/zeny-$ZENY_VERSION.tar.gz"
     ```

     O arquivo fica **fora do clone** (aqui, no `$HOME`), dos dois lados: dentro dele, o `git status --short` da atualização e do rollback deixaria de sair vazio. Envie-o à VPS (`scp "$HOME/zeny-$ZENY_VERSION.tar.gz" <usuário>@<vps>:`, que grava no `$HOME` de lá) e rode lá `gunzip -c "$HOME/zeny-$ZENY_VERSION.tar.gz" | docker load`. Guarde o arquivo: ele serve ao rollback.
   - **Registre o commit de cada versão** (`git rev-parse HEAD` no momento do build) junto da tag: é o que a atualização e o rollback precisam saber.
7. **Primeiro `up` com o staging do Let's Encrypt**, para testar o DNS e a emissão sem gastar o limite do provedor. Acrescente ao `docker/.env` a linha `ZENY_ACME_CA=https://acme-staging-v02.api.letsencrypt.org/directory` e suba. O `--no-build` garante que sobem as imagens do passo 6: com uma tag ausente, o `up` falha em vez de construir outra imagem por conta própria.

   ```bash
   $DC up -d --no-build
   $DC ps
   $DC logs --tail 50 proxy   # procure "certificate obtained successfully"
   ```

   Com o staging, o navegador e o `curl` recusam o certificado (a CA de staging não é confiável): o teste é só ver o proxy obter o certificado. Se falhar, veja o DNS, o firewall (80 e 443 abertos de fora) e o e-mail; **não repita o `up` em laço**. Falhas seguidas contam no limite do Let's Encrypt.
8. **Produção:** apague a linha `ZENY_ACME_CA` do `.env` (o padrão é o Let's Encrypt de produção), rode `preflight.sh` de novo (o aviso de staging some) e recrie o proxy para pedir o certificado verdadeiro: `$DC up -d --no-build --force-recreate proxy`. O Caddy guarda os certificados por emissor no volume `proxy-data`, então o de staging não atrapalha o de produção, e a renovação é automática (confira o `logs proxy`: `certificate obtained successfully` com o emissor de produção; o `curl -sI https://<domínio>` agora passa sem `-k`).
9. **Confirme que só 80 e 443 estão publicadas:** `$DC ps --format '{{.Name}} {{.Ports}}'`: só o `proxy` mostra portas (`0.0.0.0:80->80/tcp` e `0.0.0.0:443->443/tcp`). De outra máquina, `nmap -Pn -p 1-10000 <ip>` mostra só 80 e 443 (e o SSH, se na faixa); sem `nmap`, o teste com `nc` dos pré-requisitos.

## Primeiro boot

No primeiro boot (banco sem usuários) a `api` cria o administrador inicial com `ZENY_ADMIN_LOGIN` e `ZENY_ADMIN_PASSWORD` (12 a 128 caracteres), com o `migrate` aplicando as migrações antes (a `api` só sobe depois que ele sai com código 0). Se o `up` falhou nesse ponto, a causa está em `$DC logs api`.

1. **Troque a senha do administrador imediatamente.** O primeiro login volta com `passwordChangeRequired: true`; a senha só vale para trocar. O front desktop faz isso no primeiro login; pela linha de comando, na VPS ou na sua máquina (`bash`, `curl` 7.55 ou mais e `jq`):

   ```bash
   BASE=https://hotel.exemplo.com.br
   read -rs -p 'Senha inicial do admin: ' ZENY_OLD_PASSWORD; echo        # a ZENY_ADMIN_PASSWORD do docker/.env
   read -rs -p 'Senha nova (12 a 128 caracteres): ' ZENY_NEW_PASSWORD; echo
   export ZENY_OLD_PASSWORD ZENY_NEW_PASSWORD
   # login (o "admin" é o ZENY_ADMIN_LOGIN do docker/.env); recusado, nada mais é enviado
   if login=$(jq -n '{login: "admin", password: env.ZENY_OLD_PASSWORD, device: {id: "implantacao-vps", name: "Implantação na VPS"}}' \
       | curl -fsS --max-time 30 -H 'Content-Type: application/json' --data-binary @- "$BASE/api/v1/auth/login"); then
       jq '.passwordChangeRequired' <<<"$login"                               # true
       # troca da senha com o accessToken do login
       jq -n '{currentPassword: env.ZENY_OLD_PASSWORD, newPassword: env.ZENY_NEW_PASSWORD}' \
           | curl -fsS --max-time 30 -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' \
               -H @<(jq -r '"Authorization: Bearer " + .accessToken' <<<"$login") \
               --data-binary @- "$BASE/api/v1/auth/password"                   # 204
       # refresh: o access token novo já vem sem a pendência; depois, sai da sessão
       renewed=$(jq '{refreshToken}' <<<"$login" \
           | curl -fsS --max-time 30 -H 'Content-Type: application/json' --data-binary @- "$BASE/api/v1/auth/refresh")
       jq '.passwordChangeRequired' <<<"$renewed"                             # false
       curl -fsS --max-time 30 -o /dev/null -w '%{http_code}\n' -X POST \
           -H @<(jq -r '"Authorization: Bearer " + .accessToken' <<<"$renewed") "$BASE/api/v1/auth/logout"   # 204
   else
       echo 'login recusado: confira a senha inicial antes de tentar de novo (falhas seguidas bloqueiam a conta)' >&2
   fi
   unset ZENY_OLD_PASSWORD ZENY_NEW_PASSWORD login renewed
   ```

   As senhas são lidas por `read -rs` (sem eco e fora do histórico do shell) e vão no corpo pela entrada padrão do `curl` (`--data-binary @-`); o token vai no cabeçalho por um arquivo do próprio shell (`-H @<(…)`). Nenhuma senha nem token aparece em argumento de processo. Os campos são os do contrato (`LoginRequest`, `ChangePasswordRequest`, `RefreshRequest` e `TokenResponse` em `api/openapi.yaml`). Um `curl: (22) ... 401` no login é senha errada (falhas seguidas bloqueiam a conta por um tempo); na troca, um 400 é senha nova fora de 12 a 128 caracteres e um 422 é senha nova igual à atual.
2. **Apague `ZENY_ADMIN_PASSWORD` do `docker/.env`** (`sed -i 's|^ZENY_ADMIN_PASSWORD=.*|ZENY_ADMIN_PASSWORD=|' docker/.env`) e **registre a senha nova no cofre**. Depois do primeiro boot a variável é ignorada, mas deixá-la no arquivo é um segredo à toa (o `preflight.sh` avisa enquanto ela estiver preenchida); a `api` só deixa de ter a variável no ambiente quando for recriada, na próxima atualização.
3. Cadastre os usuários reais pelas telas (front desktop) e **desative ou troque o uso do `admin`** conforme a política do hotel.

## Smoke test

O `docker/prod/smoke-test.sh` confere, contra a URL pública e com a verificação do certificado sempre ligada: `http://` redireciona para `https://`, a readiness responde 200 com `{"status":"UP"}`, o cabeçalho HSTS, o login (200 com `accessToken`), o evento SSE `ready` em até 10 s e o heartbeat (até 25 s) pelo proxy, o logout (204), e que `/swagger-ui.html`, `/swagger-ui/index.html`, `/v3/api-docs`, `/actuator/prometheus`, `/actuator/health`, `/actuator/env` e `/actuator/heapdump` **não** respondem 200. Roda **depois da troca da senha do admin**, com um usuário que não precise trocá-la:

```bash
read -rs ZENY_SMOKE_PASSWORD && export ZENY_SMOKE_PASSWORD
ZENY_SMOKE_LOGIN=admin docker/prod/smoke-test.sh https://hotel.exemplo.com.br
```

Saída: uma linha `ok` ou `FALHA` por item, sem token nem senha; sai 0 só se tudo deu `ok`. Rode-o logo depois do certificado de produção e depois de cada atualização. A mesma composição, contra a CA interna do Caddy num projeto Compose próprio (sem tocar nas portas do host), é exercitada pelo `docker/prod/run-tls-test.sh` (precisa de Docker e leva alguns minutos; é o teste que a E11 usou, com o override `docker/prod/compose.tls-local.yaml`). Ele deixa duas imagens locais de cache, `zeny-hotel-manager:tls-test` e `zeny-postgres:tls-test`; remova-as quando não precisar mais: `docker image rm zeny-hotel-manager:tls-test zeny-postgres:tls-test`.

## Primeira cópia do backup

Antes de abrir o hotel, confira que a primeira cópia chegou ao **bucket real** (a E10 provou o fluxo com um destino simulado; aqui se confere o destino de verdade):

1. **Banco (pgBackRest).** O `backup` cria o *stanza* e a primeira base completa na subida (alguns minutos). Confira:

   ```bash
   DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"   # o mesmo da Instalação, passo 2
   $DC exec backup pgbackrest --stanza=zeny check     # sai 0
   $DC exec backup pgbackrest --stanza=zeny info      # "full backup" com timestamp stop recente e "wal archive min/max"
   ```

   No console do provedor, o bucket de backup tem `pgbackrest/backup/zeny/` e `pgbackrest/archive/zeny/` com objetos. Erro de endpoint, de estilo de URI (`ZENY_BACKUP_S3_URI_STYLE`: `path` ou `host`, conforme o provedor), de região ou de credencial aparece no `check` e em `$DC logs db backup` (o pgBackRest não registra segredos).
2. **Espelho dos anexos.** `$DC logs --tail 20 storage-mirror` sem `RECUSA` nem erro repetido; envie um anexo pequeno pelo sistema (ou pelo `POST /api/v1/files`) e confira que o objeto aparece no **bucket de espelho** (`ZENY_BACKUP_FILES_BUCKET`) em segundos. A contagem do espelho contra o banco está em "Verificação do backup" de `backup-e-restauracao.md`.
3. **Imutabilidade.** Com a credencial do pgBackRest (num cliente `mc` ou `aws` à parte, nunca no servidor), confirme que apagar uma **versão** de objeto e alterar a política ou o ciclo de vida do bucket são negados (seção "Destino na nuvem (produção)").
4. **Idade da última cópia.** Os alertas `zeny-backup` (seção "Alertas") avisam base completa velha, WAL parado e coletor mudo; **toda semana**, o responsável ainda confere o `pgbackrest info` (base completa com `timestamp stop` de menos de 25 h) e o `pg_stat_archiver` (WAL arquivado há minutos), como na seção "Verificação do backup (alertas e conferência semanal)" de `backup-e-restauracao.md`.
5. **Restauração.** Rode `docker/backup/run-backup-test.sh <workdir fora do repositório> <porta>` **na VPS antes de abrir** (~10 min, num projeto Compose próprio, com o destino simulado dele; confirma a imagem e o fluxo de restauração no servidor real), e agende a restauração com dados reais (`backup-e-restauracao.md`, "Periodicidade do teste de restauração").

## Depois do ensaio geral: limpar o banco e a data operacional da abertura

O ensaio geral roda na própria VPS, com hóspedes, reservas, contas e anexos de teste. Antes da abertura real, o banco e os anexos são **recriados do zero**, e o backup passa a ir para buckets novos. Faça isto **no dia da abertura** (motivo no passo 5).

**Aviso: os passos 1 e 2 apagam tudo do servidor**: hóspedes, reservas, contas, caixa, usuários, configuração do hotel, trilha de auditoria e anexos. Não há volta pelo servidor; o que foi do ensaio fica só nos buckets do backup do ensaio (passo 3). Não faça isto depois de começar a operar de verdade.

1. **Pare tudo, sem apagar os certificados.** `$DC down` (**sem `-v`**: o `-v` apagaria também o `proxy-data`, com os certificados do Let's Encrypt, e o novo pedido gastaria o limite do provedor).
2. **Apague os volumes do banco e dos anexos** (o projeto Compose se chama `zeny`, `name:` do `docker/compose.yaml`):

   ```bash
   docker volume ls --filter name=zeny_             # zeny_db-data, zeny_storage-data, zeny_proxy-data, ...
   docker volume rm zeny_db-data zeny_storage-data  # APAGA o banco e os anexos do ensaio
   ```

   Os demais volumes (`zeny_proxy-data`, `zeny_proxy-config`, `zeny_db-socket` e, se existir, `zeny_backup-target-certs`, que só o destino de teste usa) ficam.
3. **Aponte o backup para dois buckets novos.** O repositório do pgBackRest e o espelho dos anexos guardam o ensaio, e não servem ao banco novo:
   - O banco recriado tem outro *system identifier*, e o *stanza* `zeny` que já existe no repositório recusa: o `stanza-create` e o `check` do `backup` falham (o log repete `preparo falhou ... nova tentativa em 60 s`) e o `archive-push` do `db` também, com o WAL acumulando no `pg_wal`.
   - O espelho, com o `storage` novo vazio e o bucket de espelho cheio, recusa o `--remove` (`RECUSA` no log) e mantém os anexos do ensaio como correntes.
   - O caminho do repositório no bucket é fixo (`PGBACKREST_REPO1_PATH: /pgbackrest` e `PGBACKREST_STANZA: zeny`, no `docker/compose.yaml` e no `docker/backup/compose.restore.yaml`); o que o `docker/.env` muda é o bucket. Crie no provedor **dois buckets novos** com a mesma configuração dos primeiros (versionamento, expiração das versões não correntes em 30 dias; `backup-e-restauracao.md`, "Destino na nuvem (produção)"), dê às duas credenciais as mesmas permissões sobre os buckets novos (ainda sem `s3:DeleteObjectVersion`) e troque no `docker/.env` `ZENY_BACKUP_S3_BUCKET` e `ZENY_BACKUP_FILES_BUCKET` pelos nomes novos. A `ZENY_BACKUP_CIPHER_PASS` pode continuar a mesma (já está no cofre).
   - Os buckets do ensaio: as credenciais do servidor não apagam versões (é a imutabilidade do backup), então limpá-los é ação sua, no console do provedor, com a conta dona e fora da VPS, quando não precisar mais deles.
4. **Primeiro boot de novo.** O banco novo não tem usuários, e a `api` só sobe com o administrador inicial: preencha de novo `ZENY_ADMIN_PASSWORD` no `docker/.env` (o comando `openssl` do cabeçalho do `docker/.env.prod.example`), rode `docker/prod/preflight.sh docker/.env` (saída 0; o aviso da senha do admin é esperado agora) e `$DC up -d --no-build`. O Flyway aplica as migrações no banco vazio, a `api` cria o administrador e o hotel, e o `storage-init` cria o bucket dos anexos. Depois siga, na ordem: "Primeiro boot" (trocar a senha do admin e apagar `ZENY_ADMIN_PASSWORD` do `.env`), "Smoke test" e "Primeira cópia do backup" (itens 1 a 3, agora nos buckets novos).
5. **Data operacional da abertura.** O hotel nasce no primeiro boot com a data operacional igual a **hoje no fuso do hotel** (`America/Sao_Paulo`), e a data só avança pelo fechamento do dia (RN-01). O fechamento automático roda a cada minuto e fecha a data quando vence o `endOfDayTime` das configurações operacionais do hotel (padrão 03:00; antes de 12:00 é a madrugada seguinte), até 24 h depois do vencimento (`zeny.endofday.trigger.catch-up-window: PT24H` no `application.yaml`). Por isso o banco é recriado **no dia da abertura**: recriado na véspera, o hotel nasce com a data da véspera, e o fechamento automático das 03:00 teria de fechar um dia vazio antes da abertura. Antes do primeiro check-in, confira com qualquer usuário (aqui, o admin com a senha nova):

   ```bash
   BASE=https://hotel.exemplo.com.br
   read -rs -p 'Senha do admin: ' ZENY_ADMIN_SECRET; echo; export ZENY_ADMIN_SECRET
   if login=$(jq -n '{login: "admin", password: env.ZENY_ADMIN_SECRET, device: {id: "implantacao-vps", name: "Implantação na VPS"}}' \
       | curl -fsS --max-time 30 -H 'Content-Type: application/json' --data-binary @- "$BASE/api/v1/auth/login"); then
       curl -fsS --max-time 30 -H @<(jq -r '"Authorization: Bearer " + .accessToken' <<<"$login") \
           "$BASE/api/v1/hotel/business-date" | jq .                          # {"businessDate": "<hoje>", "timezone": "America/Sao_Paulo"}
       curl -fsS --max-time 30 -o /dev/null -w '%{http_code}\n' -X POST \
           -H @<(jq -r '"Authorization: Bearer " + .accessToken' <<<"$login") "$BASE/api/v1/auth/logout"   # 204
   else
       echo 'login recusado: confira a senha antes de tentar de novo' >&2
   fi
   unset ZENY_ADMIN_SECRET login
   ```

   O `businessDate` tem de ser o dia da abertura. **Se vier a véspera, não lance nada antes de fechá-la.** Depois do `endOfDayTime`, o fechamento automático a fecha em até 1 min (com a `api` no ar): confira de novo. Para fechar já, rode o fechamento manual da véspera pelo front ou por `POST /api/v1/end-of-day/runs`, com o corpo `{"businessDate": "<véspera>"}` e um `Idempotency-Key` (o admin tem `endofday.runs.execute`). A resposta traz `status` `COMPLETED`; `RUNNING` quer dizer que o fechamento continua, e você acompanha por `GET /api/v1/end-of-day/runs/{id}`; `FAILED` mostra nas `steps` a etapa que falhou. Depois, confira o `businessDate` de novo. Aviso: o fechamento de um hotel recém-criado e vazio não foi exercitado antes da inauguração. Se ele falhar, o caminho conhecido é recriar o banco no próprio dia: os passos 1 a 4, de novo com dois buckets novos, porque o banco recriado tem outro *system identifier*.
6. **Cadastros de novo.** O banco novo só tem o administrador e o hotel com os padrões: o cadastro do hotel, as UHs, as tarifas, os usuários e as impressoras feitos no ensaio precisam ser refeitos pelo front antes de abrir.

## Atualização

Cada versão nova é uma tag nova em `ZENY_VERSION`, construída do commit da `main` com o gate verde. **Antes de atualizar, o backup:**

1. **Backup antes.** Faça uma base completa agora e confira: `$DC exec backup pgbackrest --stanza=zeny --type=full backup` (ou espere a base diária, se a última tem menos de 24 h e o `check` passa) e `info`. Anote o commit e a tag em uso (o ponto de rollback) e o horário.
2. **Migrações só aditivas.** As migrações da versão nova rodam no passo 4 **antes** de a `api` ser trocada, num `migrate` avulso com a imagem nova e o dono dos schemas (`ZENY_DB_MIGRATION_*`), enquanto a `api` anterior continua no ar. A `api` não recebe essas credenciais e só confere, em modo `validate`, que não há migração pendente; a anterior tolera a migração mais nova já aplicada. Por isso toda versão que vá a produção tem migração **só aditiva** (colunas e tabelas novas, nunca remover ou renomear o que a versão anterior usa): a imagem anterior tem de continuar funcionando sobre o banco migrado (é o que torna o rollback possível). Migração destrutiva exige duas versões e decisão explícita.

   **Do ensaio de antes da E14 para a E14:** um banco criado por uma versão anterior à E14 não tem o dono dos schemas separado do superusuário, e o `migrate` recusa um dono superusuário. Essa passagem não é uma atualização: recrie o banco (seção "Depois do ensaio geral", passos 1 a 4, ou o README, "Banco de dados") e suba a versão nova como numa instalação.
3. **Traga o commit novo e construa as imagens dele.** A imagem, o `Caddyfile.prod`, o `routes.caddy` e os scripts que a composição monta do checkout (`docker/backup/backup-entrypoint.sh`, `docker/backup/mirror-entrypoint.sh`, `docker/storage/init-storage.sh`, `docker/postgres/initdb/`, `docker/prometheus/prometheus.yml`, `docker/prometheus/alerts.yaml` e `docker/alertmanager/alertmanager-entrypoint.sh`) têm de ser do **mesmo commit**: por isso o checkout vem antes do build e do `up`.

   ```bash
   git fetch origin
   git checkout <commit>            # o da main com o gate verde
   git status --short               # vazio: nenhuma mudança local (o docker/.env é ignorado; os .tar.gz ficam fora do clone)
   git rev-parse HEAD               # registre o commit com a tag nova
   ```

   **Mude `ZENY_VERSION` no `docker/.env`** para a tag nova, rode `docker/prod/preflight.sh docker/.env` e construa as imagens com a tag nova (Instalação, passo 6: `$DC build` na VPS, ou `docker load` do arquivo construído na sua máquina no mesmo commit).
4. **Migre primeiro, com a `api` anterior no ar:** rode o `migrate` da tag nova sozinho, sobre o `db` em execução, e só siga com saída 0:

   ```bash
   $DC run --rm --no-deps migrate; echo "saída do migrate: $?"
   ```

   O `--no-deps` não recria nem reinicia o `db`, e a `api` anterior segue atendendo enquanto ele roda. Com saída diferente de 0, **pare aqui**: nenhum container foi trocado, a versão anterior continua no ar e o erro está na saída do comando (sem a senha). Cada migração roda na sua transação: as que passaram antes da que falhou ficam aplicadas e, aditivas, a `api` anterior as tolera. Volte `ZENY_VERSION` e o checkout para a versão anterior (Rollback, passo 1) e investigue. Não pule para o `up -d` com o `migrate` falhando: o Compose recria a `api` com a tag nova antes de esperar o `migrate`, e a `api` nova não sobe, sem a anterior no lugar.

   **Suba a versão nova:** `$DC up -d --no-build` (o `migrate` roda de novo e não acha nada pendente; com `--no-build`, uma tag que não foi construída faz o `up` falhar em vez de construir outra imagem; recria só o que mudou; o `db` e o `backup`, que usam a imagem `zeny-postgres`, também recriam: o `db` reinicia com uma pequena parada). **Logo depois**, recrie os serviços que só montam arquivos do checkout: `$DC up -d --no-build --force-recreate proxy storage-mirror storage-init prometheus alertmanager`. O Compose não recria um serviço cuja configuração não mudou (ele não olha o conteúdo dos arquivos montados), e o bind mount de um arquivo único fica preso ao inode antigo depois do `git checkout`, que grava o arquivo novo em outro inode. Sem a recriação, o `proxy` seguiria com o `Caddyfile.prod` e o `routes.caddy` antigos, o `storage-mirror` com o `mirror-entrypoint.sh` antigo o `storage-init` (de uso único e idempotente: roda de novo) com o `init-storage.sh` antigo, e o `prometheus` e o `alertmanager` com as regras, a configuração e o entrypoint antigos. A `api`, o `db` e o `backup` já foram recriados pela troca da tag; o `proxy` fica alguns segundos fora. Acompanhe: `$DC logs -f --tail 50 api` até a readiness, e `docker/prod/smoke-test.sh` (seção acima).
5. **Verificação pós-implantação** (próxima seção). Se falhar: rollback.

Evite atualizar com o hotel em operação (recepção e PDV ficam sem o servidor por alguns minutos; os apps com modo offline seguem).

## Verificação

Depois de qualquer subida (primeira ou atualização):

- `$DC ps -a`: o `migrate` terminou com `Exited (0)` (`$DC logs migrate` mostra `Migrações aplicadas: N`); `docker inspect` da `api` sem nenhuma variável `ZENY_DB_MIGRATION_*` (`docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' <contêiner da api> | grep -c ZENY_DB_MIGRATION` dá `0`); `api`, `db`, `storage`, `proxy`, `backup`, `storage-mirror`, `prometheus` e `alertmanager` em execução (`running`) e `healthy` onde há healthcheck; `storage-init` terminou com saída 0.
- Alertas: os alvos `api` e `backup` do Prometheus estão `up`:

  ```bash
  $DC exec prometheus wget -qO- http://localhost:9090/api/v1/targets | jq -r '.data.activeTargets[] | "\(.labels.job) \(.health)"'
  ```

  A saída tem as linhas `api up` e `backup up` (o nome do job é o do `docker/prometheus/prometheus.yml`). O envio de verdade se prova com o alerta de teste da seção "Alertas".
- Readiness por HTTPS: `curl -fsS https://hotel.exemplo.com.br/actuator/health/readiness` devolve `{"status":"UP"}`; `/actuator/prometheus` devolve 404 pelo proxy; `/swagger-ui.html` e `/v3/api-docs` não devolvem 200.
- `docker/prod/smoke-test.sh` com `ok` em todos os itens.
- A versão certa no ar: `curl -fsS https://hotel.exemplo.com.br/api/v1/meta/version`.
- URL de anexo sensível em `https://`: envie um anexo sensível de teste (por exemplo, a foto do documento de um hóspede de teste) e peça a URL de download pelo front ou por `GET /api/v1/files/{id}/download-url`. O campo `url` tem de começar por `https://hotel.exemplo.com.br/api/v1/files/`. Começando por `http://`, a `api` não está aceitando os cabeçalhos do proxy (`server.forward-headers-strategy: native` do profile `prod`, ARCHITECTURE §15); o anexo comum aponta direto para o armazenamento, pelo `ZENY_STORAGE_PUBLIC_ENDPOINT`, e não serve de prova. Confira na primeira subida (ou no ensaio geral) e depois de cada atualização.
- Backup: `pgbackrest check` com saída 0, idade da última base completa e do último WAL (seção "Primeira cópia do backup", item 4) e o espelho sem erro repetido.
- Logs sem a query string: depois de uma busca de hóspede por nome, o log de acesso do proxy (JSON) não pode ter `?` no `request.uri`; o resultado esperado é `0`:

  ```bash
  $DC logs --no-log-prefix proxy | jq -Rn '[inputs | fromjson? | select((.request.uri? // "") | contains("?"))] | length'
  ```
- Disco: `df -h` da VPS e `$DC exec db du -sh /var/lib/postgresql/18/docker/pg_wal` (crescendo sem parar = destino do backup fora do ar).

## Rollback

Voltar de versão **não muda dados** e só funciona porque as migrações são aditivas: a `api` da versão anterior, em modo `validate`, confere o histórico e tolera uma migração mais nova já aplicada, e o `migrate` da versão anterior não desfaz nada (não há migração de volta).

**Não volte para uma tag anterior à E14** num banco criado com os três papéis (superusuário, dono dos schemas e papel da aplicação): a composição dessas versões supõe que o dono dos schemas (`ZENY_DB_MIGRATION_*`) é o superusuário do cluster: entrega à `api` a senha dele, migra na partida dela e faz o backup (`PGBACKREST_PG1_USER`) com ele, que agora não é superusuário. Esse caminho não foi testado. O rollback vale entre versões da E14 em diante; para uma anterior, o caminho é o backup de antes da troca (passo 3).



1. **Volte o checkout para o commit registrado da versão anterior** (o do passo 1 da atualização), para o `Caddyfile.prod`, o `routes.caddy` e os scripts montados voltarem junto com a imagem, e volte `ZENY_VERSION` no `docker/.env` para a tag anterior:

   ```bash
   git fetch origin                 # só se o commit anterior não estiver no clone
   git checkout <commit anterior>
   git status --short               # vazio
   docker image ls 'zeny-*'         # as imagens com a tag anterior ainda estão no host?
   ```

2. `$DC up -d --no-build` (recria `api`, `db` e `backup` com a tag anterior) e, logo depois, `$DC up -d --no-build --force-recreate proxy storage-mirror storage-init prometheus alertmanager`, para o `Caddyfile.prod`, o `routes.caddy` e os scripts do commit anterior valerem (o motivo está no passo 4 da atualização); depois, a verificação. **Nunca sem o `--no-build`:** com a tag ausente do host, o `up -d` sozinho constrói uma imagem nova a partir da árvore atual e a rotula com a tag antiga, e o "rollback" subiria outro código com o nome da versão anterior. Com o `--no-build`, a tag ausente faz o `up` falhar (o Compose tenta baixar a imagem de um registro e não a acha). Nesse caso, reconstrua a partir do commit registrado, já no checkout do passo 1 (`$DC build`), ou `docker load` o arquivo guardado daquela versão (Instalação, passo 6), confira com `docker image ls 'zeny-*'` e repita o `$DC up -d --no-build`.
3. Se a versão nova **gravou dados que a anterior não entende** ou o banco foi danificado, o caminho é o backup: restauração em ponto no tempo logo antes da atualização (`backup-e-restauracao.md`, "Restauração em ponto no tempo"), com o `T` anotado no passo 1 da atualização. Isso perde o que foi gravado depois de `T`.
4. Registre o motivo do rollback e o commit.

## Retenção dos logs

Os logs dos contêineres ficam no driver `json-file` do Docker, com rotação por serviço (`max-size: 10m`, `max-file: 5`, no `docker/compose.prod.yaml`): no máximo 50 MB por serviço no disco da VPS, os mais antigos descartados. Para guardar mais tempo, o usuário exporta os logs (por exemplo, `$DC logs --since 24h > arquivo` num cron) ou usa um coletor próprio; o log de acesso não traz a query string (só método, caminho e status), então não carrega dado pessoal da busca. O banco **não** é log: ele tem o backup.

## Alertas

O `prometheus` raspa a `api` (`/actuator/prometheus`) e o `backup` (`backup:9188`, o coletor de métricas do backup) a cada 30 s e avalia `docker/prometheus/alerts.yaml`; o `alertmanager` entrega por **e-mail (SMTP)**. Nenhum dos dois publica porta, e a `api` não alcança o Alertmanager. O destino é obrigatório: o `docker/compose.prod.yaml` não sobe sem as cinco variáveis abaixo, e o pré-voo as confere.

1. **Configure o destino no `docker/.env`** (use uma conta de envio só para isso). Exemplo com o Gmail (verificação em duas etapas ligada e uma **senha de app** de 16 letras, criada na conta Google):

   ```bash
   ZENY_ALERT_EMAIL_TO=dono@exemplo.com.br,gerente@exemplo.com.br
   ZENY_ALERT_EMAIL_FROM=alertas.hotel@gmail.com
   ZENY_ALERT_SMTP_HOST=smtp.gmail.com:587
   ZENY_ALERT_SMTP_USERNAME=alertas.hotel@gmail.com
   ZENY_ALERT_SMTP_PASSWORD='abcdefghijklmnop'
   ZENY_ALERT_SMTP_REQUIRE_TLS=true
   ```

   - A senha vai **entre aspas simples**: o Compose interpreta `$` no `.env`, e as aspas simples a deixam como está (`$`, `"`, `\`, `:` e espaço chegam inteiros ao Alertmanager). O Alertmanager **apara os espaços das pontas** da senha (o entrypoint avisa no log); uma senha que começa ou termina com espaço não funciona.
   - `ZENY_ALERT_EMAIL_TO` aceita uma lista separada por vírgula, **sem espaço depois da vírgula**.
   - `ZENY_ALERT_SMTP_REQUIRE_TLS` fica `true` (o override de produção o fixa, e o pré-voo recusa outro valor).
   - A senha SMTP é um segredo: vai ao cofre com os demais (Instalação, passo 3), nunca a chat, issue ou e-mail. Ela existe no `.env`, num arquivo de modo 600 num tmpfs do contêiner e no ambiente do contêiner do Alertmanager criado pelo Compose (por isso aparece em `docker inspect` e em `docker compose config` sem `-q`); nunca na configuração gerada nem nos logs. Não cole a saída desses dois comandos em chat, issue ou e-mail (use `docker compose config -q` para só validar).
2. **Rode o pré-voo e suba:** `docker/prod/preflight.sh docker/.env` e `$DC up -d --no-build alertmanager prometheus` (na primeira instalação, o `up -d` completo já os sobe).
3. **Envie o alerta de teste** e **confira a caixa de entrada** de cada destinatário. Esse e-mail é a **única prova** de que a autenticação SMTP funciona (nenhum teste automático fala com o servidor real):

   ```bash
   $DC exec alertmanager amtool alert add ZenyAlertTest severity=warning \
       --annotation='summary="Alerta de teste do Zeny"' --alertmanager.url=http://localhost:9093
   ```

   O e-mail chega em alguns minutos (o Alertmanager agrupa por 30 s). Procure também na caixa de spam. Se não chegar: `$DC logs --tail 50 alertmanager` (o erro de autenticação ou de conexão aparece sem a senha); confira a senha de app, o host:porta e o `ZENY_ALERT_EMAIL_FROM`.
4. **Manutenção (silêncio).** Antes de uma parada planejada (atualização, restauração, troca do destino do backup), silencie os alertas pelo tempo necessário, e **confira que o silêncio expirou** depois:

   ```bash
   $DC exec alertmanager amtool silence add alertname=~".+" --duration=2h --comment="manutenção: <motivo>" \
       --author="<seu nome>" --alertmanager.url=http://localhost:9093
   $DC exec alertmanager amtool silence query --alertmanager.url=http://localhost:9093
   # restauração antecipada: amtool silence expire <id> (o id vem do query)
   ```

   Sem o silêncio, uma atualização com `api` fora do ar manda `ZenyApiDown`. Depois da manutenção, o alerta que seguir de pé é real.
5. **Ver o Prometheus e o Alertmanager sem porta pública.** Pelo `exec` (alertas ativos, alvos e regras):

   ```bash
   $DC exec prometheus wget -qO- http://localhost:9090/api/v1/alerts
   $DC exec prometheus wget -qO- http://localhost:9090/api/v1/rules | jq -r '.data.groups[].rules[] | "\(.name) \(.health)"'
   $DC exec alertmanager amtool alert query --alertmanager.url=http://localhost:9093
   ```

   Para a interface web, um túnel SSH até o contêiner (sem abrir porta na VPS): `ssh -L 9090:<ip do contêiner prometheus>:9090 usuario@vps`, com o IP de `docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' <contêiner>`; o mesmo vale para o Alertmanager na 9093.

Os alertas são os do grupo `zeny-backup` (base completa velha ou ausente, arquivamento do WAL falhando ou parado, métricas do backup paradas ou com a coleta falhando) e os da `api` (`ZenyApiDown`, outbox, fechamento do dia, expurgo dos dados sensíveis da FNRH). Nenhum leva dado pessoal: só contagens, durações e nomes técnicos.

## Expurgo dos dados sensíveis da FNRH

A raça/cor, a deficiência e a descrição do gênero do hóspede (RN-19) são apagadas 30 dias depois do fim da última estadia (Q-07), salvo estadia em curso e submissão da FNRH ainda por enviar (a retenção por falha termina 30 dias depois do prazo). Um job semanal (`guests-sensitive-data-purge`, primeira execução 15 minutos depois do boot) faz isso. Ele **nasce em `SIMULATE` em produção**: roda, grava na trilha só as contagens e **não apaga nada** até o usuário ligar o `PURGE`. A variável é `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` (`OFF`, `SIMULATE` ou `PURGE`); sem ela, o `docker/compose.prod.yaml` passa `SIMULATE`.

1. **Dê a permissão a quem fará a revisão.** A permissão é `guests.purge.simulate` (só escopo `ALL`, sugerida ao modelo Gerente). O Administrador a recebe sozinho na subida da `api`. Uma role já criada a partir do modelo Gerente a recebe na subida só se ainda não foi editada; **uma role editada (ou criada à mão) não a recebe**: acrescente-a por `PUT /api/v1/roles/{id}` (ou pela tela de papéis) antes de pedir a simulação.
2. **Simule pela API:** `GET /api/v1/guests/sensitive-data-purge/simulation`, como usuário com essa permissão. A resposta traz `asOf`, `configuredMode`, `retentionDays`, `fnrhHoldCapDays` e as contagens por titular: `wouldPurge` (inclui `wouldPurgePastCap`), `notDue`, `heldInHouse`, `heldFnrhBlocking`, `heldFnrhCapped`. Nada é escrito nos perfis; a consulta fica na trilha (`guests.sensitive-data-purge.simulate`, com o usuário e as contagens) e **não** move as métricas do job.
3. **Leia a execução semanal da trilha:** cada execução do job grava uma entrada `guests.sensitive-data-purge.run` (sem usuário: é o sistema), com o modo e as contagens, sem id nem dado de hóspede (`GET /api/v1/audit-entries?from=<data>`, com a permissão de auditoria; procure `action` igual a essa). Em `SIMULATE`, `purged` é o que **seria** apagado.
4. **Revise as contagens.** `wouldPurge` é o que sairia. Perfis anteriores à coluna `sensitive_data_recorded_at` usam a data de criação como referência: ao ligar o `PURGE`, os com mais de 30 dias saem na primeira execução. `heldFnrhBlocking` e `heldFnrhCapped` pedem a pendência da FNRH resolvida (`GET /api/v1/fnrh/submissions`); com a integração da FNRH **não configurada** (o caso de 03/12), nenhuma submissão retém o expurgo. Os alertas `ZenyGuestSensitiveDataPurgeHeldByFnrh` (retido por submissão da FNRH há 1 hora) e `ZenyGuestSensitiveDataPurgedPastCap` (expurgado depois do teto, com a FNRH ainda pendente) avisam em operação.

   Os alertas do expurgo (grupo `zeny-guests`; as métricas são do job semanal e valem `NaN` antes da primeira execução e com o modo `OFF`, sem alerta):
   - `ZenyGuestSensitiveDataPurgeFailed` (`zeny_guests_sensitive_data_purge_failed > 0`): titulares que falharam na última execução e seguem com o dado. Veja os logs da `api` (só a classe do erro) e a entrada `guests.sensitive-data-purge.run`; a próxima execução tenta de novo.
   - `ZenyGuestSensitiveDataPurgeNotRunning` (`zeny_guests_sensitive_data_purge_last_run`, em segundos epoch, com mais de 8 dias): o job não conclui uma execução há mais que o intervalo semanal mais um dia. Veja os logs da `api` e a trava `guests-sensitive-data-purge` do ShedLock.
   - `ZenyGuestSensitiveDataPurgedPastCap` (`zeny_guests_sensitive_data_purge_past_cap > 0`): titulares expurgados depois do teto da retenção, com a submissão da FNRH ainda pendente. Quando dispara, confira a pendência em `GET /api/v1/fnrh/submissions`. **O gauge guarda o valor da última execução, então o alerta fica disparado por até 7 dias e some sozinho na execução semanal seguinte** (que zera a contagem se nenhum titular novo passar do teto); não há o que "resolver" para ele sumir, só conferir a pendência.
   - `ZenyGuestSensitiveDataPurgeHeldByFnrh`: retenção pela FNRH por mais de 1 hora (resolva a pendência).
5. **Ligue.** No `docker/.env` do host, defina `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=PURGE` e recrie a `api`: `$DC up -d --no-build api` (com o `$DC` da "Atualização"). O apagamento é irreversível no banco (o backup guarda o dado até vencer: `backup-e-restauracao.md`, "Expurgo").
6. **Volte a `SIMULATE`** pelo mesmo caminho (`ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=SIMULATE` e recriar a `api`) se algo estiver errado; o que já foi apagado não volta. Para parar o job de vez, `OFF`.

## Monitor externo

O Alertmanager roda **dentro** da VPS: se a VPS inteira cai, ou se o próprio caminho do alerta quebra, ninguém é avisado. O usuário mantém por isso um **monitor externo simples**, **fora da VPS** (se a VPS cai, um monitor dentro dela cai junto), que faz pelo menos:

- **Readiness via HTTPS**, a cada 1 a 5 minutos: `curl -fsS --max-time 10 https://hotel.exemplo.com.br/actuator/health/readiness` com resposta `{"status":"UP"}`. Serve qualquer serviço de monitoramento de URL (inclusive os gratuitos) com alerta por e-mail ou mensagem. É o que cobre a VPS inteira fora do ar.
- **Idade da última cópia**, uma vez por dia, rodando **na VPS** (cron do host) e avisando por um serviço de "heartbeat" externo (o aviso vem da falta do sinal): só envia o sinal se a última base completa tem menos de 26 h.

  ```bash
  cd <raiz do repositório>
  ts=$(docker compose -f docker/compose.yaml -f docker/compose.prod.yaml exec -T backup \
      pgbackrest --stanza=zeny info --output=json | jq '.[0].backup | map(select(.type=="full")) | last | .timestamp.stop')
  [ -n "$ts" ] && [ "$ts" != null ] && [ $(( $(date +%s) - ts )) -lt 93600 ] && curl -fsS --max-time 10 <url-do-heartbeat> >/dev/null
  ```

- **Caminho do alerta** (heartbeat, no mesmo cron): só envia o sinal se o Prometheus e o Alertmanager respondem prontos e o Alertmanager não falhou ao notificar. Sem o sinal, o serviço externo avisa.

  ```bash
  DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"
  $DC exec -T prometheus wget -qO- http://localhost:9090/-/ready >/dev/null \
    && $DC exec -T alertmanager wget -qO- http://localhost:9093/-/ready >/dev/null \
    && [ "$($DC exec -T alertmanager wget -qO- http://localhost:9093/metrics | awk '/^alertmanager_notifications_failed_total/ {s+=$2} END {print s+0}')" -le "$(cat /var/tmp/zeny-notif-failed 2>/dev/null || echo 0)" ] \
    && curl -fsS --max-time 10 <url-do-heartbeat-do-alerta> >/dev/null
  # guarda o contador atual para a próxima rodada (o "sem aumento" compara com o da rodada anterior; o `-le` faz o
  # reinício do Alertmanager, que zera o contador, contar como "sem aumento" em vez de disparar um falso alarme; falhas
  # logo depois de um reinício só aparecem quando o contador passa do valor guardado, então o alerta de teste mensal
  # continua sendo a prova de que a entrega funciona)
  $DC exec -T alertmanager wget -qO- http://localhost:9093/metrics | awk '/^alertmanager_notifications_failed_total/ {s+=$2} END {print s+0}' >/var/tmp/zeny-notif-failed
  ```

- **Alerta de teste mensal:** no primeiro dia do mês, repita o comando de alerta de teste (seção "Alertas", passo 3) e confira que o e-mail chegou. Um e-mail que não chega é o único sinal de senha de app revogada ou conta bloqueada.
- Opcional: espaço em disco da VPS (alerta acima de 80%).

Esse monitor cobre o que o Alertmanager não cobre: a VPS inteira fora do ar e o caminho do alerta quebrado.

## Pix do Itaú (depois da homologação, M7 E36)

O adaptador `ITAU` (M7 E09, ADR 0028) já vai na imagem, desligado: o boot cria a linha dele em `payments.provider_settings`, sem credencial, e ele não chama nada. Para ligá-lo em produção, **só depois da homologação (M7 E36)** e do gate do M7:

1. **Certificado de cliente.** Gere no portal do Itaú o certificado do mTLS da aplicação; guarde o certificado e a chave privada (PEM) no cofre e, na VPS, em `/opt/zeny/secrets/itau_pix_certificate.pem` e `/opt/zeny/secrets/itau_pix_private_key.pem`, dono `root`, modo 600, fora do repositório.
2. **Docker secrets.** Num override local (não versionado), declare os dois arquivos como `secrets` do Compose e monte-os na `api` (`/run/secrets/itau_pix_certificate` e `/run/secrets/itau_pix_private_key`), com as variáveis `SPRING_SSL_BUNDLE_PEM_ITAU_KEYSTORE_CERTIFICATE=file:/run/secrets/itau_pix_certificate` e `SPRING_SSL_BUNDLE_PEM_ITAU_KEYSTORE_PRIVATEKEY=file:/run/secrets/itau_pix_private_key`.
3. **Escolha do PSP e cadência.** `ZENY_PAYMENTS_PIXPROVIDER=ITAU`, `ZENY_PAYMENTS_PIX_MINCHECKDELAY=PT10S` e `ZENY_PAYMENTS_PIX_CHECKS_INTERVAL=PT10S`. **Hoje o `docker/prod/preflight.sh` recusa qualquer `ZENY_PAYMENTS_*`** (recorte de inauguração): a liberação dessas três variáveis no `preflight.sh` entra com a etapa que levar o Pix integrado à produção.
4. **Credencial e ambiente.** Com a `api` recriada, `PUT /api/v1/payment-providers/ITAU/settings` com o `clientId`, o segredo, `environment: PRODUCTION` e `enabled: true` (permissão `payments.settings.manage`). Não gere segredo de webhook: o Itaú não usa o webhook do servidor (`422`).
5. **Conferência.** `GET /api/v1/payment-providers/ITAU/status` e uma cobrança de valor baixo paga e devolvida. Falha de token aparece como `UNAUTHORIZED` (credencial) e falha de TLS como `UNAVAILABLE` no registro de integração e no status; nenhum dos dois leva texto do Itaú.

Na troca do certificado (vencimento), substitua os dois arquivos e recrie a `api`.

## Contingência de internet (4G da recepção)

Com o servidor na nuvem, a queda da internet do hotel para a recepção e o PDV (ARCHITECTURE §15.2); os apps operacionais com modo offline (governança, manutenção) seguem e sincronizam na volta. A contingência é um **4G de reserva**: um roteador com chip de dados (ou o celular do responsável em roteador/hotspot) já testado com o endereço do sistema, para a recepção e o PDV continuarem. Teste antes de abrir: troque a recepção para o 4G e abra o sistema. Na falta dos dois, a recepção anota à mão (ficha de papel) e lança depois; o servidor não cai por isso.

## Chaves fora do servidor

As chaves e senhas (`ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS`, as credenciais do bucket e as senhas dos papéis do banco) têm de existir **também fora da VPS**: um servidor perdido leva o `.env` junto, e sem elas o backup não restaura. O procedimento (cofre, cópia offline, quando atualizar) está na seção "Chaves fora do servidor" de [`backup-e-restauracao.md`](backup-e-restauracao.md). Confira a cópia a cada teste de restauração.

## Risco aceito do recorte de inauguração

Por decisão de prazo (2026-11-27), a inauguração de 03/12 vai sem a etapa E15 do M8, que entra logo depois:

- **E15:** não há re-cifragem na rotação de chaves; uma chave de cifragem comprometida não sai do anel sem perder dado. Compensação: a chave está só no `.env` do host e no cofre do usuário.

Esse risco fica aberto até a etapa ser concluída.
