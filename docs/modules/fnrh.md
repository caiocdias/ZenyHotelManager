# fnrh

Integração com a FNRH Digital (Serpro/MTur, API v2.4): configuração cifrada, porta e adaptador Serpro, domínios oficiais, validação local e envio assíncrono por submissão. Código em `src/main/kotlin/com/zeny/hotel/fnrh`; migrações em `src/main/resources/db/migration/fnrh/`.

Referências: levantamento da API externa em `docs/fnrh/api-fnrh-v2.4.md`; padrão de integração (resultado incerto, escrita em curso, envio por pedido, registro sem texto livre, credencial) em `docs/ARCHITECTURE.md` §12; requisitos em `docs/SPEC.md` §5.9 (RF-FNRH-01 a 07) e §8.2.17; job em `docs/ARCHITECTURE.md` §13.

**Nenhuma chamada real ao Serpro foi feita ainda** (homologação bloqueada pela credencial, Q-12). Stubs WireMock e adaptador seguem o PDF da v2.4; o que ainda precisa ser confirmado está em "A confirmar na homologação".

## Fronteira

- Camada "Integração governamental", acima da Hospedagem. Dependências: `shared`, `guests`, `reservations`, `notifications` e `frontdesk` (`src/main/kotlin/com/zeny/hotel/fnrh/FnrhModule.kt:20`). O `ModularityTest` confere a lista exata e que do `frontdesk` só se usa a porta `RegistrationCardLabels` (`src/test/kotlin/com/zeny/hotel/ModularityTest.kt:484-518`).
- **Não depende de `hotel`**: o payload da FNRH não pede dado do hotel. Nunca importa `iam` nem lê tabela de outro schema.
- O `frontdesk` nunca chama o `fnrh`. O `fnrh` reage aos eventos do `reservations` e implementa portas definidas embaixo: `RegistrationCardLabels` do `frontdesk` (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhRegistrationCardLabels.kt`) e `GuestFnrhPurgeHold` do `guests` (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhGuestPurgeHold.kt`).
- Dados do hóspede só por `GuestsApi.fnrhData`; o `fnrh` é o único consumidor legítimo dela.
- **Toda chamada ao Serpro roda fora de transação do banco.** O `FnrhSubmissionSender` recusa rodar dentro de uma; o job não é `@Transactional`.

## Configuração (`fnrh.settings`)

