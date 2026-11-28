# Implantação na VPS (produção)

Procedimento de implantação do Zeny Hotel Manager na VPS do hotel (M8 E11, decisão D20 da ARCHITECTURE §2: servidor na nuvem, HTTPS pelo Caddy com Let's Encrypt). O ambiente é o `docker/compose.yaml` mais o override `docker/compose.prod.yaml`, com o `docker/.env` do host como única fonte de segredos. Quem executa é o usuário (ou a sessão, só com autorização explícita). Os comandos rodam na raiz do repositório, na VPS.

Documentos ligados: [`backup-e-restauracao.md`](backup-e-restauracao.md) (destino do backup, imutabilidade, restauração, chaves) e [`checklist-inauguracao-minima.md`](checklist-inauguracao-minima.md) (o que o usuário prepara e o que o sistema não faz em 03/12).

Resumo do que sobe: `proxy` (Caddy, **única** peça com porta publicada: 80/tcp e 443/tcp), `api`, `db` (PostgreSQL 18 com pgBackRest), `storage` (MinIO) e `storage-init`, `backup` e `storage-mirror`. O `docker/compose.prod.yaml` fixa o profile `prod` da `api` (sem Swagger UI nem `/v3/api-docs`, actuator só com liveness, readiness e prometheus, nenhum provedor falso, FNRH não configurada), a rotação do log do Docker (10 MB × 5 arquivos por serviço) e a tag das imagens (`ZENY_VERSION`).

## Pré-requisitos

- **VPS** com Linux, Docker Engine e Docker Compose v2 **2.24.4 ou mais** (o override usa `!override`; confira com `docker compose version`), `git`, `curl`, `jq` e `openssl`. Espaço em disco para o banco, os anexos, o `pg_wal` (cresce se o destino do backup cair) e as imagens.
- **Domínio com o DNS apontado para a VPS antes de subir** (registro A, e AAAA se a VPS tiver IPv6): sem isso o Let's Encrypt não emite o certificado e o limite de tentativas falhas do provedor pode travar a emissão por um tempo. Confira: `dig +short hotel.exemplo.com.br` devolve o IP da VPS.
- **Firewall do provedor e do host: só 80, 443 e o SSH do usuário** (de preferência o SSH restrito ao IP do usuário). Aviso: o Docker publica portas escrevendo regras próprias no `iptables`, que **contornam o `ufw`**; um `ufw deny` numa porta publicada pelo Docker não a fecha. A barreira real é a composição publicar só 80 e 443 (o `docker/compose.prod.yaml` troca a lista de portas do `proxy` com `!override`, e `api`, `db`, `storage` e o backup não publicam nenhuma). Use o firewall do provedor (grupo de segurança) como segunda camada.
- **Bucket S3 do backup** (repositório do pgBackRest e espelho dos anexos), com versionamento, expiração de 30 dias das versões não correntes e duas credenciais sem `s3:DeleteObjectVersion` (seção "Destino na nuvem (produção)" de `backup-e-restauracao.md`).
- **Cofre de senhas** (fora da VPS) para as chaves e senhas (seção "Chaves fora do servidor" de `backup-e-restauracao.md`).
- **Onde se faz o build das imagens.** A composição usa as imagens `zeny-hotel-manager:<ZENY_VERSION>` (a `api`, `docker/Dockerfile`) e `zeny-postgres:<ZENY_VERSION>` (o `db`, o `backup`, `docker/postgres/Dockerfile`), construídas a partir do commit que se vai implantar (a `main` com o gate verde). Duas formas:
  - **Na própria VPS** (a mais simples; o build da `api` compila o projeto e leva alguns minutos e memória): `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml build`.
  - **Na sua máquina**, mandando as imagens prontas: com o mesmo `ZENY_VERSION` no ambiente, `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml build` e `docker save zeny-hotel-manager:$ZENY_VERSION zeny-postgres:$ZENY_VERSION | gzip > zeny-$ZENY_VERSION.tar.gz`; envie o arquivo à VPS (`scp`) e rode lá `gunzip -c zeny-$ZENY_VERSION.tar.gz | docker load`. Nesse caso, suba depois com `up -d --no-build`.
  - Registre o commit de cada versão (`git rev-parse HEAD` no momento do build): é o que o rollback precisa saber.

## Instalação

1. **Clone** o repositório na VPS no commit da versão: `git clone <url> zeny && cd zeny && git checkout <commit>`.
2. **Crie o `.env`** a partir do modelo, com modo 600 desde a criação, e preencha-o (cada segredo tem o comando `openssl` no cabeçalho do modelo; domínio, e-mail, `ZENY_VERSION` e os dados do bucket são seus):

   ```bash
   install -m 600 docker/.env.prod.example docker/.env
   # edite docker/.env: ZENY_DOMAIN, ZENY_ACME_EMAIL, ZENY_VERSION e ZENY_BACKUP_S3_*/ZENY_BACKUP_FILES_* do provedor;
   # depois gere os segredos com os comandos do cabeçalho do modelo
   ```

   **Copie as chaves e senhas para o cofre agora** (`ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS` e as credenciais do bucket). O `.env` nunca vai ao Git; não o cole em chat, issue ou e-mail.
3. **Rode a conferência prévia:** `docker/prod/preflight.sh docker/.env`. Ela lê o arquivo sem executá-lo, não imprime valores e recusa (saída 1, uma linha por problema) modo diferente de 600, variável obrigatória faltando, segredo de desenvolvimento ou com menos de 16 caracteres, `ZENY_TLS_ISSUER` diferente de `acme`, `COMPOSE_PROFILES` com `backup-target-local`, destino do backup de teste, `ZENY_BACKUP_S3_CA_FILE` definida e qualquer `ZENY_PAYMENTS_*`/`ZENY_FNRH_*`. **Só siga com saída 0.** Os avisos (`AVISO`) merecem leitura (senha do admin preenchida, staging, porta 9000, credencial do espelho igual à do repositório).
4. **Valide a composição sem imprimir valores:** `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml config -q` (sai 0 e nada na tela; o `config` sem `-q` imprime segredos, não o use).
5. **Primeiro `up` com o staging do Let's Encrypt**, para testar o DNS e a emissão sem gastar o limite do provedor. Acrescente ao `docker/.env` a linha `ZENY_ACME_CA=https://acme-staging-v02.api.letsencrypt.org/directory` e suba:

   ```bash
   docker compose -f docker/compose.yaml -f docker/compose.prod.yaml up -d      # (--no-build se as imagens vieram por docker load)
   docker compose -f docker/compose.yaml -f docker/compose.prod.yaml ps
   docker compose -f docker/compose.yaml -f docker/compose.prod.yaml logs --tail 50 proxy   # procure "certificate obtained successfully"
   ```

   Com o staging, o navegador e o `curl` recusam o certificado (a CA de staging não é confiável): o teste é só ver o proxy obter o certificado. Se falhar, veja o DNS, o firewall (80 e 443 abertos de fora) e o e-mail; **não repita o `up` em laço**. Falhas seguidas contam no limite do Let's Encrypt.
6. **Produção:** apague a linha `ZENY_ACME_CA` do `.env` (o padrão é o Let's Encrypt de produção), rode `preflight.sh` de novo (o aviso de staging some) e recrie o proxy para pedir o certificado verdadeiro: `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml up -d --force-recreate proxy`. O Caddy guarda os certificados por emissor no volume `proxy-data`, então o de staging não atrapalha o de produção, e a renovação é automática (confira o `logs proxy`: `certificate obtained successfully` com o emissor de produção; o `curl -sI https://<domínio>` agora passa sem `-k`).
7. **Confirme que só 80 e 443 estão publicadas:** `docker compose -f docker/compose.yaml -f docker/compose.prod.yaml ps --format '{{.Name}} {{.Ports}}'`: só o `proxy` mostra portas (`0.0.0.0:80->80/tcp` e `0.0.0.0:443->443/tcp`). De outra máquina, `nmap -Pn -p 1-10000 <ip>` mostra só 80 e 443 (e o SSH, se na faixa).

## Primeiro boot

No primeiro boot (banco sem usuários) a `api` cria o administrador inicial com `ZENY_ADMIN_LOGIN` e `ZENY_ADMIN_PASSWORD` (12 a 128 caracteres), com o Flyway aplicando as migrações antes. Se o `up` falhou nesse ponto, a causa está em `docker compose ... logs api`.

1. **Troque a senha do administrador imediatamente.** O primeiro login volta com `passwordChangeRequired: true`; a senha só vale para trocar:
   - `POST https://<domínio>/api/v1/auth/login` com `login`, `password` e `device` (`id` e `name`) devolve o `accessToken`; depois `POST /api/v1/auth/password` (com `Authorization: Bearer …`) define a senha nova e `POST /api/v1/auth/refresh` renova os tokens (o front desktop faz isso no primeiro login).
   - Não coloque a senha em argumento de processo nem no histórico do shell (leia-a de uma variável com `read -rs`).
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
   DC="docker compose -f docker/compose.yaml -f docker/compose.prod.yaml"
   $DC exec backup pgbackrest --stanza=zeny check     # sai 0
   $DC exec backup pgbackrest --stanza=zeny info      # "full backup" com timestamp stop recente e "wal archive min/max"
   ```

   No console do provedor, o bucket de backup tem `pgbackrest/backup/zeny/` e `pgbackrest/archive/zeny/` com objetos. Erro de endpoint, de estilo de URI (`ZENY_BACKUP_S3_URI_STYLE`: `path` ou `host`, conforme o provedor), de região ou de credencial aparece no `check` e em `$DC logs db backup` (o pgBackRest não registra segredos).
2. **Espelho dos anexos.** `$DC logs --tail 20 storage-mirror` sem `RECUSA` nem erro repetido; envie um anexo pequeno pelo sistema (ou pelo `POST /api/v1/files`) e confira que o objeto aparece no **bucket de espelho** (`ZENY_BACKUP_FILES_BUCKET`) em segundos. A contagem do espelho contra o banco está em "Verificação do backup" de `backup-e-restauracao.md`.
3. **Imutabilidade.** Com a credencial do pgBackRest (num cliente `mc` ou `aws` à parte, nunca no servidor), confirme que apagar uma **versão** de objeto e alterar a política ou o ciclo de vida do bucket são negados (seção "Destino na nuvem (produção)").
4. **Idade da última cópia na verificação diária.** Todo dia, o responsável confere o `pgbackrest info` (base completa com `timestamp stop` de menos de 25 h) e o `pg_stat_archiver` (WAL arquivado há minutos), como na seção "Verificação do backup (diária, manual, até a E18)" de `backup-e-restauracao.md`. Até a E18 não há alerta: é a pessoa, ou o monitor externo abaixo.
5. **Restauração.** Rode `docker/backup/run-backup-test.sh <workdir fora do repositório> <porta>` **na VPS antes de abrir** (~10 min, num projeto Compose próprio, com o destino simulado dele; confirma a imagem e o fluxo de restauração no servidor real), e agende a restauração com dados reais (`backup-e-restauracao.md`, "Periodicidade do teste de restauração").

## Atualização

Cada versão nova é uma tag nova em `ZENY_VERSION`, construída do commit da `main` com o gate verde. **Antes de atualizar, o backup:**

1. **Backup antes.** Faça uma base completa agora e confira: `$DC exec backup pgbackrest --stanza=zeny --type=full backup` (ou espere a base diária, se a última tem menos de 24 h e o `check` passa) e `info`. Anote o commit e a tag em uso (o ponto de rollback) e o horário.
2. **Migrações só aditivas.** Até a E14 a `api` aplica as migrações Flyway ao subir, com as credenciais do dono dos schemas (`ZENY_DB_MIGRATION_*`). Por isso toda versão que vá a produção tem migração **só aditiva** (colunas e tabelas novas, nunca remover ou renomear o que a versão anterior usa): a imagem anterior tem de continuar funcionando sobre o banco migrado (é o que torna o rollback possível). Migração destrutiva exige duas versões e decisão explícita.
3. **Construa as imagens** (seção "Pré-requisitos") com o `ZENY_VERSION` novo e **mude a tag no `.env`**. Rode `docker/prod/preflight.sh docker/.env`.
4. **Suba a versão nova:** `$DC up -d` (recria só o que mudou; o `db` e o `backup`, que usam a imagem `zeny-postgres`, também recriam: o `db` reinicia com uma pequena parada). Acompanhe: `$DC logs -f --tail 50 api` até a readiness, e `docker/prod/smoke-test.sh` (seção acima).
5. **Verificação pós-implantação** (próxima seção). Se falhar: rollback.

Evite atualizar com o hotel em operação (recepção e PDV ficam sem o servidor por alguns minutos; os apps com modo offline seguem).

## Verificação

Depois de qualquer subida (primeira ou atualização):

- `$DC ps`: `api`, `db`, `storage`, `proxy`, `backup` e `storage-mirror` em execução e `healthy` onde há healthcheck; `storage-init` terminou com saída 0.
- Readiness por HTTPS: `curl -fsS https://hotel.exemplo.com.br/actuator/health/readiness` devolve `{"status":"UP"}`; `/actuator/prometheus` devolve 404 pelo proxy; `/swagger-ui.html` e `/v3/api-docs` não devolvem 200.
- `docker/prod/smoke-test.sh` com `ok` em todos os itens.
- A versão certa no ar: `curl -fsS https://hotel.exemplo.com.br/api/v1/meta/version`.
- Backup: `pgbackrest check` com saída 0, idade da última base completa e do último WAL (seção "Primeira cópia do backup", item 4) e o espelho sem erro repetido.
- Logs sem a query string: depois de uma busca de hóspede por nome, o log de acesso do proxy (JSON) não pode ter `?` no `request.uri`; o resultado esperado é `0`:

  ```bash
  $DC logs --no-log-prefix proxy | jq -Rn '[inputs | fromjson? | select((.request.uri? // "") | contains("?"))] | length'
  ```
- Disco: `df -h` da VPS e `$DC exec db du -sh /var/lib/postgresql/18/docker/pg_wal` (crescendo sem parar = destino do backup fora do ar).

## Rollback

Voltar de versão **não muda dados** e só funciona porque as migrações são aditivas:

1. Volte `ZENY_VERSION` no `docker/.env` para a tag anterior (as imagens anteriores ficam no host enquanto você não as remover: `docker image ls 'zeny-*'`; se já foram apagadas, reconstrua do commit registrado ou `docker load` o arquivo guardado).
2. `$DC up -d` (recria `api`, `db` e `backup` com a tag anterior), depois a verificação.
3. Se a versão nova **gravou dados que a anterior não entende** ou o banco foi danificado, o caminho é o backup: restauração em ponto no tempo logo antes da atualização (`backup-e-restauracao.md`, "Restauração em ponto no tempo"), com o `T` anotado no passo 1 da atualização. Isso perde o que foi gravado depois de `T`.
4. Registre o motivo do rollback e o commit.

## Retenção dos logs

Os logs dos contêineres ficam no driver `json-file` do Docker, com rotação por serviço (`max-size: 10m`, `max-file: 5`, no `docker/compose.prod.yaml`): no máximo 50 MB por serviço no disco da VPS, os mais antigos descartados. Para guardar mais tempo, o usuário exporta os logs (por exemplo, `$DC logs --since 24h > arquivo` num cron) ou usa um coletor próprio; o log de acesso não traz a query string (só método, caminho e status), então não carrega dado pessoal da busca. O banco **não** é log: ele tem o backup.

## Monitor externo

Até a E18 (alertas entregues) nada avisa uma pessoa quando algo cai. O usuário mantém um **monitor externo simples**, **fora da VPS** (se a VPS cai, um monitor dentro dela cai junto), que faz pelo menos:

- **Readiness via HTTPS**, a cada 1 a 5 minutos: `curl -fsS --max-time 10 https://hotel.exemplo.com.br/actuator/health/readiness` com resposta `{"status":"UP"}`. Serve qualquer serviço de monitoramento de URL (inclusive os gratuitos) com alerta por e-mail ou mensagem.
- **Idade da última cópia**, uma vez por dia, rodando **na VPS** (cron do host) e avisando por um serviço de "heartbeat" externo (o aviso vem da falta do sinal): só envia o sinal se a última base completa tem menos de 26 h.

  ```bash
  cd <raiz do repositório>
  ts=$(docker compose -f docker/compose.yaml -f docker/compose.prod.yaml exec -T backup \
      pgbackrest --stanza=zeny info --output=json | jq '.[0].backup | map(select(.type=="full")) | last | .timestamp.stop')
  [ -n "$ts" ] && [ "$ts" != null ] && [ $(( $(date +%s) - ts )) -lt 93600 ] && curl -fsS --max-time 10 <url-do-heartbeat> >/dev/null
  ```

- Opcional: espaço em disco da VPS (alerta acima de 80%).

Esse monitor é a **compensação do risco aceito** (abaixo); ele some quando a E18 entrar.

## Contingência de internet (4G da recepção)

Com o servidor na nuvem, a queda da internet do hotel para a recepção e o PDV (ARCHITECTURE §15.2); os apps operacionais com modo offline (governança, manutenção) seguem e sincronizam na volta. A contingência é um **4G de reserva**: um roteador com chip de dados (ou o celular do responsável em roteador/hotspot) já testado com o endereço do sistema, para a recepção e o PDV continuarem. Teste antes de abrir: troque a recepção para o 4G e abra o sistema. Na falta dos dois, a recepção anota à mão (ficha de papel) e lança depois; o servidor não cai por isso.

## Chaves fora do servidor

As chaves e senhas (`ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS`, as credenciais do bucket e as senhas dos papéis do banco) têm de existir **também fora da VPS**: um servidor perdido leva o `.env` junto, e sem elas o backup não restaura. O procedimento (cofre, cópia offline, quando atualizar) está na seção "Chaves fora do servidor" de [`backup-e-restauracao.md`](backup-e-restauracao.md). Confira a cópia a cada teste de restauração.

## Risco aceito do recorte de inauguração

Por decisão de prazo (2026-11-27), a inauguração de 03/12 vai sem as etapas E14, E15 e E18 do M8, que entram logo depois:

- **E14:** a `api` ainda recebe as credenciais de migração (`ZENY_DB_MIGRATION_*`), do dono dos schemas; quem comprometer a `api` tem esse acesso ao banco. Compensação: a `api` não publica porta, o firewall só abre 80 e 443 e a imagem roda como usuário não-root.
- **E15:** não há re-cifragem na rotação de chaves; uma chave de cifragem comprometida não sai do anel sem perder dado. Compensação: a chave está só no `.env` do host e no cofre do usuário.
- **E18:** nenhum alerta é entregue a uma pessoa. Compensação: o monitor externo acima e a verificação diária do backup.

Esses riscos ficam abertos até as três etapas serem concluídas.
