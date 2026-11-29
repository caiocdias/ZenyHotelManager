# Checklist mínimo de inauguração (03/12/2026)

Checklist da inauguração do hotel com o Zeny Hotel Manager em produção (M8 E11, recorte de inauguração de 2026-11-27, D20). É a base do `docs/operacao/checklist-inauguracao.md` completo, que a E13 do M8 entrega depois. Duas listas: o que o **usuário** prepara e faz, e o que o **sistema não faz** em 03/12 (para ninguém esperar o que não existe). O procedimento técnico está em [`implantacao.md`](implantacao.md) e o do backup em [`backup-e-restauracao.md`](backup-e-restauracao.md).

## O que o usuário faz

Marque cada item; os de provisionamento ficam prontos **antes** de qui 03/12, e a implantação começa às 12:00 (a build entregue pelo desenvolvimento).

**Infraestrutura (até 02/12)**

- [ ] **Provisionar a VPS** (Linux com Docker e Compose v2 ≥ 2.24.4, acesso SSH só do usuário) e abrir no firewall do provedor só 80, 443 e o SSH (`implantacao.md`, "Pré-requisitos").
- [ ] **Domínio e DNS:** registrar o domínio do hotel e apontá-lo para o IP da VPS **antes** do primeiro `up` (o Let's Encrypt só emite com o DNS certo); conferir com `dig +short`.
- [ ] **Buckets de backup** no S3 da nuvem: um para o repositório do pgBackRest e um para o espelho dos anexos, **ambos com versionamento** e expiração das versões não correntes em 30 dias; **duas credenciais** (pgBackRest e espelho), sem `s3:DeleteObjectVersion`, `s3:PutBucketVersioning`, `s3:PutLifecycleConfiguration` nem `s3:PutBucketPolicy` (`backup-e-restauracao.md`, "Destino na nuvem (produção)"). Anotar o endpoint, a região e o estilo de URI (`path` ou `host`) do provedor.
- [ ] **Cofre de senhas fora da VPS** e cópia offline para as chaves e senhas (`ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS`, as credenciais do bucket): sem elas o backup não restaura.
- [ ] **Conta de e-mail de envio dos alertas** (por exemplo, o Gmail com verificação em duas etapas e senha de app) e os endereços que recebem: as `ZENY_ALERT_*` do `docker/.env` (`implantacao.md`, "Alertas").
- [ ] **Monitor externo** da readiness por HTTPS, da idade da última cópia e do caminho do alerta (`implantacao.md`, "Monitor externo"): cobre a VPS inteira fora do ar e o Alertmanager quebrado.
- [ ] **4G de reserva** para a recepção e o PDV, testado (`implantacao.md`, "Contingência de internet").

**Implantação (03/12, a partir das 12:00)**

- [ ] `docker/.env` do modelo de produção, `docker/prod/preflight.sh docker/.env` com saída 0, primeiro `up` com o staging do Let's Encrypt e depois com o de produção (`implantacao.md`, "Instalação").
- [ ] Migrações fora da `api`: `$DC ps -a` mostra o `migrate` como `Exited (0)` e a `api` `healthy`; `docker inspect` da `api` (`.Config.Env`) não tem nenhuma variável `ZENY_DB_MIGRATION_*` nem `ZENY_DB_ADMIN_*` e mostra `ZENY_FLYWAY_MODE=validate` ("Verificação").
- [ ] **Atualização** depois do ensaio (correção ou build nova): `$DC run --rm --no-deps migrate` com a tag nova, com a `api` anterior no ar, e só com saída 0 o `$DC up -d --no-build`; com saída diferente de 0, a versão anterior continua no ar e nada é trocado (`implantacao.md`, "Atualização", passo 4). Um banco do ensaio criado antes da E14 não se atualiza: recrie-o (`implantacao.md`, "Atualização", passo 2). Rollback só para tag da E14 em diante (`implantacao.md`, "Rollback").
- [ ] Primeiro boot: **trocar a senha do administrador**, apagar `ZENY_ADMIN_PASSWORD` do `.env` e guardar a senha nova no cofre ("Primeiro boot").
- [ ] `docker/prod/smoke-test.sh` contra a VPS, com todos os itens `ok` ("Smoke test").
- [ ] **Alerta de teste recebido no destino real:** o comando de alerta de teste de `implantacao.md` ("Alertas", passo 3) e o e-mail na caixa de entrada de cada destinatário (é a única prova da autenticação SMTP); os alvos `api` e `backup` do Prometheus `up`.
- [ ] **Expurgo dos dados sensíveis da FNRH em `SIMULATE`:** `docker inspect` da `api` mostra `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=SIMULATE`; revisar a simulação (`GET /api/v1/guests/sensitive-data-purge/simulation`) antes de ligar o `PURGE` (`implantacao.md`, "Expurgo dos dados sensíveis da FNRH").
- [ ] Primeira cópia no **bucket real** (`pgbackrest check` e `info`, objeto de teste no espelho, negação da exclusão de versão) e `docker/backup/run-backup-test.sh` na VPS antes de abrir ("Primeira cópia do backup").

**Dados do hotel (pelas telas do front)**

- [ ] **Taxa de serviço padrão:** o hotel **nasce com a taxa de serviço em 0%**, e o código de A&B não tem percentual próprio. Se o hotel cobra, o administrador define o percentual em `PUT /api/v1/hotel/tax-settings` (campo `serviceChargeRate`, com `If-Match`; permissão `hotel.settings.manage`) antes do primeiro consumo de A&B, ou ela não será cobrada. Conferir com `GET /api/v1/hotel/tax-settings`.
- [ ] **JDK 25 nos PCs do hotel** (o cliente desktop precisa dele) e o aplicativo do front instalado e apontando para o domínio do hotel.
- [ ] **Cadastur** do hotel e **credencial da FNRH (Q-12)**: obter junto ao órgão; a credencial só será usada quando a integração da FNRH for configurada (ela **não** está configurada em 03/12, ver a segunda lista).
- [ ] **NFS-e:** emitir pelo **portal da prefeitura** (o módulo fiscal ainda não existe) e lançar no controle do hotel.
- [ ] Cadastrar usuários, papéis, UHs, tarifas e demais dados reais pelas telas, validar no Windows com o roteiro de inauguração do front e fazer o ensaio geral.

## O que o sistema não faz em 03/12

Nada disto é falha: o recorte de 2026-11-27 deixou para depois da inauguração (as etapas seguem no roadmap do M8, com prazo próprio). Planeje a operação sem eles.

- **Restaurante e PDV** (comandas, produção, impressões de cozinha): entram depois; em 03/12 o consumo de A&B é lançado como o hotel já faz fora do sistema.
- **Channel manager e distribuição:** as reservas **entram à mão na recepção** (captação manual até o fornecedor da Q-05); não há importação nem envio de disponibilidade.
- **Pagamento integrado (Pix e cartão):** o pagamento é **só o registro manual**; nenhum provedor está ativo (o `prod` recusa provedor falso e as chaves `ZENY_PAYMENTS_*` ficam fora do `.env`).
- **NFS-e e NFC-e:** não são emitidas pelo sistema (NFS-e pelo portal da prefeitura).
- **FNRH integrada:** **não configurada em 03/12**; as submissões ficam paradas como "sem integração configurada" (as pendências são agrupadas pela E19, depois). O hóspede se registra à mão no sistema da FNRH até lá.
- **Re-cifragem e rotação de chaves (E15):** uma chave de cifragem comprometida não sai do anel sem perder dado.
- **Expurgo automático dos dados sensíveis da FNRH (E16):** o job existe e nasce em `SIMULATE`: ele só conta na trilha até o usuário revisar a simulação e ligar o `PURGE` (`implantacao.md`, "Expurgo dos dados sensíveis da FNRH"). Depois de restaurar um backup, o job reaplica o expurgo sozinho (em `PURGE`); o apagamento a pedido do titular segue manual.
- **Teste de desempenho com dados reais (E12)** e o **gate E13 completo** (inclusive o checklist de inauguração completo): depois.