- Uma linha só, semeada pela migração (versão 0, desligada, homologação) para o primeiro `PUT` ter `ETag` (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhSettings.kt:121`). Usuário, senha e CPF padrão cifrados por `EncryptedStringConverter`.
- O administrador escolhe só o **ambiente**; as URLs ficam em propriedade (`zeny.fnrh.homologation-url`, `zeny.fnrh.production-url`, mais `connect-timeout` 5 s e `read-timeout` 20 s; `src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/FnrhProperties.kt:14-36`). URL livre foi descartada: a credencial poderia ir a qualquer host.
- Regras de `FnrhSettings.update` (`FnrhSettings.kt:67-95`):
  - `password` nula mantém a atual; em branco é `400`.
  - **Trocar de ambiente exige a senha de novo** (`422 FNRH_PASSWORD_REQUIRED_FOR_ENVIRONMENT_CHANGE`), para a credencial de um ambiente não ir ao outro.
  - `username` nulo ou em branco **apaga** o usuário; com `:` é recusado (`FNRH_USERNAME_INVALID`, RFC 7617). O adaptador ainda trata um usuário antigo com `:` como `UNAUTHORIZED` sem chamar.
  - `defaultRequesterCpf` nulo **apaga** o CPF padrão (ver PF-11).
  - Ligar sem usuário, senha e CPF: `422 FNRH_SETTINGS_INCOMPLETE`.
- Sem configuração completa e ligada, `FnrhConnectionSource.current()` é `null` e nada sai. A conexão é relida a cada chamada.
- A senha nunca volta (`passwordSet`); o CPF sai mascarado (`***.***.***-NN`); o `username` volta em claro só para quem tem `fnrh.settings.manage` (decisão registrada em `docs/ARCHITECTURE.md` §12, item "Credencial"). A trilha do `PUT` não leva senha, CPF nem usuário.
- `POST /api/v1/fnrh/settings/clear-credentials` segue a forma da §12 (`If-Match`, sem `Idempotency-Key`, repetir é `200` sem trilha). Apaga usuário, senha e CPF padrão e desliga; **mantém** ambiente, CPFs por usuário, ids remotos, link de pré-check-in e `integration_call`. Depois dela nada sai (as submissões ficam `PENDING`), inclusive entre duas chamadas do mesmo `CHECK_IN`.
- View `fnrh.report_integration_status` (uma linha, `configured = enabled AND usuário, senha e CPF não nulos`, a mesma regra do `current()`): é a API de leitura para o `reporting` agrupar as pendências do fechamento quando a FNRH está desligada.

## CPF solicitante

- `cpf_solicitante` só vai onde a API exige: na porta, `registerPerson` e `findPersonByDocument` (o roadmap supunha em toda chamada; a fonte oficial prevalece). Então o `performedBy` do evento só pesa no cadastro da pessoa, no check-in.
- `RequesterCpfPolicy.choose` (`src/main/kotlin/com/zeny/hotel/fnrh/domain/RequesterCpfPolicy.kt`): o CPF do usuário que fez a operação (`fnrh.requester`), senão o padrão; `performedBy` nulo (sistema) usa o padrão.
- Sem `DELETE` (a API não apaga nada): `POST /api/v1/fnrh/requesters/{userId}/deactivate` apaga o CPF e mantém a linha. O CPF nunca vai na URL. `FnrhRequester` tem `@Version`, e a versão entra no retrato da trilha, para a troca por um CPF de mesmo final deixar rastro.

## Porta `FnrhGateway` e adaptador

- A porta (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhGateway.kt`) é a do que a API v2.4 faz, com nomes em inglês; toda operação recebe um `correlationRef` opaco (id da reserva ou da submissão), nunca dado pessoal. Mapeamento das operações para os caminhos do Serpro em `src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/SerproFnrhGateway.kt` e na API em `docs/fnrh/api-fnrh-v2.4.md`.
- **Fluxo decidido:** a reserva é registrada **na criação**, sem dado pessoal (`POST /reservas`); no check-in entram a pessoa (`POST /pessoas`) e o hóspede já com `CHECKIN_REALIZADO`; o check-out sai por `PATCH /hospedes/{id}/checkout` (corpo `text/plain` com o instante, sem aspas); o cancelamento só vale em `CRIADA`; o no-show é o **em lote da reserva** (`POST /reservas/{id}/noshow`). Descartado o registro só no check-in (`POST /hospedagem/registrar`): o cancelamento nunca chegaria ao Serpro e o link de pré-check-in não serviria.
- Fora da porta: `hospedagem/registrar`, pré-check-in de balcão, fichas, `DELETE /reservas`, `PATCH …/checkin` e o no-show individual (o caminho diverge no PDF).
- Campos da reserva: `numero_reserva` = `Reservation.code` (nunca o código do `Booking`); `numero_reserva_ota` = `Booking.externalId` e então `origem_reserva_id = OTA`; menores contados pela **data de nascimento** (menor de 18 na entrada), não por `childAges`.
- Instantes: UTC com milissegundos e `Z` (`2026-02-10T15:00:00.000Z`), no JSON e no `text/plain`. Basic Auth com a conexão de cada chamada.
- `findReservationByCode` lê **só a página 1** e falha fechado (ambiguidade é `UNKNOWN_OUTCOME`). `listReservationGuests` e `findPersonByDocument` leem só os ids (a resposta traz dado pessoal) e **não ecoam** a `mensagem` do Serpro (`SerproFnrhGateway.kt:139,154`); `findPersonByDocument` com `404` é "não existe".
- O documento vai no caminho de `GET /pessoas/documento/…`: a URL nunca entra em log.

## Classificação de falhas (`FnrhFailure`)

| O que acontece | Falha | Temporária |
|---|---|---|
| `401` / `403` / `404` | `UNAUTHORIZED` / `FORBIDDEN` / `NOT_FOUND` | não |
| outro `4xx` | `VALIDATION` | não |
| `429`, `3xx`, `5xx` | `SERVER_ERROR` | sim |
| conexão recusada, timeout de conexão, URL que não monta (nada saiu) | `UNAVAILABLE` | sim |
| timeout de leitura em `GET` | `UNAVAILABLE` | sim |
| timeout de leitura em `POST`/`PUT`/`PATCH`; `2xx` de escrita com corpo ilegível; conciliação ambígua | `UNKNOWN_OUTCOME` | sim |
| sem configuração | `NOT_CONFIGURED` (sem chamada) | não |

Código: `src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/SerproFnrhWire.kt:120-128` e `SerproFnrhGateway.kt:263-285`. `2xx` de leitura com corpo ilegível é `SERVER_ERROR`. `FnrhGatewayException(failure, httpStatus, sanitizedMessage)` **sem causa encadeada** (a do `RestClient` pode trazer o corpo); nenhum tipo do Serpro sai da porta.

## Saneador e registro de integração

- `FnrhMessageSanitizer` (`src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/FnrhMessageSanitizer.kt:19-23`): lê só `mensagem` do JSON (nunca o corpo bruto); troca por `***` cada valor enviado com 3+ caracteres e cada palavra dele com 3+ letras (sem caixa nem acento, porque o Serpro pode ecoar só "MARIA"), sequências de 5+ dígitos e e-mails; trata controles `Cc` e formatação (inclusive U+2028/2029) nos valores e no texto; corta em 200. Risco aceito: valor de 1 ou 2 caracteres ecoado não é mascarado.
- A mensagem saneada vai **só** ao log e à exceção. Os pagamentos foram mais estritos (nenhum texto do provedor); o `fnrh` não foi migrado.
- `fnrh.integration_call`: *append-only*, **sem coluna de texto livre** (não admite expurgo e a mensagem pode ter o nome do hóspede). Uma linha por chamada HTTP, em transação própria (`REQUIRES_NEW`, `src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/JdbcFnrhIntegrationLog.kt`): fica mesmo com rollback do chamador.
- Status `GET /api/v1/fnrh/status` com os instantes do **ambiente atual**; métricas por `MeterBinder` (`src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/FnrhMetrics.kt`): `zeny_fnrh_calls_total`, `zeny_fnrh_last_success_seconds`, `zeny_fnrh_last_failure_seconds` (`NaN` sem registro), `zeny_fnrh_configured` e `zeny_fnrh_submissions{status}`. **Nenhum `HealthIndicator`**: a readiness não depende da FNRH.

## Domínios e validação local

- `fnrh.domain_value` é **semeada pela migração** com todos os códigos da v2.4: o cache nunca começa vazio (vazio deixaria toda submissão inválida). Dez domínios, em kebab-case na URL (`404 FNRH_DOMAIN_NOT_FOUND`).
- `POST /api/v1/fnrh/domains/refresh` é **tudo ou nada**: `FnrhDomainsService` busca os dez fora de transação e só então chama **outro bean**, `FnrhDomainValuesWriter` (`@Audited @Transactional`), para não perder o proxy por autoinvocação. Qualquer falha, nada muda. Erros: `NOT_CONFIGURED` → `422 FNRH_NOT_CONFIGURED`; credencial recusada → `422 FNRH_CREDENTIALS_REJECTED`; temporárias → `503 FNRH_UNAVAILABLE`; `VALIDATION`/`NOT_FOUND` ou domínio vazio → `502 FNRH_REJECTED` (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhDomainsService.kt:147-180`).
- `FnrhLocalValidator` (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhLocalValidator.kt`, sem Spring) devolve `FnrhFieldError(field, code)`, **nunca o valor**; códigos `REQUIRED`, `INVALID_VALUE`, `NOT_IN_DOMAIN`, `INCONSISTENT`. Destaques: nacionalidade e residência ISO 3166-1 alpha-2; gênero e raça obrigatórios (nulo = "não coletado", `REQUIRED`; só `NOT_DECLARED`/`NOT_INFORMED` viram `NAOINFORMAR`/`NAOINFORMADO`); `OUTRO` exige descrição (enviada como `GeneroDescricao` só nesse caso); deficiência `SIM` exige tipo; residência `BR` exige município do IBGE e UF coerente; CEP de 8 dígitos quando informado; menor de 18 na entrada sem responsável → `guest.responsibleGuestId`/`REQUIRED` (`:33`). Residência nula é aceita.
- Documento enviado: CPF se houver, senão passaporte; RG, RNM e identidade estrangeira **não entram** (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhPersonMapper.kt:44-52`).
- Municípios: `src/main/resources/fnrh/ibge-municipios.csv` (instantâneo versionado, com fonte, data e SHA-256 no cabeçalho). A API da FNRH não tem endpoint de municípios. Risco aceito: município criado depois do download é recusado até atualizar o arquivo.

## Envio assíncrono

Padrão aprovado pelo usuário e referência para as outras integrações (resumo genérico em `docs/ARCHITECTURE.md` §12).

- **Uma submissão por evento** (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhSubmissionListeners.kt:41-125`), idempotente pela chave `(reservation_id, operation, event_key)`; o listener só grava. `ReservationCreated` → `REGISTER_RESERVATION`; `ReservationChanged`, `ReservationConfirmed`, `ReservationReactivated` → `UPDATE_RESERVATION` (`PUT` com os dados atuais); `ReservationCancelled` → `CANCEL_RESERVATION`; `GuestCheckedIn` → `CHECK_IN` (todos os hóspedes, progresso por hóspede em `fnrh.remote_guest`); `GuestCheckInUndone` → `UNDO_CHECK_IN`; `GuestCheckedOut` → `CHECK_OUT`; `ReservationMarkedNoShow` → `NO_SHOW`. `RoomMoved` não gera envio. Pré-reserva e reserva sem documentos também são registradas (o registro não leva dado pessoal).
- **Ordem causal por reserva:** `causal_version` (a `version` da reserva no evento; 0 no `ReservationCreated`) e o posto da operação (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhSubmission.kt:27-38`: `REGISTER` 0 < `UPDATE` 1 < `CANCEL` 2 < `CHECK_IN` 3 < `UNDO_CHECK_IN` 4 < `CHECK_OUT` 5 < `NO_SHOW` 6). Só anda a cabeça da reserva; `FAILED` e `INVALID` **seguram a fila** até `retry` ou `dismiss`; `DISMISSED` e `CANCELLED` não seguram. O `sequence` é só cursor da API.
- **Cada passo age sobre o estado atual** da reserva e dos ids remotos, não sobre a ordem de chegada: registro de reserva já cancelada ou no-show sem id remoto, `SENT` sem chamada; `UPDATE` sem id remoto registra sem o `PUT`; `UPDATE` sobre remota cancelada ou no-show com a reserva ativa aqui, `FAILED` `REMOTE_CANCELLED`/`REMOTE_NO_SHOW` com alerta (a API não reativa; `src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhSubmissionSender.kt:220-240`); `CHECK_OUT` sem nenhum hóspede no Serpro roda antes o check-in deles.
- **Retry** (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhRetryPolicy.kt`): temporária (`SERVER_ERROR`, `UNAVAILABLE`, `UNKNOWN_OUTCOME`, `INTERNAL_ERROR`) espera `1 min × 2^(n−1)` até 1 h; na 8ª falha vira `FAILED` (cerca de 2 h). Permanente vira `FAILED` na hora. Exceção que não é `FnrhGatewayException` conta como `INTERNAL_ERROR`; uma submissão envenenada não para o lote. Propriedades `zeny.fnrh.submissions.*` (`interval`, `initial-delay`, `batch-size`, `max-attempts`, `initial-backoff`, `max-backoff`).
- **Sem configuração não se gasta tentativa:** `NOT_CONFIGURED` para a rodada (`FnrhSubmissionSender.kt:413`) e as submissões ficam `PENDING`. Ao ligar, **todo o acumulado sai** no ambiente escolhido, inclusive estadias antigas.
- **Escrita em curso:** antes de cada chamada que cria recurso (`POST /reservas`, `POST /pessoas`, `POST /reservas/{id}/hospedes`), `FnrhSubmissionStore.markInFlight` grava `in_flight` em `REQUIRES_NEW`; `FnrhRemoteIds.save*` (também `REQUIRES_NEW`) grava o id remoto e limpa a marca na mesma transação. A marca vale para a reserva inteira (`anyInFlight` olha todas as submissões, inclusive `DISMISSED` e `CANCELLED`); `retry` a preserva.
- **Conciliação:** reserva por `findReservationByCode` quando há escrita em curso; hóspede por `listReservationGuests` casando o `pessoa_id`; pessoa **sempre** por `findPersonByDocument` antes de criar, quando o hóspede não tem `person_id` conhecido no ambiente. Pessoa já conhecida em qualquer reserva do mesmo ambiente (`FnrhRemoteIds.knownPerson`, pelo id do sobrevivente de mesclagem) é reaproveitada sem chamada. `PUT`, cancelamento, no-show e `PATCH` de check-out são repetidos sem conciliar (não criam recurso).
- **Desfazer check-in** (a API não tem): o listener cancela os `CHECK_IN` ociosos da reserva por `cancelIfIdle` (`FnrhSubmissionListeners.kt:171-173`). No envio, sem hóspede no Serpro, `SENT` sem chamada; com hóspede, `FAILED` `NO_REMOTE_OPERATION` e alerta: correção manual no portal e `dismiss`. Um novo check-in pula quem já está no Serpro.
- **Validação local** roda no `CHECK_IN` (e no check-in que o `CHECK_OUT` roda antes), para todos os hóspedes antes de qualquer chamada, a cada tentativa. Erro: `INVALID`, erros por hóspede em `fnrh.submission_error` sem valor, e alerta. Campos da RN-19 (raça, opção e tipo de deficiência) saem neutralizados como `person.sensitiveData`/`INVALID_VALUE` (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhCheckInStep.kt:263-271`). Menor sai depois do responsável com o `responsavel_id` dele; responsável que é outro menor listado depois dá `FAILED` (`INTERNAL_ERROR`), nunca id errado.
- **Alerta:** cada passagem a `FAILED`/`INVALID` chama `NotificationsApi.notify(INTEGRATION_FAILURE, …)` para quem tem `fnrh.submissions.manage`, só com o código da reserva e rótulos fixos, **depois do commit**, em transação própria. Se o alerta falhar, o resultado fica gravado.
- **Resultado:** `FnrhSubmissionRecorder` (`@Audited fnrh.submission.send`, ator sistema) só aplica resultado a submissão ainda `PENDING` (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhSubmissionRecorder.kt:88`); em outra situação só registra no log.
- **Ids remotos por ambiente:** `fnrh.remote_reservation` e `fnrh.remote_guest` têm o ambiente na chave; trocar de ambiente faz registrar de novo. O link de pré-check-in fica cifrado em `remote_reservation`, sem exposição na API.
- **No-show:** só a reserva que ainda é `NO_SHOW` aqui vai ao Serpro (reativada antes do envio: `SENT` sem chamada, porque o no-show remoto é irreversível); sem remota, concilia se houver escrita em curso, senão `SENT`; remota já cancelada ou no-show, `SENT`; sucesso grava `no_show = true` (`FnrhSubmissionSender.kt:276-288`). A remota é cancelada **ou** no-show, nunca as duas. Com o Serpro fora do ar no fechamento, o fechamento conclui e a submissão fica `PENDING` (RN-22).
- **Expurgo dos dados sensíveis:** `FnrhGuestPurgeHold` retém o expurgo do `guests` pela cabeça da fila de cada reserva do hóspede: `PENDING` retém sem teto, `FAILED`/`INVALID` até o teto (`fnrh-hold-cap`); **sem integração configurada nada retém**. Consequência: ao ligar a FNRH, as submissões antigas de hóspedes já expurgados vão a `INVALID` (raça e descrição de gênero `REQUIRED`). Procedimento em `docs/operacao/implantacao.md`, "Expurgo dos dados sensíveis da FNRH".
- Job `fnrh-submissions-send` com ShedLock `lockAtMostFor = PT1H` (`src/main/kotlin/com/zeny/hotel/fnrh/infrastructure/FnrhSubmissionJob.kt`): até 50 submissões com várias chamadas de até 25 s cada; trava curta deixaria outra instância reenviar.

## Endpoints e permissões

- `fnrh.settings.manage` (sem modelo: só o Administrador): `GET`/`PUT /api/v1/fnrh/settings` (`If-Match` obrigatório: `428`/`412`), `POST …/settings/clear-credentials`, `GET /api/v1/fnrh/requesters`, `PUT …/requesters/{userId}`, `POST …/requesters/{userId}/deactivate`, `POST /api/v1/fnrh/domains/refresh`.
- `fnrh.domains.read` (Gerente, Recepcionista): `GET /api/v1/fnrh/domains/{domain}`.
- `fnrh.submissions.read` (Gerente, Recepcionista): `GET /api/v1/fnrh/status`, `GET /api/v1/fnrh/submissions?status=` (cursor pelo `sequence`; só ids, código da reserva e erros sem valor).
- `fnrh.submissions.manage` (só Gerente): `POST …/submissions/{id}/retry` (só `FAILED`/`INVALID`; zera tentativas e erros, preserva a escrita em curso; sem `@Idempotent`, repetir dá `409`) e `POST …/submissions/{id}/dismiss` (só `FAILED`/`INVALID`, vai a `DISMISSED`, terminal). Também é o destinatário do alerta.
- Nenhuma é sensível. Declaração em `src/main/kotlin/com/zeny/hotel/fnrh/FnrhPermissions.kt:40-62`; códigos em `src/main/kotlin/com/zeny/hotel/fnrh/FnrhErrorCodes.kt`. `status`, `operation` e `lastFailure` das submissões são `x-extensible-enum`: acrescentar valor não quebra o contrato.

## Dados que nunca saem

- Senha, número de documento, raça/cor, deficiência, nome, e-mail e telefone não entram em log, trilha, resposta, métrica nem `integration_call`. Todo tipo que os carrega sobrescreve `toString` (`FnrhPersonData`, `FnrhGuest`, `FnrhDocument`, `FnrhConnection`, `FnrhProperties`, `FnrhSettings`, `FnrhRemoteReservation`, que omite o link).
- **`Cpf.toString()` devolve os dígitos:** nunca interpole `Cpf` em log, mensagem nem `toString`.
- Alerta, trilha da submissão, view `fnrh.report_submissions` e erros de validação não levam nome, documento nem os campos da RN-19 (nem o nome do campo sensível).

## Armadilhas

- O recorder só aplica resultado a `PENDING`. Uma transição nova que tire a submissão de `PENDING` durante o envio faz o resultado sumir (fica só no log).
- `cancelIfIdle` é um `UPDATE` condicional: se o job marcou `in_flight` entre a leitura e o cancelamento, não cancela. Não troque por ler e salvar.
- `in_flight` só muda por `markInFlight` e `FnrhRemoteIds.save*`, em transação própria. Nunca grave a marca pela entidade na transação do chamador, que pode desfazer.
- `SENSITIVE_FIELDS` do `FnrhCheckInStep` repete a lista do validador: um campo sensível novo no validador precisa entrar nela.
- A marca de escrita em curso de uma submissão `DISMISSED` fica ligada para sempre e custa um `GET` a mais por registro da reserva.
- As propriedades `zeny.fnrh.submissions.*` não validam limites (zero ou negativo passam), ao contrário de `PrintingProperties`.
- Trocar de ambiente (ou limpar e dar `PUT` em outro) com um envio em curso pode gravar um id no ambiente errado. Ao trocar, pare ou drene o job.
- `FnrhRegistrationCardLabels` casa o código **exato** (caixa e espaços contam); sem rede, sem trilha.
- Testes: `FnrhTestServer` é o WireMock do Serpro e `IamTestSupport.enableFnrh()` liga a integração contra ele (`src/test/kotlin/com/zeny/hotel/testsupport/FnrhTestConfiguration.kt:30`); quem a liga num contexto compartilhado restaura com `JdbcClient.resetFnrhSettings()` (`:46`) em `finally`. `FnrhSubmissionJobAttackTest` usa `sleep` fixo e `FnrhIntegrationLogAttackTest` já falhou de forma intermitente.

## Lacunas conhecidas (sem etapa marcada)

- `CANCEL_RESERVATION` pendente sai mesmo depois da reativação: `cancel` não olha o estado local (`FnrhSubmissionSender.kt:256-265`) e a remota fica cancelada sem volta com a reserva ativa aqui. Correção sugerida: sem chamada quando a reserva não está mais `CANCELLED`.
- `CHECK_IN` e `CHECK_OUT` sobre remota cancelada ou no-show não têm guarda: depois de reativação, `dismiss` e novo check-in, o envio cadastra a pessoa e recebe `4xx` (`FAILED`). Correção sugerida: `remote.closed` → `FailedLocally(REMOTE_CANCELLED | REMOTE_NO_SHOW)` sem chamada.
- O `CHECK_IN` revalida também os hóspedes já enviados; o ideal é validar só os ainda não enviados.
- Corte ou limpeza do acumulado antes de ligar a integração pela primeira vez não está decidido.

## A confirmar na homologação

- `POST /reservas/{id}/hospedes` com `CHECKIN_REALIZADO` numa reserva `CRIADA`; o filtro `codigo_reserva` casa exato; `dados.id` na consulta por documento; `POST /pessoas` com documento repetido; `PUT` numa reserva `EM_ANDAMENTO`; se o `GET /reservas` devolve o link (nulo numa reserva conciliada); `PATCH` de check-out repetido; `404` de rota errada × pessoa ausente.
- Formato do `400`, ordem de `dados_hospedes`, limite de 200 caracteres da senha, limite e eco de `GeneroDescricao`.
- No-show em lote: resposta numa reserva sem hóspedes (pode ser `4xx`), situação da remota depois de um `200` com `dados` vazio, repetição numa reserva já `NOSHOW` (pode virar `FAILED` falso) e lote com hóspede `CHECKIN_REALIZADO` de check-in desfeito. O caminho individual (`/no-show` ou `/noshow`) só importa se o lote for recusado.

## Pedidos em aberto dos clientes

- **PF-11 — `PUT /api/v1/fnrh/settings` sem o CPF padrão mantém o atual.** Hoje `defaultRequesterCpf` ausente ou `null` apaga o CPF padrão (`FnrhSettings.kt:93`), e o `GET` só devolve o CPF mascarado, então o cliente não consegue reenviar o valor lido: a tela obriga a redigitar o CPF até para ligar ou desligar a integração. Pedido: ausente mantém, como a `password`; remoção explícita (campo próprio ou `null` documentado), com contrato e descrição atualizados. Não atendido.
