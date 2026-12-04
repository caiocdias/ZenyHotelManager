# Roadmap — M7 Pagamentos integrados e fiscal

> Arquivo: `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md` · branch de execução: `roadmap/m7-pagamentos-fiscal` · criado em 2026-10-13 · última revisão 2026-12-04 (E06 bloqueada pela extração da ADR 0004; E41 concluída; E40 concluída; H28: E40 dividida, E41 nova; E39 concluída; E34 concluída; H23: E29 dividida, E30 a E33 novas; E29 concluída; H24: E30 dividida, E34 nova; entrevista de decisões: D1 a D3, H25 e H26, E35 a E38 novas; H27: E31 dividida, E39 e E40 novas)
>
> Marco 7 de 11 · mapa dos marcos em [`docs/roadmaps/README.md`](README.md) · anterior: [M6 — Operação diária e fechamento](roadmap-m6-operacao-fechamento.md) · próximo: [M8 — Restaurante, distribuição e inauguração](roadmap-m8-restaurante-distribuicao.md)
>
> **Pré-requisito:** o gate do marco M6 (última etapa de `docs/roadmaps/roadmap-m6-operacao-fechamento.md`) está `#concluida`. **Atendido:** o gate E12 do M6 está `#concluida`, com a revisão humana aprovada pelo usuário em 2026-11-20 (H24 d do M6), e foi integrado na `main` em `93b3124` e `8450920`. A homologação da FNRH (M5 E09) segue `#bloqueada` pela Q-12, cobrada pelo gate de inauguração (M8 E13).
>
> **Migrações fora de ordem (2026-11-28):** a `main` já tem a `V2026_11_27_1800__create_fnrh_report_integration_status.sql` (M8 E19), que vai à produção em 2026-12-03. As migrações da E20 nesta branch, `payments/V2026_11_27_1600__create_card_tokens.sql` e `payments/V2026_11_27_1700__require_no_end_actor_on_active_card_tokens.sql`, ficam abaixo dela, e o Flyway recusa a validação num banco que já aplicou a `_1800` (migração resolvida e não aplicada abaixo da última aplicada). Antes do merge na `main`, elas são renumeradas para um timestamp acima de `V2026_11_27_1800` e de qualquer migração mais nova da `main` na data, sem mudar o conteúdo. No fechamento do lote, o merge da `main` na branch confere isso: nenhuma migração que a branch acrescenta (`git diff --name-only main...HEAD -- src/main/resources/db/migration`) pode ter versão menor ou igual à maior versão já presente na `main`. Vale para toda migração nova deste marco. **Feito em 2026-11-29 (E20, `1f17d73`):** com a `main` integrada na branch (`fe8cb8a`; maior migração dela, `V2026_11_28_2000`), as duas viraram `payments/V2026_11_29_1000__create_card_tokens.sql` e `payments/V2026_11_29_1100__require_no_end_actor_on_active_card_tokens.sql`, sem mudar o conteúdo. Os nomes antigos seguem citados no roadmap e no plano da M8 E19, que são histórico.

## Como usar

Inicie uma sessão limpa do Claude Code na raiz do repositório com `claude --agent orquestrador` e cole o "Prompt de execução". Ele executa até 3 etapas em sequência na branch `roadmap/m7-pagamentos-fiscal`, cada uma planejada pelo plugin superpowers e executada pelas souls (subagentes do Second Brain), e para para revisão. No fim do lote, o orquestrador integra a branch na `main` com merge local e deixa pronto o `git push origin main`, que fica com você. Para não parar em cada pedido de permissão, libere antes os comandos de build/teste do projeto nas permissões do Claude Code (os comandos oficiais estão na tabela do `CLAUDE.md`; o Docker é necessário para os testes de integração).

**Sincronizado com o código em 2026-11-21** (`main` em `8450920`, depois do gate do M6), pela skill `development-roadmap` no modo atualização (regra 2 de `docs/roadmaps/README.md`). O que o M6 deixou e foi conferido no código está em "Base técnica herdada do M6", em "Contexto confirmado". Se a `main` mudar antes do primeiro lote, confira de novo os itens citados. Desde 2026-11-28 (decisão do usuário, cadeia automática de lotes; regra 2 de `docs/roadmaps/README.md`), a sincronização fica restrita à etapa em execução: na conferência, o planejador ajusta a etapa ao código e registra o ajuste no handoff, sem parar.

## Objetivo

Integrar os meios de pagamento e a emissão fiscal ao servidor: cobrança Pix com confirmação automática e devolução, cartão integrado (TEF ou Smart POS) com pré-autorização, captura e cancelamento, caução no check-in, tokenização para garantia, conciliação, e emissão de NFS-e e NFC-e com IBS/CBS, direto no Emissor Nacional e na SEFAZ-MG (ADR 0027). Tudo atrás de portas neutras, com adaptadores falsos testados por WireMock primeiro; os adaptadores reais de cada fornecedor só são escritos depois que a SPEC Q-05 for decidida. Ao fim do marco, contas e check-out emitem nota e recebem pagamentos sem digitação.

## Contexto confirmado

- Requisitos: SPEC §5.11 (RF-PAG-01 a 06), §5.12 (RF-FIS-01 a 09), §5.10 (RF-CTA-06 a 08, RF-CTA-10 e RF-CTA-15: pagamentos, caução, caixa e reembolso).
- Modelo de domínio: SPEC §8.2.7 (`Folio`, `Payment`, `CashierShift`, `CardPreAuthorization` em contas) e §8.2.8 (`PaymentIntent`, `PixCharge`, `CardTransaction`, `CardToken`, `PaymentProvider`, `FiscalProfile`, `FiscalDocument`, `FiscalDocumentItem`, `TaxAmount`, `FiscalProvider`).
- Máquina de estados do documento fiscal: SPEC §8.4. Eventos `PaymentSucceeded` e `FiscalDocumentAuthorized`/`Rejected`: SPEC §8.3.
- Regras: RN-02 (arredondamento único validado contra as regras oficiais de validação, ADR 0027), RN-03 (imutabilidade financeira), RN-12 (ações sensíveis), RNF-02 (sem portas abertas com servidor local), RNF-10 (PCI-DSS).
- Revisão de arquitetura dos roadmaps: `docs/superpowers/specs/2026-11-06-revisao-arquitetura-roadmaps-design.md`.
- Arquitetura: módulos `payments` (depende de `shared`, `notifications` e `hotel`; a aresta `payments` → `hotel`, Plataforma, entra na E20 para o fuso da validade do token de cartão, pela `HotelApi`), `fiscal` (depende de `shared`, `hotel`, `files`, `notifications`), `billing` (depende de `payments` e `fiscal`), `frontdesk` (depende de `payments`, `fiscal`, `billing`) e `endofday` (depende de `payments`, `billing`) — ARCHITECTURE §3.1. Padrão de integração, tabela de integrações e conciliação de TEF: ARCHITECTURE §12. Jobs de polling e renovação de pré-autorizações: §13. Idempotência: §7. PCI e cifragem de credenciais: §8.3. XMLs fiscais no armazenamento de arquivos: §14. Regra por camadas da §3.1: qualquer módulo pode chamar os serviços de plataforma (`files`, `notifications`, `printing`, `hotel`) e depender de camadas inferiores sem aprovação, desde que o grafo siga acíclico e a aresta nova seja acrescentada à tabela §3.1 na mesma mudança. **No código (conferido em 2026-11-27, na E20)**, o `PaymentsModule` tem `shared`, `notifications` e `hotel` (a aresta da E20), o `BillingModule` tem `payments` e não tem `fiscal`, o `ReservationsModule` tem `payments` (E20, H16), e as arestas que o M7 ainda não usou seguem de fora: `FrontdeskModule` não tem `payments` nem `fiscal`; `EndOfDayModule` não tem `payments`. Cada etapa que usar uma delas a acrescenta ao módulo e ao `ModularityTest`, que confere as arestas exatas.
- Convenções herdadas (ler nos handoffs e nas notas de tema do brain): M0 (API, erros, `Money`, IDs, `Idempotency-Key`, outbox, ShedLock, CI), M1 (autorização, step-up por PIN, auditoria, `hotel`, `files`), M2 (notificações), M3 (`billing` e `payments` com registro manual e `PaymentIntent` neutro), M5 (padrão de integração porta + adaptador + outbox + WireMock da FNRH, credenciais de serviço), M6 (etapas do fechamento do dia, trava da data operacional, entrada estrita, `409 CONCURRENT_UPDATE`, gate em `docker/gate/`).
- Caminhos (pacote base `com.zeny.hotel`, em `src/main/kotlin/com/zeny/hotel/`): `payments/` existe desde o M3, com `PaymentsApi` (`start`, `intent`), `PaymentSucceeded` em `PaymentsEvents.kt`, `application/` (`PaymentIntentService`, porta `PaymentProvider` em `PaymentProviders.kt`), `domain/PaymentIntent.kt` e `infrastructure/` (`ManualPaymentProvider`, `PaymentsPersistence`), sem `web/`; nenhum commit em `payments` desde o gate do M5. `fiscal/` (a criar). Migrações em `src/main/resources/db/migration/payments` (duas, de 2026-10-20) e na pasta `fiscal` (a criar).
- Comandos de build, teste e lint: os oficiais da tabela do `CLAUDE.md` (definidos em M0 E01).
- **Base técnica herdada do M6** (conferida no código em 2026-11-21, `main` em `8450920`):
  - **Fechamento do dia:** 11 etapas em `endofday/application/steps/`, nas posições `no-show` 100, `pending-departures` 200, `room-charges` 300, `block-release` 400, `provisional-expiry` 500, `card-pre-authorizations` 600, `occupied-rooms-dirty` 700, `daily-statistics` 800, `end-of-day-reports` 900, `end-of-day-pending` 950 e `advance-business-date` 1000 (ARCHITECTURE §13). A `CardPreAuthorizationsStep` (600) termina sempre `NOT_APPLICABLE` e o KDoc dela diz que a renovação do M7 entra ali, com `BillingApi.cardPreAuthorizationsExpiring(from, to)`. O KDoc do contrato de etapa (`EndOfDayStepHandler`, em `endofday/application/EndOfDaySteps.kt`) registra o espaçamento de 100 em 100 e a exceção da `end-of-day-pending` (950). Testes que rodam o fechamento com as etapas reais usam `@EndOfDayIntegrationTest` (banco próprio, H10 do M6), nunca o banco compartilhado.
  - **`ReportingApi`** (raiz do `reporting`, sem conferir permissão): `snapshotDailyStatistics(date)`, `archiveDayReports(date)` e `endOfDayPendingItems()`. A última devolve `EndOfDayPendingItem` com `EndOfDayPendingKind` (`FOLIO_OPEN_BALANCE`, `CASHIER_SHIFT_OPEN`, `FNRH_SUBMISSION_PENDING`), referência opaca (um id) e `detail` só com número, código e status; lê o mesmo que `GET /api/v1/reports/end-of-day-pending`, pelas views `report_*`. A etapa 950 transforma cada item numa `EndOfDayIssue`. As notas rejeitadas da RF-FEC-04 entram aqui quando o `fiscal` existir (E08). A aresta `endofday → reporting` fica com essas três operações (H24 a do M6, ARCHITECTURE §3.1): um tipo novo de pendência não amplia a aresta.
  - **`files`:** `FilesApi.store(purpose, ownerEntityId, name, content)` grava conteúdo gerado pelo servidor na transação de quem chama (cifra se a finalidade é sensível, apaga o objeto no rollback, trilha `files.file.store`, autor nulo fora de requisição). `FilePurpose.serverOnly` marca a finalidade que só o servidor grava: o `POST /api/v1/files` a recusa com `400 UNKNOWN_FILE_PURPOSE`. O tamanho de cada finalidade não passa de `zeny.files.max-upload-size` (20 MB). Precedente: `reporting.day-report` (PDF, 5 MB, sensível, `serverOnly`).
  - **Trava da data operacional (RF-FEC-05, M6 E11):** todo lançamento do `billing` (`BillingOperations.stamp`) e a abertura, os movimentos e o fechamento de turno de caixa chamam `HotelApi.lockBusinessDate()` (`FOR SHARE` até o commit), e o avanço da data espera por eles. Um pagamento registrado por evento (Pix confirmado de forma assíncrona, E02) também passa por essa trava.
  - **API (M6 E20 e E21, ARCHITECTURE §7):** entrada estrita no corpo, na query e no caminho (datas, instantes, `LocalTime`, inteiros e UUID) e `required` em todo campo exigido nos requests; `40P01` e `55P03` viram `409 CONCURRENT_UPDATE`, retentável, e liberam a `Idempotency-Key`.
  - **Gate em `docker/gate/`:** `run-gate.sh` (argumentos: workdir fora do repositório, porta, projeto opcional e o roteiro, `m5` ou `m6`; o `m7` é a acrescentar), `lib-roteiro.sh` comum aos roteiros (`check`/`redact`, varredura `leak_sweep`, revisão do log `log_review`), um `mN-roteiro.sh` por marco com a sua lista `WARN_ALLOWED`, e `docker/gate/README.md` com a tabela dos `WARN` esperados. O gate reprova com `ERROR` no log da `api` ou `WARN` fora da lista. Modelo do teste do marco: `MilestoneM6EndToEndTest` (raiz do pacote de testes, `@EndOfDayIntegrationTest`, operadores pelos modelos de role, FNRH em WireMock).
  - **Última migração:** `V2026_11_20_1002__create_archived_report.sql` (pasta `reporting`); a próxima precisa de versão posterior.
  - **Pendências do M6 com dono neste roadmap:** o `WARN` do `EndOfDayMetrics` no primeiro boot e os Menores dos roteiros do gate (E13, H8). Os advisories do `osv-scanner` anteriores ao M7 (0 Critical, 0 High; `commons-lang3` 3.16.0 no buildscript, `logback-core` 1.3.16 na configuração do `ktlint` e `opentelemetry-api` 1.62.0 no runtime) ficam com a M8 E17 (H8). O agrupamento das pendências da FNRH desligada fica com a M8 E19 (H24 c do M6).
  - **Gates nesta máquina:** de 21 a 31 min ociosa e até 54 min com outra sessão; `timeout 3600`, um Gradle ou `docker build` por vez e o resolvedor ajustado só no processo (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1"`, `--no-daemon`; handoffs da M6 E23 e E12).
- Conhecimento do projeto no Second Brain: hub `ZenyHotelManager` e as notas de tema `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (inclui o módulo `payments`: `PaymentIntent`, porta `PaymentProvider`, provedor `MANUAL`, `PaymentSucceeded`, caução manual, reembolso), `ZenyHotelManager - Módulo billing (contas, roteamento e taxa de serviço)` (lançamentos, códigos de lançamento, roteamento, taxa de serviço), `ZenyHotelManager - Hospedagem e recepção` (check-in e check-out no `frontdesk`), `ZenyHotelManager - Módulo guests` (documentos cifrados do tomador, empresas), `ZenyHotelManager - Módulo files` (XML e PDF, URL assinada), `ZenyHotelManager - Módulos hotel e staff` (data operacional, fuso, taxas), `ZenyHotelManager - Módulo notifications` (alertas de falha e de rejeição), `ZenyHotelManager - Segurança, autenticação e autorização` (permissões, step-up), `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Eventos e jobs` (outbox, listeners, ShedLock), `ZenyHotelManager - Convenções de API` (idempotência, enum extensível, contrato), `ZenyHotelManager - Tipos do kernel` (`Money`, cifragem de campo), `ZenyHotelManager - Schemas, migrações e views de relatório`, `ZenyHotelManager - Arquitetura e estrutura de módulos`, `ZenyHotelManager - Ambiente, banco, chaves e build` (variáveis e segredos), `ZenyHotelManager - Docker, observabilidade e CI` (compose, métricas, alertas), `ZenyHotelManager - Testes de integração`, `ZenyHotelManager - Estado por marco`, `ZenyHotelManager - Módulo fnrh` (padrão de integração do M5), `ZenyHotelManager - Módulo endofday` (fechamento do dia) e `ZenyHotelManager - Módulo printing`. Desde 2026-11-21, as capturas do M6 ainda pendentes na Inbox (E01 a E23, fim de lote e "E12 (revisão humana)") são mais novas que essas notas e propõem a nota nova `ZenyHotelManager - Módulo reporting`: leia as que o hook listar.

## Escopo

**Incluído:** portas `PaymentProvider` e `FiscalProvider` com adaptadores falsos; Pix (cobrança, confirmação por webhook e por polling, devolução); cartão TEF reportado pelo cliente e Smart POS pela API do adquirente; pré-autorização, captura, cancelamento; tokenização para garantia; caução no check-in e renovação no fechamento; reembolso com aprovação; conciliação; perfis fiscais; ciclo de vida do documento fiscal com fila e reprocessamento; NFS-e da hospedagem no check-out; NFC-e de A&B como serviço para o PDV; relatórios e exportação de XMLs; adaptadores reais (fornecedores decididos em 2026-12-03, homologações bloqueadas até as credenciais, H25); manutenção herdada do M6 (métricas do fechamento no primeiro boot e Menores dos roteiros do gate, H8).

**Fora de escopo:**

- PDV, comandas e chamada de NFC-e no fechamento de comanda: M8.
- Channel manager e cartão virtual de OTA: M8.
- Contas a receber e faturas (RF-CTA-13) e parcelas de evento: M10.
- Exportação contábil (RF-REL-08): M10. Aqui só a exportação de XMLs (RF-FIS-09).
- Biblioteca TEF nos clientes desktop/PDV: repositórios dos clientes (ARCHITECTURE §1); o servidor só cria o `PaymentIntent` e recebe o resultado.

## Restrições e invariantes

- **PCI-DSS (RNF-10):** o servidor nunca recebe nem grava número de cartão ou CVV. Só token, bandeira, 4 últimos dígitos, NSU e autorização. DTOs e logs rejeitam/mascaram qualquer campo parecido com PAN.
- **Imutabilidade (RN-03):** pagamentos, estornos e documentos fiscais não são editados nem excluídos; correções são novas linhas.
- **Grafo de módulos (ARCHITECTURE §3.1):** `payments` não chama `billing`, `frontdesk` nem `pos`; quem reage a pagamento escuta `PaymentSucceeded`. `fiscal` não chama `billing`; `billing` escuta `FiscalDocumentAuthorized`/`Rejected`. `notifications` nunca escuta eventos de `fiscal` nem de `payments`: os alertas de RF-NOT-01 (falha de integração, rejeição de nota) saem do módulo que detecta o problema (`fiscal`, `payments`, `billing` ou `endofday`), que chama `notifications` diretamente, com o tipo `notifications.integration-failure` (H2).
- **Idempotência:** POSTs com efeito financeiro ou externo exigem `Idempotency-Key` (ARCHITECTURE §7); confirmações recebidas por webhook ou polling são idempotentes pelo identificador do provedor (txid, NSU, chave de acesso).
- **Webhook e polling:** toda confirmação funciona nos dois modos, selecionados por configuração (RNF-02, Q-06). Nenhum fluxo depende só de webhook.
- **Resultado incerto (ARCHITECTURE §12):** um timeout de leitura numa escrita não diz se o provedor gravou. Dinheiro e nota nunca são reenviados às cegas: reenvio só com a mesma referência idempotente do provedor ou depois de conciliar pela consulta.
- **Segredos:** credenciais de provedores cifradas em campo (ARCHITECTURE §8.3) e fora do repositório; nunca na trilha, nem o usuário; removíveis por uma ação com trilha, como a M5 E16; ambiente (homologação ou produção) escolhido na configuração, com as URLs em propriedade e a credencial pedida de novo ao trocar.
- **Registro de integração:** log com payload redigido; tabela *append-only* sem texto livre do provedor, porque não admite expurgo; a mensagem saneada vai só para o log e para a exceção.
- **Saúde:** status por endpoint e métricas; a readiness não depende de provedor externo, sem `HealthIndicator` novo (ARCHITECTURE §16).
- **Contrato:** enum de resposta que cresce sai como `x-extensible-enum`; `pattern` válido em ECMA-262; sem `DELETE`. Biblioteca nova entra pelo catálogo, com os lockfiles regravados e sem High ou Critical novo no scanner.
- **Arredondamento:** só a função única de `Money` (M0 E03); nenhum módulo arredonda por conta própria.
- **Produção desde 2026-12-03:** com o recorte de inauguração do M8, há dado real em produção a partir de 03/12. Toda migração deste marco é só aditiva ou em duas fases (a versão anterior da `api` continua subindo com ela aplicada), com backup e o procedimento de implantação da M8 E11 (`docs/operacao/implantacao.md`) antes de cada versão, e com versão acima da maior migração da `main` (ver o cabeçalho).

## Hipóteses e decisões em aberto

| # | Hipótese ou decisão | Impacto se errada / sem decisão | Etapa afetada |
|---|---|---|---|
| H1 | M3 entregou `PaymentIntent` neutro, registro manual e evento `PaymentSucceeded` consumido por `billing`; `CardPreAuthorization` vive em `billing` (SPEC §8.2.7). **Reconfirmada em 2026-11-21:** nenhum commit em `payments` desde o gate do M5; o `PaymentSucceededListener` (`billing/application/PaymentService.kt`) continua falhando de propósito com intenção da conta confirmada sem pagamento, à espera do registro por evento do M7. | Se o modelo divergir, E01 adapta a porta ao que existe e registra no handoff. | E01 |
| H2 | Reconfirmada em 2026-11-21 (o padrão segue só em `fnrh`). Conferida em 2026-11-06 até a M5 E07: o padrão é porta e adaptador, classificação de falhas com resultado incerto, saneador, registro *append-only* sem texto livre, status por endpoint e `MeterBinder`, sem `HealthIndicator`. **Não existe** evento genérico de falha: o alerta é uma chamada direta a `notifications`. O envio com retry é da M5 E08. Tudo está em `fnrh`, sem nada em `shared`. | **Decidida pelo usuário em 2026-11-21 (entrevista de abertura do primeiro lote do M7, opção recomendada):** regra de três. Na E01, `payments` implementa o padrão no próprio módulo, com o `fnrh` como referência e sem mexer nele; a extração para `shared` é decidida na E06 (`fiscal`, terceira integração), com três usos reais. Alternativas descartadas: extrair as peças puras já na E01 e migrar o `fnrh` (etapa maior, mexe em módulo homologado, abstração com dois exemplos); framework genérico com tabelas comuns em `shared` (conflita com o schema por módulo da §11). | E01, E06 |
| H3 | Webhook não tem padrão pronto: o M1 não criou credencial de serviço, e a cadeia própria da M5 E10 é só do agente de impressão. O recebimento usa a assinatura ou a credencial do provedor, num endpoint fora do access token de usuário. | **Decidida pelo usuário em 2026-11-21 (entrevista de abertura, opção recomendada): gatilho autenticado + confirmação pela consulta.** O endpoint do webhook fica numa cadeia de credencial de serviço (`ServiceCredentialRealm`, M5 E10, `Authorization: Bearer`), com um segredo por provedor gerado pelo servidor e guardado só como hash; sem ele, `401`. O corpo é só um aviso (txid): o pagamento só é registrado depois da consulta ao provedor pela porta, pelo mesmo caminho do polling. PSP que não envia header ganha um autenticador próprio no adaptador real (E09). E02 fixa o padrão, com revisão humana; E06 e M8 E08 o seguem. Alternativas descartadas: corpo assinado (HMAC) e confiável, que exige um esquema por provedor e dois caminhos de confirmação; mTLS no proxy, que amarra a segurança à infraestrutura e não se testa sem ela. | E02, E06 |
| H4 | Pix confirmado de forma assíncrona é registrado no turno de caixa de quem criou a cobrança (RF-CTA-10). | **Decidida pelo usuário em 2026-11-21 (entrevista de abertura, opção recomendada): turno aberto ou a alocar.** Usa o turno guardado na cobrança se ainda estiver aberto; senão, o turno aberto do mesmo operador; se ele não tiver nenhum, a confirmação fica "a alocar" (intenção paga, pagamento ainda fora da conta), aparece na conta e nas pendências do fechamento, e quem tem `billing.payments.receive` a aloca no próprio turno aberto, com trilha. O turno fechado não muda e `billing.payment.cashier_shift_id` segue `NOT NULL`. Alternativas descartadas: pagamento integrado sem turno (muda o formato persistido e tira o Pix da conferência do turno); sempre o turno original, mesmo fechado (altera turno já conferido, contra a RN-03). | E15 (H10) |
| H5 | Decidido em 2026-10-13: `fiscal` depende de `files` para guardar XML e PDF (ARCHITECTURE §14); a aresta já consta na tabela §3.1. | Nenhum: deixou de ser hipótese. | E07 |
| H6 | Q-04 segue o padrão adotado na SPEC §10: NFC-e do consumo de A&B lançado no quarto emitida no check-out, agrupada; café incluso entra na NFS-e da hospedagem. | Mudar depois troca o momento de emissão; a API de E08 aceita os dois. | E07, E08 |
| H7 | Q-02/Q-03: regime tributário e regras municipais ficam em perfis fiscais configuráveis. **Atualizada em 2026-12-03 (entrevista de decisões do usuário):** não há middleware; o layout da NFS-e (Emissor Nacional) e da NFC-e (SEFAZ-MG) fica nos adaptadores próprios (ADR 0027). Município: Governador Valadares/MG; regime a confirmar com o contador. | Sem o regime, a homologação fiscal não fecha (E38). | E06, E11, E35, E38 |
| H8 | **Decidida pelo usuário em 2026-11-21 (entrevista do `arquiteto` na sincronização), pelas opções recomendadas:** (a) o `WARN` do `EndOfDayMetrics` no primeiro boot com banco novo e os Menores dos roteiros do gate deixados pela M6 E12 entram numa **etapa nova do M7, antes da E01** (**E13**, bloco "Manutenção herdada do M6"), para as métricas de `payments` e `fiscal` (E01, E06) já nascerem tratando "hotel ainda não criado" como "sem dado" e o `m7-roteiro.sh` do gate nascer sobre a `lib-roteiro.sh` corrigida; (b) os advisories do `osv-scanner` anteriores ao M7 (`commons-lang3` 3.16.0 no buildscript, `logback-core` 1.3.16 na configuração do `ktlint`) entram na **M8 E17**, que já é dona do `opentelemetry-api` 1.62.0, para as dependências ficarem numa etapa só. Alternativas descartadas: (a) distribuir o `WARN` na E04 e os Menores no gate E12, que depende da Q-05 sem data, ou adiar tudo ao M8; (b) corrigir as três dependências na E13 ou aceitar as duas de build como risco sem etapa. | (a) só muda a organização; (b) até a M8 E17, o scanner segue com 2 Medium e 3 Low, nenhum High ou Critical. | E13, M8 E17 |
| H9 | **Decidida pelo usuário em 2026-11-21** (entrevista do orquestrador no primeiro lote, opção recomendada): a E01 foi **dividida**. O envio de pedidos ao provedor (pedido idempotente, job com ShedLock, retry com backoff, resultado incerto com conciliação pela consulta, `retry`/`dismiss` de domínio e alerta por `notifications`) virou a etapa nova **E14**, entre a E01 e a E02; a E02 e a E03 passam a depender dela. Motivo: os critérios da E01 não cabiam em 3 fatias de até ~60 min e 12 arquivos (revisão de arquitetura do plano da E01). Alternativa descartada: uma exceção de 4 fatias na E01, com uma única revisão final sobre um diff bem maior. Na mesma entrevista, o usuário confirmou o adaptador falso (`FAKE_PSP`) na imagem de produção, só com `zeny.payments.allow-fake-provider=true` e recusando `PRODUCTION` (alternativa descartada: só em `src/test`, que obrigaria a E12 a simular o PSP de outro jeito). | Nenhum: só muda a organização. | E01, E14, E02, E03 |
| H10 | **Decidida pelo orquestrador em 2026-11-23, por delegação do usuário** ("pode substituir a revisão humana pela opção recomendada", segundo lote), opção recomendada: a E02 foi **dividida**. A E02 fica com o lado `payments` (cobrança pela `PaymentsApi`, webhook por credencial de serviço com confirmação pela consulta, polling, expiração, `retry`/`dismiss` dos pedidos) e mantém a revisão humana do webhook; a etapa nova **E15** fica com o `billing` (recebimento Pix na conta e no sinal, turno da H4 ou "a alocar", pendência do fechamento, devolução com aprovação) e a E04 passa a depender dela. Motivo: os critérios da E02 cruzavam `payments`, `billing`, `reporting`, `endofday` e a cadeia de segurança e não cabiam em 3 fatias de até ~60 min e 12 arquivos (mesma razão da H9). Alternativa descartada: E02 inteira com 5 ou 6 fatias. Até a E15, a E02 não emite `PaymentSucceeded` com alvo do `billing` (o `PaymentSucceededListener` ainda falha de propósito, H1). | Só muda a organização; revisável pelo usuário. | E02, E15, E04 |
| H11 | **Decidida pelo orquestrador em 2026-11-24, por delegação do usuário** ("pode substituir a revisão humana pela opção recomendada", terceiro lote; intervenção humana só para arquitetura), opção recomendada: (a) a E15 foi **dividida**. A E15 fica com o recebimento (POST e leitura da cobrança na conta, registro pelo `PaymentSucceeded` no turno da H4, "a alocar", alocação, pendência do fechamento, trava da data); a etapa nova **E16** fica com a devolução integrada (`PaymentsApi.refund`, reembolso do `billing` pelo provedor da intenção com aprovação, verificação da situação da devolução, divergências), e a E04 passa a depender dela. Motivo: os critérios cruzavam `billing`, `payments`, `reporting` e `endofday` e não cabiam em 3 fatias de até ~60 min e 12 arquivos (mesma razão da H9 e da H10). Alternativa descartada: E15 inteira com 5 fatias. (b) A **cobrança com vencimento (`cobv`) foi adiada para a E09**: o sinal de reserva usa a cobrança imediata (`cob`) com validade de até 7 dias, que a E02 já entrega; a `cobv` da API Pix do BCB pede o devedor (CPF ou CNPJ e nome) no corpo, o que levaria dado pessoal do hóspede ao PSP por um caminho que o `billing` não tem (o dono da conta é opaco), e só o PSP real diz o que ela exige (a matriz `docs/payments/provider-port-matrix.md` já a deixa para "quando houver chamador"). Alternativas descartadas: implementar a `cobv` no provedor falso sem devedor (contrato que o PSP real pode não aceitar); levar o devedor do `guests` ao `payments` agora (fluxo de dado pessoal a terceiro sem fornecedor definido). | (a) só muda a organização. (b) Sem `cobv`, o sinal não tem data de vencimento além de 7 dias nem multa ou juros; se o hotel precisar disso, a E09 reabre o ponto. Revisável pelo usuário. | E15, E16, E04, E09 |
| H12 | **Decidida pelo orquestrador em 2026-11-24, por delegação do usuário** (terceiro lote), opção recomendada: a E16 foi **dividida**. A E16 fica com o lado `payments` (a devolução na `PaymentsApi`, o envio ao provedor, a verificação da situação com cadência, o evento de devolução recusada e as divergências de estado final); a etapa nova **E17** fica com o `billing` (reembolso integrado na conta com aprovação, linha de reembolso só na devolução confirmada, turno da H4, "a alocar" e pendência do fechamento), e a E04 passa a depender dela. Motivo: a conferência no código mostrou quatro fatias (API e evento; verificação e divergências; pedido de reembolso e registro no `billing`; pendência do fechamento), acima do teto de 3 (mesma razão da H9, da H10 e da H11). Alternativa descartada: E16 inteira com 4 fatias e uma única revisão final sobre um diff que cruza dois módulos. | Só muda a organização; revisável pelo usuário. | E16, E17, E04 |
| H13 | **Decidida pelo orquestrador em 2026-11-26, por delegação do usuário** (quarto lote; intervenção humana só para arquitetura), opção recomendada: a E03 foi **dividida em três**. A E03 fica com o cartão reportado pelo cliente (TEF: intenção de cartão, reporte idempotente por NSU + terminal, marcação "não verificado"), a guarda de PAN (Luhn) nos DTOs de pagamento e no log, e a tokenização para garantia (RF-PAG-04); a etapa nova **E18** fica com o Smart POS (operação no terminal pela porta, `FAKE_PSP` de terminal, envio pelos pedidos da E14, resultado por webhook e por polling); a etapa nova **E19** fica com a pré-autorização, a captura total ou parcial com liberação da sobra e o cancelamento com aprovação, nos dois modos. A E04 passa a depender da E18 e da E19; a E05, da E18; a E10, da E18 e da E19. Motivo: a conferência no código mostrou seis mecanismos sem base no `payments` (só o esboço `TerminalProvider`), cerca de seis fatias, acima do teto de 3 (mesma razão da H9 à H12). Alternativa descartada: dividir por modo (TEF × Smart POS), que repetiria pré-autorização e cancelamento nas duas etapas. | Só muda a organização; revisável pelo usuário. | E03, E18, E19, E04, E05, E10 |
| H14 | **Decidida pelo usuário em 2026-11-26** (entrevista do orquestrador no quarto lote, opções recomendadas, depois da revisão de arquitetura do plano da E03): (a) **contrato TEF de duas fases com divergência** — no OpenAPI: `2xx` = confirmar no TEF; `409`/`422` definitivos = desfazer; `5xx` ou timeout = repetir o mesmo reporte (idempotente por NSU + terminal) antes de decidir; a intenção TEF tem validade configurável e expira; um aprovado que chega com a intenção já final vira divergência registrada, nunca se perde sem rastro (padrão de confirmação/desfazimento do SiTef e do PayGo). Alternativas descartadas: aceitar sempre o aprovado; recusar e deixar à E05. (b) **provedor `TEF` próprio, não integrado** (como o `MANUAL`: sem credencial, ligado por configuração), com a rede/adquirente que o TEF devolveu gravada na transação de cartão (anulável), para a E05 conciliar o "não verificado" pela fonte de transações do adquirente. Alternativa descartada: o código do adquirente com `mode = TEF`, que exige saber o adquirente antes da Q-05. (c) **reembolso manual de recebimento integrado** (pendência da E17): aceito só quando o `payments` prova que não devolve por ele (`PAYMENT_REFUND_NOT_SUPPORTED`, como o cartão TEF até a E19, ou `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`) e sem pedido integrado em andamento; senão `422` apontando para `/refund-requests`. Alternativas descartadas: bloquear sempre (deixaria o TEF sem reembolso até a E19); manter como está. A regra (c) entra na E03. (d) Por organização (orquestrador, I10 da mesma revisão): a tokenização saiu da E03 para a etapa nova **E20**. | (a) e (b) mudam o contrato com os clientes TEF; (c) muda o comportamento do `POST …/refund` publicado. | E03, E05, E17, E19, E20 |
| H15 | **Decidida pelo orquestrador em 2026-11-26, por delegação do usuário** (quarto lote), opção recomendada: a **guarda de PAN** saiu da E03 para a etapa nova **E21**, antes dela, e a E03 passa a depender da E21. Motivo: recontada contra o código na revisão de arquitetura do plano da E03 (rodada 1), a E03 somava cerca de cinco fatias (núcleo da guarda; cobertura de cerca de dez arquivos de DTO e teste de arquitetura; núcleo do TEF; expiração e divergência do TEF; conta e reembolso manual), acima do teto de 3 (mesma razão da H9 à H13). Alternativa descartada: uma fatia de mais de 12 arquivos como exceção. | Só muda a organização; revisável pelo usuário. | E03, E21 |
| H16 | **Decidida pelo usuário em 2026-11-27** (entrevista de abertura do quinto lote, opção recomendada): na E20, o token de cartão fica no `payments` com dono `RESERVATION` + id, e a reserva o associa por um endpoint do `reservations.web` (`POST /reservations/{id}/card-tokens`), que confere a reserva e a permissão e chama a `PaymentsApi`. Aresta nova **`reservations → payments`** (camada inferior, acíclica, permitida pela regra por camadas), acrescentada à tabela da ARCHITECTURE §3.1, ao `ReservationsModule` e ao `ModularityTest` na E20; a ligação com a garantia (`GuaranteeMethod`) fica no `reservations` (E04 ou M8). Alternativas descartadas: dono opaco num endpoint do `payments.web` (o `payments` não confere a reserva nem a permissão dela, e a ligação com a garantia exigiria a aresta depois); passar pela `BillingApi` com o token dono da conta (o `billing` viraria repasse de algo que não é lançamento financeiro). | Se errada, a aresta sai e o endpoint muda de módulo, sem mudar o formato do token. | E20 |
| H17 | **Decidida pelo orquestrador em 2026-11-27, por delegação do usuário** (quinto lote; intervenção humana só para arquitetura), opção recomendada: a E18 foi **dividida**. A E18 fica com o lado `payments` (porta `TerminalProvider` e `FAKE_PSP`, terminais por apelido, intenção Smart POS e pedido `START_TERMINAL_OPERATION`, verificação pela consulta com polling, expiração com prova, aprovado tardio pelo polling e a venda na `card_transaction`); a etapa nova **E22** fica com o webhook do terminal e o Smart POS na conta (pedido de recebimento, envio, leitura, contrato dos clientes). A E19, a E04, a E05 e a E10 passam a depender também da E22. Motivo: recontada contra o código na revisão de arquitetura do plano da E18 (rodada 0, I7), a etapa somava quatro fatias, acima do teto de 3 (mesma razão da H9 à H15). Alternativa descartada: uma fatia de 14 ou 15 arquivos como exceção. | Só muda a organização; revisável pelo usuário. | E18, E22, E19, E04, E05, E10 |
| H18 | **Decidida pelo orquestrador em 2026-11-29, por delegação do usuário** (oitavo lote, cadeia automática; intervenção humana só para arquitetura), opção recomendada: a E19 foi **dividida em três**. A E19 fica com a pré-autorização e a captura no **TEF**, no lado `payments` (pré-autorização reportada pelo cliente em duas fases, captura total ou parcial com liberação da sobra, captura acima do autorizado recusada, liberação sem captura, validade configurável), consumida pela caução da E04; a etapa nova **E24** fica com o cancelamento e o estorno da venda de cartão com aprovação, nos dois modos, pela conta (o `refundSupport` do cartão, o cancelamento da order vencida no terminal e as notas obrigatórias da E22 sobre `chargeStatus`/`held`), e leva o critério `403 APPROVAL_REQUIRED`; a etapa nova **E23** fica com a pré-autorização, a captura e a liberação no **Smart POS** pela porta do terminal e pelo `FAKE_PSP`, e reaproveita a operação de cancelar a order da E24. A E04 e a E10 passam a depender também da E23 e da E24. Motivo: a conferência no código mostrou cerca de sete fatias (agregado da pré-autorização e reporte TEF; captura e liberação TEF; operações novas da porta do terminal e do `FAKE_PSP`; verificação da pré-autorização Smart POS; cancelamento da order vencida; estorno Smart POS pela porta; estorno TEF reportado com aprovação na conta), acima do teto de 3 (mesma razão da H9 à H17). A H13 descartou a divisão por modo porque repetiria pré-autorização e cancelamento em duas etapas; aqui o modelo nasce uma vez na E19 e a E23 só acrescenta o caminho da porta. Alternativas descartadas: dividir só por camada (`payments` × `billing`), que deixaria uma etapa `payments` de cinco fatias; adiar o Smart POS para a E10 (muda escopo: a D2 decide o modo de produção, mas a E18 e a E22 já entregaram o Smart POS no `FAKE_PSP`). | Só muda a organização; revisável pelo usuário. | E19, E23, E24, E04, E10 |
| H19 | **Decidida pelo orquestrador em 2026-11-30, por delegação do usuário** (nono lote, cadeia automática; intervenção humana só para arquitetura), opção recomendada: a E24 foi **dividida por modo**. A E24 fica com o **Smart POS** (cancelar a order na porta do terminal e no `FAKE_PSP`, a order da intenção vencida cancelada no terminal, o estorno da venda Smart POS pela operação do adquirente com verificação pela consulta, o estorno pela conta com aprovação no pedido de reembolso integrado da E17, a regra da H14 c para o Smart POS e as notas obrigatórias da E22 no contrato); a etapa nova **E25** fica com o estorno da venda **TEF** reportado pelo cliente em duas fases (H14 a), pela conta com aprovação, e a H14 c para o TEF. A E04 e a E10 passam a depender também da E25. Motivo: a conferência no código mostrou cerca de cinco fatias (cancelamento da order e vencimento; estorno Smart POS na porta, no pedido e na verificação; estorno TEF reportado em duas fases no `payments`; `billing` para os dois modos; contrato), acima do teto de 3 (mesma razão da H9 à H18). Os dois modos de estorno não compartilham mecanismo no `payments` (o Smart POS é escrita no provedor pela order; o TEF é reporte do cliente pelo NSU), então a divisão por modo não repete código, ao contrário do caso que a H13 descartou. Alternativa descartada: dividir por camada (`payments` × `billing`), que deixaria o critério `403 APPROVAL_REQUIRED` sem caminho ponta a ponta na primeira etapa. | Só muda a organização; revisável pelo usuário. | E24, E25, E04, E10 |
| H20 | **Decidida pelo orquestrador em 2026-12-01, por delegação do usuário** (décimo primeiro lote, cadeia automática; intervenção humana só para arquitetura), opção recomendada: a E23 foi **dividida**. A E23 fica com a pré-autorização no **Smart POS** (a operação de pré-autorizar na porta do terminal e no `FAKE_PSP`, a pré-autorização da E19 no modo `SMART_POS` enviada pelos pedidos da E14, a verificação pela consulta com polling e webhook, o vencimento da pendente com a order cancelada no terminal pela operação da E24 e o resultado incerto de cada uma conciliado pela consulta); a etapa nova **E26** fica com o fim da pré-autorização no Smart POS: a captura total ou parcial (a operação de capturar na porta e no `FAKE_PSP`, a intenção de captura ligada à pré-autorização como na E19, o `PaymentSucceeded` do capturado, a sobra liberada, a captura acima do autorizado com o mesmo erro da E19) e a liberação sem captura pela operação de cancelar a order. A E04 e a E10 passam a depender também da E26. Motivo: a conferência no código mostrou cerca de cinco fatias (porta e `FAKE_PSP` da pré-autorização; dono do pedido e envio; verificação, webhook e vencimento; porta e `FAKE_PSP` da captura; captura no `payments`; liberação), recontadas por arquivo no planejamento da E23, acima do teto de 3 (mesma razão da H9 à H19). A API Orders do adquirente de referência (Mercado Pago Point) não documenta pré-autorização nem captura manual para `type: point` (conferido em 2026-12-01): a porta fica neutra, o `FAKE_PSP` segue o padrão de captura manual das Orders online e a E10 confere. Alternativa descartada: dividir por camada de porta × `payments`, que deixaria a primeira etapa sem caminho ponta a ponta. | Só muda a organização; revisável pelo usuário. | E23, E26, E04, E10 |
| H21 | **Decidida pelo orquestrador em 2026-12-01, por delegação do usuário** (décimo segundo lote, cadeia automática; intervenção humana só para arquitetura), opção recomendada: a E04 foi **dividida em três**. A E04 fica com a **caução por cartão integrada na conta** (`billing`): a pré-autorização TEF ou Smart POS do `payments` pedida na conta e vinculada a ela, o reporte TEF pela conta, a captura total ou parcial registrada como recebimento no turno da H4 (ou "a alocar") e a liberação sem captura, e o critério do reembolso com aprovação; a etapa nova **E27** fica com o `frontdesk` (check-in que oferece a caução integrada, check-out que captura só o saldo devido e libera a sobra) e com a caução Pix (cobrança seguida da devolução do excedente); a etapa nova **E28** fica com a renovação na etapa 600 do fechamento, com alerta em falha. O gate E12 passa a depender também da E27 e da E28. Motivo: a conferência no código mostrou cerca de seis fatias (o vínculo da pré-autorização na conta com o reporte TEF; a captura pela conta com o recebimento da H4; a liberação nos dois modos; o check-in e o check-out no `frontdesk`; a caução Pix; a renovação no fechamento com o alerta), acima do teto de 3 (mesma razão da H9 à H20). Alternativa descartada: dividir em duas (`billing` × `frontdesk` com a renovação), que deixaria a segunda com quatro fatias. | Só muda a organização; revisável pelo usuário. | E04, E27, E28, E12 |
| H22 | **Decidida pelo orquestrador em 2026-12-03, por delegação do usuário** (cadeia automática de lotes; intervenção humana só para arquitetura), opção recomendada: a E05 foi **dividida**. A E05 fica com o **núcleo da conciliação**, como a seção dela o descreve: as transações do período pela porta (`TransactionSource` no `FAKE_PSP`) ou por extrato CSV com mapeamento configurável, a execução por período e provedor no fuso do hotel com o resultado gravado, os quatro tipos de divergência, a venda TEF casada marcada como conferida, a consulta e a resolução manual com motivo e trilha, e o job diário opcional com alerta. A etapa nova **E29** fica com as notas "E05" que os handoffs da E01 à E28 acumularam e que mudam estado de intenção, pré-autorização ou pedido: as intenções seguras (Pix `AMOUNT_MISMATCH`/`DUPLICATE_END_TO_END_ID`, Smart POS `MISMATCH`/`UNKNOWN_STATE`/`ORDER_NOT_RECORDED`) e as pré-autorizações seguras, o `PAID_AFTER_EXPIRY`, as divergências gravadas (`ConfirmationDiscrepancy`, `CARD_APPROVED_AFTER_FINAL`, `card_authorization_report` e `tef_refund_report` com `DISCREPANCY`, a M-3 da E24), os pedidos `AWAITING_REFUND` parados, o estorno recusado sem caminho manual, a corrida do par terminal+NSU entre tabelas, a condição do `hold` e os N+1 das listas. O gate E12 passa a depender também da E29. Motivo: a E05 original somava as quatro fatias do núcleo mais cerca de quatro de resolução (contadas pelas notas "E05" de 13 handoffs), acima do teto de 3 (mesma razão da H9 à H21). Na E05, essas situações já aparecem como divergência da execução (transação sem pagamento ou pagamento sem transação); o que muda o estado delas fica com a E29, que reconta e divide de novo se precisar. Alternativa descartada: E05 inteira, com cerca de oito fatias. | Só muda a organização; revisável pelo usuário. | E05, E29, E12 |
| H23 | **Decidida pelo orquestrador em 2026-12-03, por delegação do usuário** (décimo sétimo lote, cadeia automática; intervenção humana só para arquitetura), opção recomendada: a E29 foi **dividida em cinco**, como a nota dela previa. A E29 fica com as **intenções seguras de venda** que estão `PENDING` (Pix `AMOUNT_MISMATCH`/`DUPLICATE_END_TO_END_ID`; Smart POS `MISMATCH`/`UNKNOWN_STATE`/`ORDER_NOT_RECORDED`): confirmar com a prova da conciliação ou encerrar com a prova de que a transação do provedor não paga a intenção, com aprovação de superior, motivo e trilha, e o efeito na conta (pedido de recebimento, acerto e encerramento). As etapas novas: **E30** (pré-autorizações seguras, inclusive com captura ou liberação pendente e a Smart POS vencida que segura valor, e a intenção `SUCCEEDED` sem pagamento no `billing`, D11 da E05); **E31** (divergências gravadas desde a E01 ligadas ao item da conciliação, com resolução, e as intenções seguras depois de finais); **E32** (pedidos parados: `AWAITING_REFUND` com o pedido `FAILED`/`DISMISSED`, `AWAITING_PAYMENT` de cartão com a intenção vencida e o estorno recusado sem caminho manual); **E33** (corrida do par terminal+NSU entre tabelas, `UPDATE` do `hold` condicionado, N+1 das listas e `PixChargeView.held` sem valor padrão). O gate E12 passa a depender também da E30 à E33. Motivo: recontada pelo código, a E29 somava cerca de onze fatias (núcleo e encerramento Pix; confirmação Pix; Smart POS; duas de pré-autorização; a intenção sem pagamento no `billing`; duas de divergências gravadas; duas de pedidos parados; uma técnica), acima do teto de 3 (mesma razão da H9 à H22). Alternativa descartada: dividir por camada (`payments` × `billing`), que deixaria a primeira etapa sem caminho ponta a ponta. | Só muda a organização; revisável pelo usuário. | E29, E30, E31, E32, E33, E12 |
| H24 | **Decidida na execução da E30 em 2026-12-03 (sessão `/dev:etapa`), opção recomendada:** a E30 foi **dividida**. A E30 fica com as **pré-autorizações Smart POS seguras** (`terminal_authorization.held_reason`, inclusive com captura ou liberação pendente e a vencida cuja liberação travou), resolvidas no `payments` com a prova da conciliação e uma consulta nova ao adquirente, como a E29; a etapa nova **E34** fica com a **intenção `SUCCEEDED` sem pagamento na conta** (D11 da E05: evento abandonado no outbox ou recusado pelo `billing`), que é do `billing` e não compartilha mecanismo com a primeira. O gate E12 passa a depender também da E34. Motivo: a conferência no código mostrou cerca de três fatias só nas pré-autorizações (recusas e encerramento; confirmação e captura; contrato e docs) e mais uma ou duas no `billing` (busca dos pedidos de recebimento parados com a intenção paga, registro único, trilha e job), acima do que cabe numa sessão com uma revisão final. Alternativa descartada: E30 inteira, com um diff que cruza `payments` e `billing` sem relação entre as partes. | Só muda a organização; revisável pelo usuário. | E30, E34, E12 |
| H25 | **Decidida pelo usuário em 2026-12-03** (entrevista de decisões, opção recomendada): cada adaptador real foi **dividido** entre o código e a homologação. E09 (Itaú), E10 (Mercado Pago Point) e E11 (NFS-e Nacional) passam a `#pendente`, com os testes de contrato a partir da documentação oficial; a etapa nova **E35** fica com a NFC-e na SEFAZ-MG (a emissão direta da ADR 0027 tem dois destinos); as etapas novas **E36**, **E37** e **E38** ficam com as homologações, `#bloqueada` até as credenciais. O gate E12 passa a depender das três homologações. Alternativas descartadas: etapas inteiras já `#pendente` (fechariam bloqueadas no critério de homologação); manter tudo bloqueado até as credenciais. | Só muda a organização. | E09, E10, E11, E35, E36, E37, E38, E12 |
| H26 | **Ratificadas pelo usuário em 2026-12-03, em bloco** (entrevista de decisões, opção recomendada): as decisões tomadas pelo orquestrador por delegação (H10 a H13, H15, H17 a H24) e as "Decisões para o usuário" dos handoffs da E01 à E30 ficam aceitas pelo usuário. Qualquer uma pode ser reaberta por um ADR novo. Na mesma entrevista, a **H11 b** foi confirmada: sem `cobv` na v1. | Nenhum. | — |
| H27 | **Decidida na execução da E31 em 2026-12-03 (sessão `/dev:etapa` não interativa), opção recomendada:** a E31 foi **dividida em três**. A E31 fica com as **divergências já gravadas** (`confirmation_discrepancy` de todos os tipos, `card_authorization_report` e `tef_refund_report` com `outcome = DISCREPANCY`): listadas com o item da conciliação que as cobre (pela intenção, pela venda, pelo `endToEndId`, pela nossa referência ou pelo NSU) e resolvidas por ciência com motivo e trilha numa tabela *append-only* nova, sem tocar o registro original. As etapas novas: **E39** (as situações que hoje **não gravam** divergência: `Failed` sobre `SUCCEEDED` dá `Unchanged`, o aprovado TEF contraditório a uma recusa do mesmo NSU dá `409` sem rastro, a M-3 da E24 vira `UNKNOWN_OUTCOME`), que exige valor novo de enum no banco; **E40** (intenções seguras depois de finais, com o caminho do dinheiro por devolução ou registro com aprovação). O gate E12 passa a depender também da E39 e da E40. Motivo: recontada pelo código, a E31 somava cerca de seis fatias (listagem e ligação; resolução e contrato; três lacunas de gravação; intenção final segura com devolução ou registro e aprovação), acima do que cabe numa sessão com uma revisão final (mesma razão da H9 à H24). Alternativa descartada: E31 inteira, com um diff que mistura ciência, gravação nova e movimento de dinheiro. | Só muda a organização; revisável pelo usuário. | E31, E39, E40, E12 |
| H28 | **Decidida na execução da E40 em 2026-12-04 (sessão `/dev:etapa` não interativa), opção recomendada:** a E40 foi **dividida**. A E40 fica com as **intenções seguras já finais** (`SUCCEEDED`, `EXPIRED` ou `FAILED` com `held`: o Pix encerrado pela E29 com dinheiro sem dono e o Smart POS segurado depois de final, como a order reembolsada fora do servidor): uma resolução por intenção, com motivo, trilha e aprovação, que tira o `held` e registra o caminho do dinheiro (`CLEARED`, nada a devolver; `RETURNED_OUTSIDE`, devolvido fora do servidor, que no Smart POS confirmado deixa o reembolso manual da conta registrá-lo). A etapa nova **E41** fica com a intenção Smart POS **`PENDING`** `MISMATCH` com pagamento aprovado de outro valor (dívida da E29), que exige mudar o encerramento da E29 (order reembolsada como prova) ou adotar o pagamento de outro valor. O gate E12 passa a depender também da E41. Motivo: a `PENDING` não é "depois de final" e mexe numa regra da E29 (D10), sem mecanismo comum com as finais; juntas passariam de três fatias. Alternativa descartada: E40 inteira. | Só muda a organização; revisável pelo usuário. | E40, E41, E12 |
| D1 | Q-05: qual PSP Pix. **Decidida pelo usuário em 2026-12-03: Itaú** (banco atual do hotel, API Pix padrão BCB). Descartadas: Efí Bank (recomendada pela sandbox, mas exigiria conta nova) e Mercado Pago (Pix fora do padrão BCB). | Credenciais de sandbox pendentes (E36). | E09, E36 Na E09 (decisão do usuário em 2026-12-04, ADR 0028): webhook do Itaú desligado, confirmação só por polling; contrato pelo padrão do BCB, conferido na E36. |
| D2 | Q-05 e Q-13: adquirente e modo de cartão. **Decidida pelo usuário em 2026-12-03 (opção recomendada): Smart POS Mercado Pago Point**; nenhum cliente integra biblioteca TEF (o reporte TEF do servidor continua disponível). Descartadas: TEF com PinPad (biblioteca nativa no desktop Compose e homologação da automação), outro Smart POS (conferência da API do zero) e os dois modos (homologação dobrada). | Captura manual depende de ativação comercial (E10, E37). | E10, E37 |
| D3 | Q-05, Q-02 e Q-03: middleware fiscal, regime tributário, município (emissor nacional ou próprio, ISS, taxa de turismo). **Decidida pelo usuário em 2026-12-03 em parte:** emissão **direta, sem middleware** (pedido de opção gratuita; ADR 0027): NFS-e pelo Emissor Nacional e NFC-e na SEFAZ-MG; município Governador Valadares/MG; regime e ISS **a confirmar com o contador**; Q-04 no padrão (NFC-e agrupada no check-out, café na NFS-e), a validar com o contador na E38. Descartados: Focus NFe, PlugNotas, NFE.io (mensalidade) e só a NFS-e direta. | Sem regime, certificado e credenciamento não há homologação nem validação do arredondamento (RN-02). | E11, E35, E38 |

## Definição global de pronto

- [ ] Pix: cobrança, confirmação por webhook e por polling, e devolução funcionam ponta a ponta com o PSP escolhido em homologação, e o pagamento aparece na conta.
- [ ] Cartão: venda, pré-autorização, captura e cancelamento funcionam no modo escolhido (TEF ou Smart POS) em homologação, sem número de cartão no servidor.
- [ ] Caução: pré-autorização no check-in, captura total ou parcial no check-out, liberação da sobra e renovação no fechamento.
- [ ] Conciliação aponta divergências entre transações do provedor e pagamentos registrados.
- [ ] NFS-e da hospedagem emitida no check-out e NFC-e de A&B disponível para o PDV, com IBS/CBS, autorizadas em homologação pelo Emissor Nacional e pela SEFAZ-MG, emitidas diretamente (ADR 0027).
- [ ] Rejeições e falhas de integração ficam na fila, são reprocessadas e geram alerta.
- [ ] Manutenção herdada do M6 (E13): o primeiro boot com banco novo não registra `WARN` das métricas do fechamento, e os Menores dos roteiros do gate estão corrigidos.
- [ ] Build, testes (incluindo WireMock e Testcontainers), verificação de módulos e verificação do contrato passam; `api/openapi.yaml` atualizado sem *breaking change*.

## Protocolo de execução

Vale para toda execução deste roadmap. O planejamento e a execução de cada etapa são feitos pelo plugin superpowers; este protocolo diz como encadear as etapas e manter o roadmap em dia.

**Papéis**

| Papel | Soul | Usa |
|---|---|---|
| Orquestrador | `orquestrador` (a sessão principal, iniciada com `claude --agent orquestrador`) | este protocolo; atualiza tags e handoffs; roda a verificação mecânica dos testes |
| Planejador | `orquestrador` | `superpowers:writing-plans` |
| Implementador | `desenvolvedor`, subagente por tarefa; tarefas independentes em ondas paralelas | `superpowers:subagent-driven-development`, prompt implementer |
| Testador | `testador`, subagente nas tarefas `Risco: alto`, nas lacunas da revisão e uma vez por etapa | testes, sem tocar em código de produção |
| Revisor de plano | `revisor-arquitetura`, subagente novo por etapa, modelo mais capaz | revisão do plano antes da execução |
| Revisor de tarefa | `revisor-seguranca`, subagente novo por tarefa | revisão da `subagent-driven-development` |
| Revisor final | `revisor-seguranca`, subagente novo, modelo mais capaz | revisão final da `subagent-driven-development` |
| Captura no brain | `brain-escriba` | publica a captura de atualização em `00 Inbox/` |

Souls: este protocolo exige `orquestrador`, `desenvolvedor`, `testador`, `revisor-seguranca` e `revisor-arquitetura`. Não há fallback: se a sessão não roda como `orquestrador` ou alguma dessas souls não está instalada, pare e diga ao usuário para configurar a máquina (skill `configurar-maquina`) ou iniciar com `claude --agent orquestrador`. O caminho inline (`superpowers:executing-plans`) não vale aqui.

**Branch**

- Toda execução acontece no worktree/branch `roadmap/m7-pagamentos-fiscal`, criado ou retomado com `superpowers:using-git-worktrees`. Nunca execute na branch principal (`main`).
- Se a branch já existir com trabalho não integrado, continue nela. Se o lote anterior já foi integrado, crie a branch de novo a partir da `main` atualizada.
- Este roadmap é atualizado dentro da branch: tags e handoffs viajam com o código.

**Por etapa**

1. **Escolha:** a primeira etapa, na ordem do documento, marcada `#pendente` e com todas as dependências `#concluida`. Etapas `#bloqueada` e as que dependem delas ficam para trás.
2. **Conferência:** leia a seção da etapa, os handoffs das dependências e o código que eles citam. Se o código divergiu do que a etapa supõe, o planejador ajusta a etapa ao código e registra o ajuste no handoff, sem parar (sincronização restrita à etapa em execução, ver "Como usar"). Só para e relata a divergência que deixe a etapa sem caminho viável ou exija decisão de arquitetura.
3. **Início:** troque a tag para `#em-andamento` (índice e título).
4. **Plano:** use `superpowers:writing-plans`. A spec é a seção desta etapa mais os documentos citados em "Contexto confirmado"; as "Restrições e invariantes" entram como Global Constraints. Salve em `docs/superpowers/plans/AAAA-MM-DD-m7-pagamentos-fiscal-eNN.md` (AAAA-MM-DD = a data do dia). Antes de executar, o plano passa pela revisão de arquitetura do `orquestrador` (`revisor-arquitetura`); as regras (rodadas, veredito, seção no plano) vivem só nele. A execução já está definida (abaixo): não pergunte ao usuário o método, apenas siga.
5. **Execução:** use `superpowers:subagent-driven-development` com esse plano, executado pelas souls conforme o ciclo por tarefa, a verificação mecânica dos testes e a revisão final da etapa definidos no `orquestrador` (as regras de encaixe vivem só nele). Não invoque `superpowers:finishing-a-development-branch` ao fim da etapa: ele roda uma vez, no fim do lote.
6. **Fechamento:** publique a captura de atualização do brain (bloco "Second Brain"). Marque `#concluida` (índice e título) só com a revisão final limpa e cada critério de aceite verificado com evidência. Diante de impedimento real, marque `#bloqueada` e preencha "Bloqueios" com causa, evidência, impacto e ação de desbloqueio. Preencha "Evidências e handoff". Rulings do ledger que mudam contrato, escopo, segurança, dados ou algo caro de desfazer vão para "Decisões para o usuário".

**Second Brain**

Vale se o `CLAUDE.md` tiver a seção "Conhecimento do projeto no Second Brain"; senão, ignore este bloco.

- O contexto da sessão precisa trazer a linha `BRAIN: carregado (ZenyHotelManager)`, injetada pelo hook. Sem ela, pare e relate.
- Na conferência de cada etapa, leia as notas de tema do brain ligadas a ela (pelo hub `ZenyHotelManager`) e as capturas pendentes do projeto que tratem do assunto: são a referência técnica do projeto. Num handoff antigo, "seção X do `CLAUDE.md`" é a nota de tema correspondente.
- No fechamento de cada etapa que mudou algo descrito no brain (inclusive o estado do roadmap), o orquestrador manda o `brain-escriba` publicar em `00 Inbox/` do vault a captura `ZenyHotelManager - atualização m7-pagamentos-fiscal Eyy`, com o texto novo ou alterado de cada nota afetada e qual nota ele substitui ou complementa; o contrato de agente externo do vault fica com o `brain-escriba`. Nunca edite notas do brain nem registre referência técnica no `CLAUDE.md`.

**Paradas**

Qualquer outra necessidade de intervenção é decidida pelo orquestrador pela opção recomendada, depois de avaliar prós e contras, com a ruling registrada; só decisão de arquitetura ou system design espera o usuário (regras em "Decisões" do `orquestrador`). O lote para ao concluir uma etapa com **Revisão humana: sim**, diante de decisão de arquitetura sem a qual nada mais anda, nas paradas que ficam com o usuário (push, deploy, publicação, instalação na máquina, apagar trabalho fora da etapa, segredo exposto), quando não resta etapa elegível e ao atingir o limite de etapas do prompt. Etapa que fica `#bloqueada` não para o lote: o orquestrador segue para a próxima elegível que não depende dela.

**Fim do lote**

1. Use `superpowers:finishing-a-development-branch` com a integração já decidida: merge local na `main`, conforme o passo de fechamento do `orquestrador` (branch atualizada e com gate verde, `merge --no-ff`, repositório limpo e pronto para o próximo orquestrador). Push e deploy ficam com o usuário: o relatório termina com o comando `git push origin main` pronto.
2. Liste as "Decisões para o usuário" acumuladas, que já foram tomadas pela opção recomendada, com prós e contras, para revisão. As de arquitetura que esperam o usuário vão como entrevista: perguntas de múltipla escolha, cada uma com uma opção recomendada e justificada (no Claude Code, `AskUserQuestion` com a recomendada em primeiro lugar e o rótulo "(Recomendado)"). Registre as respostas no handoff das etapas e em "Hipóteses e decisões em aberto".

## Prompt de execução

```text
Execute o roadmap docs/roadmaps/roadmap-m7-pagamentos-fiscal.md deste repositório seguindo a seção "Protocolo de execução" dele, com o plugin superpowers.

Limite desta execução: no máximo 3 etapas concluídas.

1. Confira a pré-condição do protocolo: esta sessão roda como orquestrador e as souls desenvolvedor, testador, revisor-seguranca e revisor-arquitetura estão disponíveis; se não, pare e diga como resolver. Leia CLAUDE.md (e AGENTS.md, se existir) e, no roadmap, o cabeçalho inteiro, o protocolo e o índice. Se o CLAUDE.md exigir o Second Brain, confira a linha BRAIN: carregado no contexto e leia o hub. Rode git status e git branch -a.
2. Se alguma etapa estiver #em-andamento, retome-a a partir do ledger do superpowers e do handoff; não recomece tarefas já commitadas.
3. Crie ou retome o worktree/branch roadmap/m7-pagamentos-fiscal com superpowers:using-git-worktrees. Não trabalhe na branch principal.
4. Repita, uma etapa por vez: escolha a próxima etapa elegível, marque #em-andamento, planeje com superpowers:writing-plans (spec = seção da etapa + documentos citados), execute com superpowers:subagent-driven-development, feche a etapa (com a captura de atualização do brain) e preencha o handoff conforme o protocolo.
5. Pare nas paradas do protocolo ou ao atingir o limite.
6. No fim, rode superpowers:finishing-a-development-branch com merge local na main, conforme o fechamento do orquestrador: tudo commitado, pronto para git push origin main e o repositório pronto para o próximo orquestrador. Depois, liste as decisões tomadas e apresente como entrevista com opção recomendada só as de arquitetura que esperam por mim.

Qualquer necessidade de intervenção: escolha a opção recomendada depois de uma avaliação crítica dos prós e contras e registre a ruling; intervenção humana só para decisão de arquitetura ou system design. Nunca faça push ou deploy. Não altere tags de etapas que não executou.

Ao parar, responda com: etapas concluídas e o resultado da revisão final de cada uma, a etapa atual e seu estado, o motivo da parada, as etapas #bloqueada com a ação de desbloqueio, a branch e os commits do lote, as capturas do brain publicadas e o próximo passo sugerido.
```

## Índice de etapas

**Manutenção herdada do M6**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E13 | Métricas do fechamento no primeiro boot e Menores dos roteiros do gate | #concluida | — | Boot com banco novo sem `WARN` das métricas e roteiros do gate sem os Menores da M6 E12 |

**Pagamentos**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E01 | Porta de pagamentos e provedor falso | #concluida | — | `PaymentProvider` neutro, ciclo de vida do `PaymentIntent` integrado e adaptador falso testado por WireMock |
| E14 | Envio de pedidos ao provedor | #concluida | E01 | Pedido idempotente enviado por job, retry com backoff, resultado incerto conciliado pela consulta, alerta de falha |
| E02 | Pix no provedor: cobrança, confirmação e expiração | #concluida | E01, E14 | Cobrança com QR Code, confirmação por webhook e polling, expiração, `retry`/`dismiss` dos pedidos |
| E15 | Pix na conta: recebimento no turno | #concluida | E02 | Recebimento Pix na conta e no sinal, pagamento no turno (H4) ou "a alocar", pendência do fechamento |
| E16 | Devolução Pix no provedor | #concluida | E15 | `PaymentsApi` de devolução, envio ao provedor, verificação da situação com cadência, evento de recusa e divergências |
| E17 | Reembolso integrado na conta | #concluida | E16 | Reembolso do `billing` pelo provedor da intenção, com aprovação, registrado na confirmação no turno da H4 ou "a alocar" |
| E21 | Guarda de PAN nos DTOs e no log | #concluida | — | Recusa de sequência que pareça número de cartão nos DTOs de pagamento e máscara no log, nos dois formatos (H15) |
| E03 | Cartão TEF | #concluida | E01, E14, E21 | Cartão reportado pelo cliente (TEF) em duas fases com "não verificado" e reembolso manual só sem devolução pelo provedor (H13, H14, H15) |
| E18 | Cartão Smart POS pelo provedor | #concluida | E03 | Operação no terminal pela porta, resultado pela consulta com polling (H13, H17) |
| E22 | Smart POS: webhook do terminal e recebimento na conta | #concluida | E18 | Aviso do terminal por webhook e Smart POS na conta, pagamento uma única vez (H17) |
| E20 | Token de cartão para garantia | #concluida | E03 | Token do provedor para garantia de reserva, sem PAN (RF-PAG-04, H14 d) |
| E19 | Pré-autorização e captura de cartão no TEF | #concluida | E03, E18, E22 | Pré-autorização TEF reportada pelo cliente, captura total ou parcial com liberação da sobra e liberação sem captura, no `payments` (H13, H18) |
| E24 | Cancelamento e estorno de cartão Smart POS com aprovação | #concluida | E17, E22 | Estorno da venda Smart POS pela conta, com aprovação; cancelamento da order vencida no terminal; `refundSupport` do Smart POS (H18, H19) |
| E25 | Estorno de cartão TEF com aprovação | #concluida | E24 | Estorno da venda TEF reportado pelo cliente em duas fases, pela conta com aprovação; `refundSupport` do TEF (H19) |
| E23 | Pré-autorização no Smart POS | #concluida | E19, E24 | Pré-autorização pela porta do terminal e pelo `FAKE_PSP`, verificação pela consulta, vencimento com a order cancelada (H18, H20) |
| E26 | Captura e liberação da pré-autorização no Smart POS | #concluida | E23 | Captura total ou parcial com a sobra liberada e liberação sem captura, pela porta do terminal e pelo `FAKE_PSP` (H20) |
| E04 | Caução por cartão integrada na conta | #concluida | E02, E03, E15, E16, E17, E18, E19, E22, E23, E24, E25, E26 | Pré-autorização TEF ou Smart POS pedida na conta, captura registrada no turno (H4) e liberação, reembolso com aprovação (H21) |
| E27 | Caução no check-in e no check-out, e caução Pix | #concluida | E04 | Check-in com caução integrada, check-out que captura o saldo devido e libera a sobra, caução Pix com devolução do excedente (H21) |
| E28 | Renovação da caução no fechamento do dia | #concluida | E04 | Etapa 600 do fechamento com as cauções perto do vencimento, idempotente, com alerta em falha (H21) |
| E05 | Conciliação de pagamentos | #concluida | E02, E03, E18, E22 | Transações do provedor (porta ou extrato CSV) × pagamentos, com divergências destacadas, TEF conferido e resolução manual (H22) |
| E29 | Resolução das intenções seguras de venda | #concluida | E05 | Intenção segura Pix ou Smart POS confirmada com a prova da conciliação ou encerrada, com aprovação, motivo e trilha, e liberada na conta (H22, H23) |
| E30 | Pré-autorizações seguras | #concluida | E29 | Pré-autorização Smart POS segura (inclusive com captura ou liberação pendente) confirmada, capturada ou encerrada com a prova da conciliação e a consulta ao adquirente (H23, H24) |
| E31 | Divergências gravadas ligadas à conciliação | #concluida | E29 | As divergências já gravadas (`confirmation_discrepancy`, `card_authorization_report` e `tef_refund_report` com `DISCREPANCY`) ligadas ao item da conciliação, com resolução por motivo e trilha, sem alterar o registro original (H23, H27) |
| E32 | Pedidos parados e reembolso manual com prova da recusa | #concluida | E29 | Saída para `AWAITING_REFUND` e `AWAITING_PAYMENT` parados e reembolso manual com a prova da recusa do provedor (H23) |
| E33 | Corridas, trava do `hold` e consultas por linha | #concluida | E29 | Par terminal+NSU único entre tabelas, `hold` condicionado, listas sem consulta por linha (H23) |
| E34 | Intenção confirmada sem pagamento na conta | #concluida | E29 | Intenção `SUCCEEDED` sem pagamento no `billing` achada e registrada uma única vez na conta, com trilha (H24) |
| E39 | Divergências ainda sem registro | #concluida | E31 | `Failed` sobre `SUCCEEDED`, o aprovado TEF contraditório a uma recusa e a M-3 da E24 gravados como divergência, com a resolução da E31 (H27) |
| E40 | Intenções seguras depois de finais | #concluida | E31 | Intenção `SUCCEEDED`, `EXPIRED` ou `FAILED` com `held` resolvida com motivo e trilha, e o dinheiro que ela aponta com caminho (devolução ou registro) com aprovação (H27) |
| E41 | Intenção Smart POS pendente com pagamento de outro valor | #concluida | E29, E40 | A `MISMATCH` Smart POS `PENDING` com pagamento aprovado de outro valor encerrada ou adotada, com o dinheiro devolvido ou registrado, com aprovação (H28) |

**Fiscal**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E06 | Núcleo fiscal: perfis, documento e fila de emissão | #bloqueada | E02 | `FiscalProfile`, `FiscalDocument` com máquina de estados, `FiscalProvider` falso, fila com reprocessamento |
| E07 | NFS-e da hospedagem no check-out | #pendente | E06 | Emissão por conta ou seleção de lançamentos, IBS/CBS, XML e PDF guardados, vínculo na conta |
| E08 | NFC-e de A&B, relatórios e exportação de XMLs | #pendente | E07 | Serviço de NFC-e para o PDV, NFC-e agrupada no check-out, relatórios e exportação |

**Fornecedores reais**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E09 | Adaptador do PSP Pix Itaú | #concluida | E02 | Adaptador do Itaú (API Pix padrão BCB, OAuth2 e mTLS) com testes de contrato a partir da documentação (D1, H25) |
| E10 | Adaptador do Smart POS Mercado Pago Point | #pendente | E03, E18, E19, E22, E23, E24, E25, E26 | Adaptador da API Orders do Point (venda, pré-autorização, captura, cancelamento, estorno) com testes de contrato (D2, H25) |
| E11 | Adaptador da NFS-e no Emissor Nacional | #pendente | E08 | DPS assinada com o A1, envio, consulta e cancelamento direto no Emissor Nacional, sem middleware (D3, ADR 0027, H25) |
| E35 | Adaptador da NFC-e na SEFAZ-MG | #pendente | E08 | NFC-e 4.00 direto na SEFAZ-MG, QR Code com CSC e contingência offline, sem middleware (D3, ADR 0027, H25) |
| E36 | Homologação do Pix no Itaú | #bloqueada | E09 | Roteiro de homologação com as credenciais de sandbox do Itaú (H25) |
| E37 | Homologação do Smart POS no Mercado Pago | #bloqueada | E10 | Roteiro de homologação com terminal Point em modo PDV e captura manual ativada (H25) |
| E38 | Homologação fiscal: NFS-e Nacional e NFC-e SEFAZ-MG | #bloqueada | E11, E35 | NFS-e e NFC-e autorizadas em homologação, perfis fiscais iniciais e arredondamento validado (H25) |

**Encerramento**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E12 | Gate do marco M7 | #pendente | E04, E05, E13, E20, E27, E28, E29, E30, E31, E32, E33, E34, E36, E37, E38, E39, E40, E41 | Definição global de pronto verificada ponta a ponta em homologação |

---

## E13 — Métricas do fechamento no primeiro boot e Menores dos roteiros do gate — #concluida

**Objetivo:** o primeiro boot com banco novo deixa de registrar o `WARN` das métricas do fechamento do dia, e os roteiros do gate em `docker/gate/` deixam de ter os Menores apontados na M6 E12 e herdados do M5.

**Por que agora:** decisão do usuário H8 a. As métricas de integração de `payments` (E01) e `fiscal` (E06) seguem o mesmo padrão de leitura agendada e devem nascer tratando "hotel ainda não criado" como "sem dado"; o gate do M7 (E12) escreve o `m7-roteiro.sh` sobre a `lib-roteiro.sh`, que precisa estar corrigida antes.

**Dependências:** nenhuma dentro deste roadmap; exige o gate do M6 concluído (atendido).

**Escopo:**

- `endofday`: o `refresh` agendado do `EndOfDayMetrics` roda antes de o hotel existir e cai em `IllegalStateException`, com um `WARN` e os gauges `NaN` por até 30 s (`zeny.endofday.metrics.refresh-interval`). O hotel ainda não criado passa a ser "sem dado", sem `WARN`; qualquer outra falha da leitura continua `WARN`, só com a classe da exceção. O como (atraso inicial ou consulta explícita) é decisão do plano, registrada no handoff como o padrão das métricas de integração do M7.
- `docker/gate/`: a entrada do `EndOfDayMetrics` sai da `WARN_ALLOWED` do `m5-roteiro.sh` e do `m6-roteiro.sh` e da tabela "WARN e ERROR esperados" do `docker/gate/README.md`.
- Menores dos roteiros (handoffs da M6 E12 e da M5 E12):
  - a varredura procura os bytes crus e não acharia um valor não-ASCII escapado pelo encoder do log JSON (como `Rua das Acácias` com `á`);
  - o `m6-roteiro.sh` tem um laço de espera próprio, fora da `lib-roteiro.sh`, e um `RES_ID` global;
  - as linhas do log da `api` fora do JSON só são contadas, sem conferência;
  - o `gate.env` é sobrescrito quando duas execuções usam o mesmo workdir;
  - o mock da FNRH monta a resposta por templating sem escape JSON;
  - o `@tsv` dobra as barras (Menor da M6 E12).

**Fora de escopo:** o `WARN` do PDFBox (fonte substituta), que continua esperado; o `m7-roteiro.sh` e o `run-gate.sh … m7` (E12); os Menores de teste da M6 E13 (filtros por `step_name`, asserções do `EndOfDayReportingIdentityTest` e do `EndOfDayPreE13VariantsTest`, `readTimeout` do `SerproFnrhGatewayAttackTest`), que ficam para quem tocar nesses testes; as dependências (M8 E17, H8 b).

**Critérios de aceite:**

- [ ] Com banco novo, o log da `api` do boot até o hotel existir não tem `WARN` do `EndOfDayMetrics`, e os gauges ficam `NaN` até a primeira leitura válida (teste).
- [ ] Uma falha real da leitura (por exemplo, o banco indisponível) continua dando `WARN` com a classe da exceção e sem mensagem do banco (teste).
- [ ] A `WARN_ALLOWED` dos dois roteiros e a tabela do `docker/gate/README.md` não têm mais a entrada do `EndOfDayMetrics`, e os roteiros do M5 e do M6 rodam num banco novo com 0 falhas, 0 `ERROR`, nenhum `WARN` fora da lista e sobras 0/0/0.
- [ ] A varredura acusa um valor registrado como `secret` também na forma escapada pelo encoder JSON; a prova (um valor não-ASCII semeado de propósito e acusado) fica no handoff.
- [ ] O `m6-roteiro.sh` usa a espera da `lib-roteiro.sh` e não tem mais `RES_ID` global.
- [ ] As linhas fora do JSON no log da `api` passam pela revisão do log e pela varredura, não só pela contagem.
- [ ] Duas execuções do `run-gate.sh` no mesmo workdir não sobrescrevem o `gate.env` uma da outra (recusa ou separação, registrada no handoff).
- [ ] O mock da FNRH escapa em JSON os valores que copia do pedido, e o `@tsv` não dobra as barras.
- [ ] Build oficial passa.

**Validação obrigatória:**

- `./gradlew build` (tabela do `CLAUDE.md`) → sucesso.
- `docker/gate/run-gate.sh` com o roteiro `m5` e depois com o `m6` (workdir fora do repositório, um projeto por execução) → 0 falhas, 0 `ERROR`, nenhum `WARN` fora da lista, sobras 0/0/0.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da M6 E12 ("Decisões para o usuário", item do `EndOfDayMetrics`, e "Menores para o handoff"), o da M5 E12 (Menores do gate) e o `docker/gate/README.md`. O `WARN` aparece nos dois roteiros: o README conta 1 por gate.
- Os testes do componente são o `EndOfDayMetricsTest` e o `EndOfDayMetricsAttackTest`. A primeira leitura antes do hotel não se reproduz no banco compartilhado dos testes, onde o hotel já existe: o plano escolhe como provar o boot com banco novo (banco próprio ou o compose do gate) e registra.
- Os roteiros são scripts do gate, sem teste Gradle: a prova é rodar os dois gates. Os gates nesta máquina levam de 21 a 54 min (ver "Base técnica herdada do M6").

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Esconder uma falha real junto com a do boot: só "hotel ainda não criado" vira "sem dado"; as demais falhas continuam `WARN`, com teste.
- Uma varredura mais larga acusar falso positivo nos gates do M5 e do M6: rodar os dois e registrar no handoff.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-21-m7-pagamentos-fiscal-e13.md` (2 fatias). Revisão de arquitetura **dispensada**: sem ADR, contrato, persistência, fronteira de módulo nem peça nova de runtime; a revisão final conferiu a dispensa contra o diff e a manteve.
- Commits (branch `roadmap/m7-pagamentos-fiscal`, base `1aa135f`): Task 1 `c50289b`, `7db5349`, `6f5ac4d` (correção da rodada 1); Task 2 `3c0aa00`, `51db7d1`, `a70a9ac` (rodadas 1 e 2); testador `643c83c`; correção do fim da etapa `63ecaba`.
- Revisão final (`revisor-seguranca`, opus): **aprovado com ressalvas** no `a70a9ac` (0 Crítico; I1, lacuna de teste do ramo "ISE com perfil presente", levado ao testador); re-revisão escopada de `a70a9ac..63ecaba`: I1 resolvido, testes do testador corretos, 0 Crítico/Importante, todas as rulings aceitas, merge condicionado ao m6 verde no `63ecaba` (atendido, abaixo). Revisões de fatia: Task 1 com 1 Importante corrigido na rodada 1 (o `profile() == null` também cobria hotel criado e não configurado); Task 2 com 1 Importante corrigido na rodada 2 (login em subshell pelos `await_*` deixava refresh tokens fora da varredura).
- Critérios verificados:
  - Boot com banco novo sem `WARN` do `EndOfDayMetrics` e gauges `NaN` até a primeira leitura: `EndOfDayMetricsHotelMissingTest` e `EndOfDayMetricsHotelMissingEdgeTest` (verdes no gate); nos gates m5 e m6 com banco novo, 0 ocorrência do `EndOfDayMetrics` no log da `api`.
  - Falha real continua `WARN` só com a classe, sem mensagem do banco: casos `DataAccessResourceFailureException`, `QueryTimeoutException` com hotel não configurado, ISE com perfil presente (falha com a mutação `onSuccess = { null }`, prova do testador) e falha da própria `profile()`.
  - `WARN_ALLOWED` dos dois roteiros e tabela do `docker/gate/README.md` sem o `EndOfDayMetrics` (`grep` vazio); m5 no `a70a9ac`: 304 conferências, 0 falhas, 0 `ERROR`, nenhum `WARN` fora da lista (41: 39 do PDFBox e 2 da FNRH), 0 linhas fora do JSON, sobras 0/0/0; m6 no `a70a9ac`: 313/0, idem; m6 de novo no `63ecaba` (depois da mudança no `redact` e no `log_review`): 313 conferências, 0 falhas, 0 `ERROR`, 39 `WARN` do PDFBox aceitos, 0 linhas fora do JSON, sobras 0/0/0.
  - Forma escapada na varredura: `secret` registra o valor cru e as formas do encoder JSON (`JsonValueWriter` do Spring Boot: `\"`, `\\`, controles em `\uXXXX` maiúsculo; `jq` com e sem `-a`); prova pelo `lib-selftest.sh` (`Rua das Acácias` acusado só com `Ac\u00e1cias` no arquivo, e o inverso) e pelo `test/lib-edge-selftest.sh` (controles, DEL, PIN como palavra, corte em 400).
  - `m6-roteiro.sh` sem laço próprio (esperas pelo `poll`) e sem `RES_ID` global (`grep` vazio; a reserva da seção 4 virou `RES1_ID`, estado entre seções como `RES2_ID`; as funções `fnrh_*`/`await_fnrh_*` recebem o id por parâmetro).
  - Linhas fora do JSON: `NON_JSON_ALLOWED` na lib; cada linha é redigida, agrupada e, fora da lista, reprova; a varredura lê o log inteiro (autotestes).
  - `gate.env` no mesmo workdir: **recusa** (trava atômica `.gate.lock` no workdir, com pid, projeto e roteiro; a segunda execução sai 2 sem tocar em nada e imprime o `ps -p` e o `down -v` exatos, com `--env-file`; o `gate-env.sh` publica por `ln` e recusa env existente); provado pelo `test/run-gate-selftest.sh` (42/0, `run-gate.sh` real com docker falso, inclusive TERM no meio).
  - Mock da FNRH com o helper `toJson` do WireMock (sem escape HTML) nos três mapeamentos que copiam valor do pedido (prova com `docker run --rm` da imagem fixada, valor com `"` e `\`); `@tsv` trocado por junção com `\u001f` (sem dobrar barras e sem deslocar campo vazio).
  - Build oficial: `./gradlew build` no `643c83c` → BUILD SUCCESSFUL in 30m 13s, 4895 testes, 0 falhas (vale para o `63ecaba`, que só muda `docker/gate/**`). Autotestes no `63ecaba`: `lib-selftest` 31/0, `test/lib-edge-selftest` 27/0, `test/run-gate-selftest` 42/0. `check_test_integrity.py --base 1aa135f`: nenhum apontamento. `osv-scanner` 2.7.0 (431 + 74 pacotes): 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b, M8 E17).
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis; nenhuma de arquitetura):
  - **Padrão das métricas antes do hotel (D1, como implementado):** a leitura agendada roda normalmente; só uma `IllegalStateException` da leitura com `HotelApi.profile() == null` vira "sem dado" (sem log, leitura anterior mantida); qualquer outra classe vira `WARN` só com a classe, sem consultar o perfil. O plano previa consultar o perfil antes; a consulta no `catch` evita uma leitura a mais por ciclo e não muda o efeito. Limitação aceita: com o hotel criado e não configurado (`profile()` nulo), uma ISE de outra origem também vira "sem dado"; um predicado próprio na `HotelApi` seria mais exato, mas muda a API do `hotel`.
  - **Trava do workdir (D3):** recusa, não separação por projeto (a saída do roteiro também ficaria em disputa).
  - **Linhas fora do JSON (D4):** passam a reprovar o gate quando fora da `NON_JSON_ALLOWED` (antes, só contadas).
- Notas para a próxima etapa:
  - E01 (`payments`) e E06 (`fiscal`): métricas que dependem do hotel seguem o padrão acima; métricas que não dependem do hotel não consultam a `HotelApi`.
  - E12 (gate do M7, `m7-roteiro.sh`): o `ensure_tokens` não faz login dentro de subshell (`BASH_SUBSHELL`): chame `poll` e `await_*` no nível de topo e leia o `GOT`; rode os três autotestes (`docker/gate/lib-selftest.sh`, `docker/gate/test/lib-edge-selftest.sh`, `docker/gate/test/run-gate-selftest.sh`) antes do `run-gate.sh`; rode os roteiros m5 e m6 de novo (o m5 não foi rodado depois da correção do `redact`/`log_review`, ruling aceita pela revisão).
  - Menores abertos, sem efeito no produto: trava sem pid se um sinal chegar entre o `mkdir` e a gravação do pid (a execução seguinte recusa e diz como limpar); comentário "com tab" velho em `lib-roteiro.sh` perto do `log_review`; o cache da ordenação do `redact` não vale em subshell (só desempenho); `runCatching` no ramo ISE pega `Throwable`; KDoc de topo do `EndOfDayMetricsHotelMissingTest` fala só em "hotel não criado"; segredo com `\n` dá falso positivo e linha só de espaços ou `\r` conta como inesperada (os dois reprovam, nunca escondem); `m5-roteiro.sh` ainda tem laços próprios e `RES_ID` global (fora do critério); um `poll` entre obter e usar um token de aprovação pode renovar a sessão (não verificado).

---

## E01 — Porta de pagamentos e provedor falso — #concluida

**Objetivo:** estender o módulo `payments` de M3 com a porta neutra `PaymentProvider`, o ciclo de vida completo do `PaymentIntent` integrado e um adaptador falso que simula um provedor, testado com WireMock, reaproveitando o padrão de integração de M5.

**Por que agora:** Pix, cartão, caução e conciliação usam a mesma porta e o mesmo ciclo de vida. Fixá-los primeiro evita que cada meio invente o seu.

**Dependências:** nenhuma dentro deste roadmap; exige o gate de M6 concluído. Independente de E06 (podem rodar em branches separadas); sem conflito de arquivos de domínio, conflito possível em `api/openapi.yaml`.

**Escopo:**

- `payments/` (existente desde M3; arquivos novos a criar): porta `PaymentProvider` (criar cobrança Pix, consultar status, devolver, iniciar operação de cartão em terminal remoto, consultar transações para conciliação), seleção do provedor por configuração, credenciais cifradas.
- `PaymentIntent`: estados (criado, pendente, sucesso, falha, expirado, reembolsado parcial/total), expiração, `markSucceeded`/`markFailed`/`refund` (SPEC §8.2.8), idempotência por identificador do provedor; publica `PaymentSucceeded` (já consumido por `billing` desde M3) e eventos de falha/reembolso.
- Infraestrutura de integração (padrão de M5, H2): classificação de falhas com resultado incerto, log de integração redigido, status e métricas. O pedido idempotente com envio por job, o retry com backoff e o alerta direto por `notifications` ficam na E14 (H9).
- Adaptador falso com cliente HTTP real apontado para WireMock nos testes.
- Migração na pasta `payments`.

**Fora de escopo:** fluxos Pix e cartão específicos (E02, E03); adaptadores reais (E09, E10).

**Critérios de aceite:**

- [ ] Testes de domínio cobrem todas as transições do `PaymentIntent`, incluindo transição inválida rejeitada com `code` estável e expiração.
- [ ] Uma confirmação repetida com o mesmo identificador do provedor não muda o estado nem publica um segundo `PaymentSucceeded` (teste).
- [ ] O adaptador falso, testado com WireMock, cobre sucesso e a classificação de falhas (temporária, permanente e resultado incerto) nas chamadas diretas; o envio com retry, backoff e a notificação de erro permanente ficam na E14 (H9).
- [ ] Timeout de leitura numa escrita é classificado como resultado incerto (`UNKNOWN_OUTCOME`) pelo adaptador (teste); a conciliação antes de repetir é da E14 (H9).
- [ ] Credenciais do provedor ficam cifradas no banco, fora da trilha e removíveis por uma ação com trilha; o log de integração não contém credenciais nem dados pessoais (teste).
- [ ] Status e métricas da integração de pagamentos seguem o padrão do M5; a readiness não depende do provedor (`ActuatorExposureTest` intacto).
- [ ] O desenho da porta consta numa matriz em `docs/`, que cruza cada operação com a documentação pública de ao menos um PSP Pix e um adquirente.
- [ ] `ApplicationModules.verify()` passa com `payments` dependendo só de `shared` (a aresta `notifications` entra na E14, H9), dentro da tabela da ARCHITECTURE §3.1.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste (tabela do `CLAUDE.md`) → sucesso.
- Verificação do contrato `api/openapi.yaml` → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da M3 E08 (`docs/roadmaps/roadmap-m3-hospedes-contas.md`, "Notas para o marco M7"): a porta `PaymentProvider`, o `PaymentProviderCode` e o provedor `MANUAL` já existem no `payments` e o `PaymentIntentService.start` já trata `ProviderOutcome.Pending` e `Failed`; falta o caminho de confirmação posterior (caso de uso que trava a intenção, `markSucceeded`/`markFailed` e publica o evento) e o `PaymentSucceededListener` do `billing` hoje **falha** com intenção sem pagamento (H1).
- H2 (decidida em 2026-11-21): o padrão do M5 está em `fnrh`; leia os handoffs da M5 E07 e E08. Nada vai para `shared` nesta etapa (regra de três; a extração é decidida na E06).
- A aresta `payments` → `notifications` já está na tabela da ARCHITECTURE §3.1 e entra no `PaymentsModule` e no `ModularityTest` na E14 (H9), com o alerta de falha.
- As métricas da integração seguem o padrão que a E13 registrar no handoff para a leitura agendada antes de o hotel existir (sem `WARN` no primeiro boot); se a E13 ainda não tiver rodado, siga o critério dela.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Porta desenhada para um único provedor: validar contra dois provedores conhecidos (documentação pública de um PSP e de um adquirente) na investigação.

**Evidências e handoff:**

- **Estado em 2026-11-23:** `#concluida` no segundo lote do M7, retomada do WIP do primeiro lote (interrompido a pedido do usuário em 2026-11-21).
- Plano: `docs/superpowers/plans/2026-11-21-m7-pagamentos-fiscal-e01.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus); a antiga Task 4 virou a **E14** (H9, decisão do usuário).
- Commits (`7239d21..4f85b5a`):
  - Task 1 (ciclo de vida, confirmação, devoluções, divergências): `1601746` (WIP), `f4bddb7`, `53753de` (trava a intenção antes da devolução), `2ffd541` (`@Audited` na confirmação e nas devoluções);
  - Task 2 (configuração cifrada por provedor, permissões, endpoints): `b75453f`, `973cf7d` (testador: lista exata do Gerente no `AuthorizationTest`);
  - Task 3 (porta por capacidades, `FAKE_PSP`, registro de integração, status, métricas, matriz, ARCHITECTURE §12): `738de38`, `505dc93` (nenhum texto do provedor no log nem na exceção);
  - fim da etapa: `14883ea` (testador de etapa: 3 arquivos de teste), `4f85b5a` (migração `V2026_11_21_1300`, corpo > 1 MiB, matriz com o adquirente);
  - documentos do orquestrador: `6a8c5bc` e o fechamento.
- Revisão das fatias (`revisor-seguranca`): Task 1 limpa depois de 2 rodadas (I1 `refundedTotal` com confirmações de devolução simultâneas; F2 `@Audited` exigido pelo `LayerArchitectureTest`); Task 2 aprovada na primeira; Task 3 limpa depois de 1 rodada (I1 `Bearer` reversível não mascarado; I2 nome do pagador ecoado pelo provedor no log).
- Revisão final (`revisor-seguranca`, opus, `7239d21..505dc93`): **aprovado com ressalvas**, 0 Crítico, 1 Importante (matriz sem o cruzamento com um adquirente real), corrigido no `4f85b5a`. Testador de etapa (`14883ea`): 2 defeitos de produção (soma das devoluções fora de READ COMMITTED; corpo acima de 1 MiB aceito), corrigidos no `4f85b5a`. Re-revisão escopada (`505dc93..4f85b5a`, inclui os testes do testador): todos os achados resolvidos, sem Crítico nem Importante novo.
- Critérios verificados:
  - transições do `PaymentIntent` (válidas, inválidas com `PAYMENT_INTENT_INVALID_TRANSITION`, expiração): `PaymentIntentLifecycleTest`;
  - confirmação repetida ou simultânea → uma transição e um `PaymentSucceeded`: `PaymentConfirmationsTest` (barreira, contagem em `shared.event_publication`);
  - adaptador falso pelo WireMock, classificação temporária/permanente/incerta e timeout de leitura numa escrita → `UNKNOWN_OUTCOME`: `FakePspGatewayTest`, `FakePspGatewayEdgeTest`;
  - credencial cifrada, fora da trilha e do log, removível com trilha (`clear-credentials`); log e `integration_call` sem credencial nem dado pessoal: `PaymentProviderSettingsApiTest`, `PaymentProviderSettingsRaceAndMalformedTest`, `FakePspLoggingTest`;
  - status e métricas no padrão do M5, sem `HealthIndicator`: `PaymentProviderStatusApiTest`, `PaymentsMetricsTest`, `ActuatorExposureTest` verde;
  - matriz `docs/payments/provider-port-matrix.md` contra a API Pix do BCB e a API Orders do Mercado Pago Point;
  - `ApplicationModules.verify()` com `payments` → só `shared`: `ModularityTest`;
  - gate `./gradlew build` no `4f85b5a`: BUILD SUCCESSFUL in 29m 31s, 4982 testes, 0 falhas; no `505dc93`: 22m 28s, 4973 testes, 0 falhas. `check-api-breaking.sh` no `505dc93`: sem `ERR`. `check_test_integrity.py --base 7239d21`: nenhum apontamento. `osv-scanner` 2.7.1 (`-L gradle.lockfile -L buildscript-gradle.lockfile`; `-r .` não acha fontes no worktree): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b).
- Decisões para o usuário (tomadas e revisáveis):
  - **H9:** E01 dividida e E14 criada (decisão do usuário).
  - **`FAKE_PSP`** na imagem com trava (decisão do usuário).
  - Identificadores Pix sem afrouxar a regra do M3: `[a-z]{32}` gerado pelo servidor e `endToEndId` em coluna própria (ruling).
  - Estado de devolução derivado, com `SUCCEEDED` imutável (ruling).
  - **Formato estrito do `endToEndId` e do `rtrId`** (E/D + ISPB + `yyyyMMddHHmm` + 11), embora o `openapi.yaml` do BCB os tipe como `[a-zA-Z0-9]{32}`: sustenta a RNF-10 e falha fechado; a E09 confirma com o PSP real e, se preciso, afrouxa o `CHECK` (ruling).
  - **Nenhum texto do provedor** (`detail`, `title`, corpo) no log nem na exceção, só falha estável, status HTTP e operação; o `PaymentProviderMessageSanitizer` foi removido. Mais estrito que a D5 ("mensagem saneada") (ruling).
  - **Devolução fora de READ COMMITTED é recusada pelo banco (`40001`)** pela `V2026_11_21_1300`: a soma ≤ confirmado vale em qualquer isolamento (ruling).
  - Confirmação e devoluções auditadas como ação de sistema (`payments.payment-intent.confirm`, `payments.refund.request/confirm/fail`), como exige o `LayerArchitectureTest` (ruling).
- Notas para a próxima etapa:
  - **E14:** o plano parte da D4 e da D5 da E01; a revisão dela confere a tomada atômica, o `reconciling_until` e o teste concorrente. Inclua o Menor M1 da Task 3: uma exceção de `connections.current(code)` escapa crua do `FAKE_PSP` em vez de virar `INTERNAL_ERROR` (D5).
  - **E02:** o job de vencidas consulta o provedor antes de `expire`; os endpoints de `retry`/`dismiss` são dela. `ConfirmationOutcome` tem a variante `Unchanged(status)` (o `when` precisa tratá-la). Limitar `succeededAt` (`paidAt` do provedor) a `[createdAt, now]`. Confirmação ou falha de devolução já em estado final deve virar divergência, não `IllegalStateException`. O mesmo `endToEndId` em duas intenções deve virar divergência (hoje não há unicidade). Decidir se `PAYMENT_REFUND_EXCEEDS_CONFIRMED` continua cobrindo "intenção não confirmada" antes de publicá-lo na API.
  - **E03:** variante de `Paid` com NSU e terminal; intenção integrada `SUCCEEDED` sem `endToEndId` + `Paid` vira falso `DIFFERENT_END_TO_END_ID`; a API Orders do Mercado Pago usa id `ORD…` (fora do `CHECK` do `remote_ref`), estorno de cartão pela order e só total, e cancelar ainda não tem operação na porta (matriz).
  - **E05:** deduplicar divergências repetidas; `Failed` sobre intenção `SUCCEEDED` hoje é `Unchanged`, sinal útil para a conciliação.
  - **E09:** exigir `https` em `PRODUCTION`; confirmar a estrutura do `endToEndId`/`rtrId` com o PSP real; OAuth2/mTLS.
  - **E12 (gate):** variáveis de ambiente do falso: `ZENY_PAYMENTS_ALLOWFAKEPROVIDER`, `ZENY_PAYMENTS_PIXPROVIDER`, `ZENY_PAYMENTS_PROVIDERS_FAKEPSP_HOMOLOGATIONURL` (o Spring tira o `_` das chaves de mapa). Antes do gate, recusar no boot uma chave de provedor ambígua (Menor M1 da Task 2).
  - **Menores da re-revisão do fim da etapa (para a E02/E04, que publicam a devolução):** a recusa fora de READ COMMITTED usa `40001`, que sugere repetir, mas é determinística no mesmo isolamento (trocar por `0A000` ou ajustar o comentário da `V2026_11_21_1300`); falta teste determinístico de `40001` em REPEATABLE READ e SERIALIZABLE, e o caso concorrente aceita qualquer SQLState; endurecer `SET search_path` nas funções de trigger (vale para todas as pastas).

---

## E14 — Envio de pedidos ao provedor — #concluida

**Objetivo:** enviar ao provedor de pagamentos toda escrita (criar cobrança, devolver, iniciar operação de terminal) como um pedido idempotente, com a referência que o servidor escolhe e repete, enviado fora de transação pelo job ou logo depois do commit, com retry com backoff, resultado incerto conciliado pela consulta antes de repetir, falha parada e visível com `retry`/`dismiss`, e alerta de falha por `notifications` (padrão da ARCHITECTURE §12).

**Por que agora:** nasceu da divisão da E01 (H9). A E02 (cobrança Pix e devolução) e a E03 (Smart POS) enviam pelos pedidos desta etapa.

**Dependências:** E01.

**Escopo:**

- `payments`: `payments.provider_request` (operação, provedor, intenção, devolução, referência idempotente, situação `PENDING → SENT | FAILED | DISMISSED`, tentativas, próxima tentativa, marca de escrita em curso e de conciliação com prazo, id remoto e código da última falha), enfileirado pelo `application`.
- Executor com tomada atômica (compare-and-set em transação própria antes da chamada), job com ShedLock e envio direto depois do commit, retry com backoff limitado, conciliação pela consulta quando a marca de escrita em curso está presente, `retry` e `dismiss` de domínio e serviço com trilha (os endpoints ficam com a E02).
- Alerta `notifications.integration-failure` a quem gere a integração de pagamentos; aresta `payments → notifications` no `PaymentsModule` e no `ModularityTest`.
- Contagem de pedidos por situação no status e na métrica da integração; o job na ARCHITECTURE §13.

**Fora de escopo:** endpoints de `retry`/`dismiss` e o primeiro pedido real (E02); terminal (E03); adaptadores reais (E09, E10).

**Critérios de aceite:**

- [ ] O adaptador falso, testado com WireMock, cobre sucesso, falha temporária com retry e backoff (`1 min × 2^(n−1)` até `1 h`, `FAILED` na 8ª), e erro permanente que gera a notificação `notifications.integration-failure` a quem tem a permissão de gerir a integração de pagamentos; o resultado fica gravado mesmo se o alerta falhar.
- [ ] Timeout de leitura numa escrita vira resultado incerto: nada é reenviado sem conciliar pela consulta ou repetir a mesma referência; a conciliação ambígua falha fechado; uma conciliação abandonada é retomada depois do prazo, sem segunda criação (teste).
- [ ] Envio direto e job no mesmo pedido ao mesmo tempo fazem uma única chamada de criação (teste concorrente).
- [ ] Sem configuração ou desligado, nada sai e nenhuma tentativa é gasta; `retry` e `dismiss` com transições inválidas recusadas por `code` estável, e auditados.
- [ ] `ApplicationModules.verify()` passa com `payments` dependendo só de `shared` e `notifications`, como na tabela da ARCHITECTURE §3.1.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- O plano da E01 (`docs/superpowers/plans/2026-11-21-m7-pagamentos-fiscal-e01.md`, D4 e D5 e a antiga Task 4) já passou pela revisão de arquitetura com este conteúdo; o plano desta etapa parte dele e do handoff da E01.
- Padrão de referência: `FnrhSubmissionSender`, `FnrhSubmissionJob`, `FnrhRetryPolicy` e `FnrhSubmissionPersistence` (nota de tema `ZenyHotelManager - Módulo fnrh`, "Envio assíncrono"); diferença: aqui há dois caminhos de envio (job e envio direto), daí a tomada atômica.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Dois caminhos de envio criando o recurso duas vezes no provedor: tomada atômica e teste concorrente.

**Evidências e handoff:**

- **Estado em 2026-11-23:** `#concluida` no segundo lote do M7.
- Plano: `docs/superpowers/plans/2026-11-23-m7-pagamentos-fiscal-e14.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 1 (`revisor-arquitetura`, opus); a rodada 0 bloqueou com 1 Crítico (marca de escrita sem prazo: o job conciliava e podia reenviar um pedido cuja escrita direta ainda estava no ar) e 5 Importantes, todos corrigidos (prazo único `claim_token`/`claimed_until`, marca só some com prova, `retry` preserva a marca, gravação num bean próprio, `enqueue` derivado do que está gravado).
- Commits (`483aa2f..cace3af` e o commit de fechamento):
  - plano: `c431c50`, `27a8fdb`, `7ca0c65`;
  - Task 1 (tabela, domínio, tomada com prazo, `enqueue`, `retry`/`dismiss`): `e58fd73`, `a73ca6d`, `e73c561`;
  - Task 2 (gravação do resultado, alerta, aresta `payments → notifications`, status e métrica): `dafbe9b`, `d11fb0a`, `ef62fc2`;
  - Task 3 (envio, conciliação, handlers, `pixCharges(code)`, job, §12.2 e §13): `258a5e7`, `f54654f`, `e7d485c`;
  - fim da etapa: `08a37f6`, `121b4e9`, `cace3af` (testador), `2cf922b`, `f11ac1c` (correção).
- Revisão das fatias (`revisor-seguranca`, opus): as três aprovadas na primeira, sem Crítico nem Importante.
- Revisão final (`7ca0c65..e7d485c`): **aprovado com ressalvas**, 0 Crítico, 2 Importantes (teste da conciliação abandonada, que é critério de aceite; contrato de tempo do adaptador na §12.2), resolvidos. Testador de etapa: 1 defeito de produção (a leitura de conexão de um provedor que lança derrubava o `sendDue` inteiro), corrigido no `2cf922b`; redespachado uma vez para os itens de `Riscos:` não atacados (consulta não confiável, autorização, vazamento no alerta e na trilha), sem defeito novo. Re-revisão escopada (`e7d485c..cace3af`): todos os achados resolvidos, sem Crítico nem Importante novo; Menores para a próxima passada: alinhar o KDoc de `ProviderCapability` com a §12.2 sobre a contagem do prazo (desde a tomada); blindar o `PaymentRequestSendDueIsolationTest` e o `sendDue` do `PaymentRequestSenderTest` contra o lote de 50 com o relógio compartilhado adiantado; KDoc de `UNAVAILABLE` ainda diz "esgotada".
- Critérios verificados:
  - WireMock: sucesso; falha temporária com backoff `1 min × 2^(n−1)` até `1 h` e `FAILED` na 8ª; erro permanente com a notificação `notifications.integration-failure` a quem tem `payments.integration.manage`, gravado mesmo com o alerta falhando: `PaymentRequestSenderTest`, `PaymentRequestAlertsTest`, `PaymentRequestRecorderTest`;
  - timeout de leitura numa escrita → nada reenviado sem conciliar; conciliação ambígua falha fechado; conciliação abandonada retomada depois do prazo sem segunda criação: `PaymentRequestReconciliationTest`, `PaymentRequestUntrustedInputTest`;
  - envio direto e job ao mesmo tempo → uma única criação, inclusive com a escrita no ar: `PaymentRequestConcurrencyTest`, `PaymentProviderRequestClaimTest`;
  - sem configuração nada sai e nenhuma tentativa é gasta; `retry`/`dismiss` com transição inválida (`409 PAYMENT_REQUEST_INVALID_TRANSITION`), sem permissão (`403`), auditados: `PaymentRequestSenderTest`, `PaymentRequestsTest`, `PaymentRequestsAuthorizationTest`;
  - `ApplicationModules.verify()` com `payments` → `shared`, `notifications`: `ModularityTest`;
  - gate `./gradlew build`: no `cace3af`: BUILD SUCCESSFUL in 22m 20s, 5096 testes, 0 falhas; no `e7d485c`: 24m 28s, 5074 testes, 0 falhas; `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base 7ca0c65` sem apontamento; `osv-scanner` 2.7.1: 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b).
- Decisões para o usuário (tomadas e revisáveis):
  - **`dismiss` só de `FAILED`** (refina a D4 da E01, que listava `PENDING → DISMISSED`), como no `fnrh`; custo: um `PENDING` de provedor desligado de vez não pode ser encerrado e fica visível no status e na métrica (ruling).
  - **Prazo único de tomada** (`claim_token`, `claimed_until`, `claimed_environment`) no lugar do `reconciling_until` da D4 da E01; a marca só some com prova; `retry` preserva a marca (ruling, pela revisão de arquitetura).
  - **Falha permanente conta a tentativa**, como no `fnrh`; falha local não conta (ruling).
  - **`inFlight`** do status e da métrica conta só `PENDING` e `FAILED`; a série `in_flight` se sobrepõe às situações, documentado, sem renomear (ruling).
  - **`dueIds` só de provedores com conexão**, isolado por provedor (ruling).
  - **Contrato de tempo do adaptador:** a chamada inteira da escrita (autenticação, retries internos, redirecionamentos) cabe em `connect-timeout + read-timeout` contados da tomada; senão o prazo da tomada cresce (ARCHITECTURE §12.2).
  - **H10:** a E02 foi dividida e a E15 criada (decisão delegada pelo usuário em 2026-11-23).
- Notas para a próxima etapa:
  - **E02:** chamar `enqueueCharge` na transação que cria a intenção e `send(id)` depois que ela retorna (nunca num `afterCommit`); estender `ProviderWriteResult` com o QR e o copia-e-cola e gravá-los no `PaymentRequestRecorder.sent`, na mesma transação do `SENT`; **obrigatório com teste:** o envio confere intenção `PENDING` e devolução `REQUESTED` (`REQUEST_INVALID`, só no caminho de escrita) — hoje uma devolução `FAILED` local com o pedido `PENDING` ainda é enviada (teste do testador documenta); falha de gravação persistente hoje consulta para sempre sem `FAILED` nem alerta (contar como `INTERNAL_ERROR` ou alertar depois de N); a leitura do status com contagens também alimenta os gauges da E01 (uma consulta a mais por raspagem); a E02 não emite `PaymentSucceeded` com alvo do `billing` até a E15 (o `PaymentSucceededListener` ainda falha de propósito, H1).
  - **E03:** handler de `START_TERMINAL_OPERATION` (hoje sem `enqueue`; uma operação sem handler ocuparia o lote); alargar o `CHECK` de `remote_ref` para o id `ORD…`.
  - **E09:** cumprir o contrato de tempo da §12.2; `NotFound` só com prova do provedor; confirmar se um segundo `PUT /cob/{txid}` é idempotente; passar ao adaptador o ambiente da tomada (hoje lido duas vezes).
  - Menores adiados: o trigger não fixa `attempts = 0`/`last_failure` nulo na saída do `FAILED`; o banco não confere provedor e referência contra a intenção (só a aplicação deriva); propriedades validadas só no boot.

---

## E02 — Pix no provedor: cobrança, confirmação e expiração — #concluida

**Objetivo:** cobrar por Pix no provedor (QR Code e copia-e-cola) a partir de uma intenção de qualquer alvo, confirmar o pagamento automaticamente por webhook ou por consulta periódica e expirar as cobranças vencidas, tudo no `payments`. O recebimento na conta, o turno de caixa (H4) e a devolução com aprovação ficam na E15 (H10).

**Por que agora:** Pix é o meio integrado mais usado e o mais simples de homologar; valida a porta da E01 e o envio da E14 ponta a ponta. O webhook é o primeiro endpoint chamado por terceiro, e o `fiscal` (E06) e o `distribution` (M8 E08) repetem o padrão.

**Dependências:** E01, E14 (H9). Independente de E03 (podem rodar em branches separadas); conflito de edição na configuração do provedor em `payments` e em `api/openapi.yaml`.

**Escopo:**

- `PaymentsApi.startPixCharge` (intenção com o provedor Pix selecionado e `expiresAt`, `enqueueCharge` na mesma transação e envio direto depois que ela retorna) e a leitura da cobrança (`txid`, copia-e-cola, vencimento, situação) na `PaymentsApi`; a leitura HTTP para a recepção é do `billing` (E15).
- `PixCharge` (txid, copia-e-cola, vencimento, endToEndId) gravado com o `SENT` do pedido, estendendo o `ProviderWriteResult` da E14.
- Endpoint de webhook do PSP (H3): cadeia de credencial de serviço (`ServiceCredentialRealm`) com um segredo por provedor gerado pelo servidor e guardado só como hash (geração e troca com `payments.settings.manage` e trilha); o corpo é só um aviso (txid) e a confirmação vem da consulta ao provedor, pelo mesmo caminho do polling; idempotente pelo txid/endToEndId.
- Job de polling com ShedLock (ARCHITECTURE §13) para o modo sem webhook, selecionado por configuração; job de vencidas que consulta o provedor antes de `expire`.
- Endpoints de reenvio e encerramento manual dos pedidos ao provedor (`retry`/`dismiss` da E14, com `payments.integration.manage`), exigidos pela ARCHITECTURE §12.
- Notas herdadas da E01 e da E14: o envio confere intenção `PENDING` e devolução `REQUESTED` (`REQUEST_INVALID`, só no caminho de escrita); `succeededAt` limitado a `[createdAt, now]`; o mesmo `endToEndId` em duas intenções vira divergência; `ConfirmationOutcome.Unchanged` tratado.

**Fora de escopo:** recebimento Pix na conta, turno de caixa (H4), "a alocar", devolução com aprovação e cobrança com vencimento (`cobv`) do sinal de reserva (E15); caução via Pix (E04); adaptador real (E09); cobrança de comanda (M8, usa este serviço).

**Critérios de aceite:**

- [ ] `PaymentsApi.startPixCharge` e `sendPixCharge` devolvem txid, copia-e-cola e vencimento depois do envio direto ao provedor falso (WireMock); intenção que já não está `PENDING` não gera cobrança no provedor (teste).
- [ ] Webhook autenticado dispara a consulta e confirma a intenção uma única vez, com um único `PaymentSucceeded` (teste).
- [ ] Com o modo polling ativo e o webhook desligado, o job confirma a cobrança paga no provedor falso (teste).
- [ ] Webhook e polling simultâneos para a mesma cobrança geram uma única confirmação e um único `PaymentSucceeded` (teste concorrente).
- [ ] Webhook sem autenticação válida → `401`, sem efeito; o endpoint consta em `SecurityConfiguration` e no `ApiSecurityTest` como exceção explícita, sem abrir outro caminho (teste).
- [ ] Cobrança vencida passa a expirada depois da consulta ao provedor e não aceita confirmação posterior sem registro de divergência (teste).
- [ ] `retry`/`dismiss` dos pedidos pela API exigem `payments.integration.manage`, recusam transição inválida com `code` estável e são auditados (teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** sim. Neste lote (2026-11-23), o usuário delegou a revisão humana ao orquestrador pela opção recomendada, com as decisões registradas em "Decisões para o usuário".

**Notas para o plano:**

- A revisão humana vem do webhook: registre o padrão (realm, segredo em hash, corpo só como aviso, confirmação pela consulta) como decisão no handoff, para a E06 e a M8 E08 seguirem.
- Modele txid, endToEndId e estados pelo padrão da API Pix do Banco Central (cob, webhook).
- A E14 deixou: `send(id)` só depois que o método transacional retorna (nunca num `afterCommit`); o `ProviderWriteResult` é estendido e gravado no `PaymentRequestRecorder.sent`, na mesma transação do `SENT`; o job de envio e o de polling não podem disputar a mesma marca (o de polling só consulta).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Confirmação tardia de cobrança expirada: registrar como divergência para a conciliação (E05) em vez de descartar.
- Webhook forjado: o corpo nunca confirma; só a consulta ao provedor confirma (H3).

**Evidências e handoff:**

- **Estado em 2026-11-23:** `#concluida` no segundo lote do M7. **Revisão humana** delegada pelo usuário ao orquestrador neste lote ("pode substituir a revisão humana pela opção recomendada após uma consideração das opções"): o padrão do webhook foi julgado pela revisão de arquitetura do plano (3 rodadas) e pela revisão final; fica como decisão revisável abaixo. O lote parou no limite de 3 etapas, não pela revisão humana.
- Plano: `docs/superpowers/plans/2026-11-23-m7-pagamentos-fiscal-e02.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus); a rodada 0 bloqueou com 8 Importantes (criação da intenção, principal sem UUID, webhook síncrono com 50 consultas, intenção nunca enviada sem vencer, polling sem cadência, devolução `REQUESTED` sem critério, fatias subdimensionadas, padrão fora da ARCHITECTURE) e a rodada 1 com 1 (aviso tardio de cobrança `EXPIRED` descartado).
- Commits (`b08c78b..1496255` e o commit de fechamento):
  - plano: `4120999`, `4d391d1`, `4a5ee70`, `9f5569a`;
  - Task 1 (cobrança Pix, `pix_charge`, `pix_charge_check`, verificações do envio): `ab25b89` (testador inverte o teste da devolução já recusada), `28145e5`;
  - Task 2 (webhook: realm, segredo, aviso assíncrono, verificação que confirma): `ffcf9d2`, `2ffe1b3` (testador: `ApiSecurityTest` por realm), `5a64f0a`;
  - Task 3 (polling com cadência, expiração com prova, confirmação endurecida, API dos pedidos, ARCHITECTURE): `f8da3ac`, `a354f14`, `f7032e0`;
  - fim da etapa: `728367c`, `165e6ec` (testador), `3ea9c06` (testador, redespacho), `60e581e` e `1496255` (correção: ambiente da marca na prova `404`, despacho sem duplicar, `txid` estrito).
- Revisão das fatias (`revisor-seguranca`, opus): Task 1 aprovada na primeira; Task 2 limpa depois de 1 rodada (`PAID_AFTER_EXPIRY` duplicável; `txid` estrito demais para a API do BCB); Task 3 limpa depois de 1 rodada (intenção `PENDING` com divergência gravando a cada rodada do job).
- Revisão final (`9f5569a..f7032e0`): **aprovado com ressalvas**, 0 Crítico, 1 Importante (expiração por `404` ignorava o ambiente da marca), corrigido. Testador de etapa: 10 testes, nenhum defeito de produção; redespachado uma vez para os itens de `Riscos:` não atacados: 1 defeito (`txid` numérico ou booleano coagido para texto pelo Jackson), corrigido no `1496255`. Re-revisão escopada: todos os achados resolvidos, sem Crítico nem Importante novo; sugestões para a próxima passada: a prova `404` não leva o ambiente em que a consulta saiu (corrida de duas trocas de ambiente); um aviso que chega durante uma verificação no ar fica para a cadência; testes marcados deixam pedidos `PENDING` com marca no banco compartilhado.
- Critérios verificados:
  - `startPixCharge`/`sendPixCharge` devolvem txid, copia-e-cola e vencimento pelo `FAKE_PSP`; intenção que já não está `PENDING` não gera cobrança: `PaymentPixChargesTest`, `PaymentRequestSendGapsTest`;
  - webhook autenticado confirma uma vez, com um `PaymentSucceeded`: `PixWebhookTest`;
  - polling ligado e webhook desligado confirma pelo job: `PixChecksJobTest`;
  - webhook e polling simultâneos → um `PaymentSucceeded`: `PixConfirmationConcurrencyTest`;
  - webhook sem autenticação válida → `401`, sem efeito; o realm consta no `ApiSecurityTest` como exceção explícita: `PixWebhookAttackTest`, `ApiSecurityTest`;
  - cobrança vencida expira só com prova e confirmação posterior vira divergência: `PixExpirationTest`, `PixChargeChecksStageGapsTest`;
  - `retry`/`dismiss` pela API com permissão, `code` estável e trilha: `PaymentProviderRequestsApiTest`;
  - gate `./gradlew build`: no `1496255`: BUILD SUCCESSFUL in 27m 4s, 5196 testes, 0 falhas; no `f7032e0`: 24m 44s, 5171 testes, 0 falhas; `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base 9f5569a` sem apontamento; `osv-scanner` 2.7.1: 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b).
- Decisões para o usuário (tomadas e revisáveis):
  - **Revisão humana da E02 delegada ao orquestrador** (instrução do usuário de 2026-11-23); **padrão do webhook adotado:** realm por integração, segredo `zpw_` gerado pelo servidor e guardado só como SHA-256, devolvido uma vez (`no-store`, sem `@Idempotent`), corpo só como aviso, confirmação sempre pela consulta, assíncrono com fallback pelo job, `403` por integração, `204` sem revelar existência. Ressalva da revisão final: o transporte por `Authorization: Bearer` é a hipótese frágil; a E06, a M8 E08 e a E09 conferem o esquema do terceiro antes de copiar.
  - **H10:** E02 dividida e E15 criada (decisão delegada).
  - **`txid` do webhook opcional (1 a 35)**, como na API Pix do BCB; item sem `txid` de cobrança é ignorado e o lote responde `204`; lixo continua `400` (ruling).
  - **Copia-e-cola validado só onde é gravado**; a consulta de confirmação o ignora, para nunca perder um pagamento por causa do QR (ruling).
  - **Divergências deduplicadas** por intenção, tipo e `endToEndId`, com índice único; **intenção `PENDING` com `AMOUNT_MISMATCH` ou `DUPLICATE_END_TO_END_ID` sai da verificação automática** e fica `PENDING` até a conciliação (E05), sem expirar (ruling).
  - **Expiração só com prova**, inclusive para pedido nunca enviado, e respeitando o ambiente da marca (ruling e correção da revisão final).
  - **Limite de corpo só na aplicação** (16 KiB); o proxy Caddy não limita (nota para a E12).
  - **Métricas de webhook e de verificação** adiadas para a E12.
- Notas para a próxima etapa:
  - **E15:** chamar `startPixCharge` na transação do `billing` e `sendPixCharge` depois que ela retorna; mostrar o QR só com a cobrança `PENDING`; não há evento de vencimento (ler `pixCharge().status`); verificar a devolução no provedor e tratar confirmação ou falha de devolução já em estado final como divergência; mostrar ao operador a intenção segurada por divergência.
  - **E05:** tratar a intenção `PENDING` segurada por `AMOUNT_MISMATCH`/`DUPLICATE_END_TO_END_ID` (hoje sem tela nem fluxo) e mudar juntas as duas listas de tipos (Kotlin e SQL; teste do testador as amarra).
  - **E06 / M8 E08:** seguir o padrão do webhook da §12, validando antes o esquema de autenticação do terceiro.
  - **E09:** autenticação real do webhook (mTLS, assinatura) mexe na cadeia do `shared`; `SENT` + `NOT_FOUND` na consulta fica `PENDING` (confirmar o expurgo do PSP real); `NotFound` só com prova.
  - **E12:** limite de corpo no Caddy; métricas de webhook e de verificação; `log.debug` do Jackson no `ApiExceptionHandler` pode citar trecho do corpo (só a classe).
  - Menores adiados: pedido de cobrança vencida sem envio vira `FAILED` e alerta quando a conexão volta (encerrar na transação do `NeverSent`); `destroyMethod = "close"` do executor espera a fila no desligamento; uma migração do E02 falharia num banco local de desenvolvimento que já tenha divergências repetidas (recriar o banco).

---

## E15 — Pix na conta: recebimento no turno — #concluida

**Objetivo:** receber por Pix numa conta (QR Code na tela da recepção) e no sinal de reserva, e registrar o pagamento confirmado de forma assíncrona no turno certo (H4). A devolução integrada ficou na E16 (H11).

**Por que agora:** nasceu da divisão da E02 (H10). Fecha o recebimento Pix ponta a ponta do lado do `billing`; a E16 (devolução), a E04 (reembolso com aprovação) e a E05 (conciliação) partem dela.

**Dependências:** E02.

**Escopo:**

- `billing`: `POST` de recebimento Pix na conta em `/api/v1` (com `Idempotency-Key`), sobre `PaymentsApi.startPixCharge`; o recebimento integrado aceita a intenção `PENDING` e guarda o pedido (conta, forma, turno, depósito) até a confirmação (handoff da M3 E08).
- Sinal de reserva: o mesmo `POST`, com a marcação de depósito (RF-CTA-07), sobre a cobrança imediata com validade de até 7 dias; a cobrança com vencimento (`cobv`) foi adiada para a E09 (H11 b).
- `PaymentSucceededListener` registra o `Payment` com `INSERT … ON CONFLICT (payment_intent_id) DO NOTHING`, em transação própria, no turno da H4: o guardado na cobrança se aberto; senão o turno aberto do mesmo operador; senão "a alocar" (intenção paga, pagamento fora da conta), visível na conta e nas pendências do fechamento; alocação por quem tem `billing.payments.receive`, no próprio turno aberto, com trilha.
- Pendência do fechamento para o pagamento "a alocar" (`EndOfDayPendingKind` novo; a aresta `endofday → reporting` não muda).
- Trava da data (RF-FEC-05): o registro do pagamento e a alocação carimbam por `HotelApi.lockBusinessDate()`.
- Leitura HTTP da cobrança Pix para a recepção, com o QR só enquanto a cobrança está `PENDING` e a marca de cobrança segurada por divergência (handoff da E02).

**Fora de escopo:** devolução integrada, verificação da situação da devolução e divergências de devolução (E16, H11); cobrança com vencimento, `cobv` (E09, H11 b); caução via Pix (E04); adaptador real (E09).

**Critérios de aceite:**

- [ ] `POST` de recebimento Pix na conta exige `Idempotency-Key` e devolve txid, copia-e-cola e vencimento; com a marcação de depósito, o pagamento confirmado nasce como sinal.
- [ ] Confirmação (webhook ou polling) registra exatamente um pagamento na conta-alvo (via `PaymentSucceeded`), no turno de caixa definido pela regra H4, inclusive quando o turno guardado já fechou (teste).
- [ ] Sem turno aberto do operador, a confirmação fica "a alocar", aparece na conta e nas pendências do fechamento, e a alocação registra o pagamento no turno de quem aloca, com trilha (teste).
- [ ] A confirmação concorrente ao avanço da data operacional nunca cai numa data já fechada (`@EndOfDayIntegrationTest`).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da M3 E08 ("Notas para o marco M7") e o da E02.
- Trava da data (M6 E11): o registro do pagamento no `billing` carimba a data operacional por `HotelApi.lockBusinessDate()`, e os turnos de caixa também a travam. A regra do turno (H4) precisa valer também quando a confirmação chega no meio do fechamento. Teste a confirmação concorrente ao avanço no caminho `@EndOfDayIntegrationTest`, nunca no banco compartilhado.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Pagamento registrado num turno já conferido: a H4 nunca muda turno fechado; o "a alocar" leva ao turno aberto de quem aloca.

**Evidências e handoff:**

- **Estado em 2026-11-24:** `#concluida` no terceiro lote do M7.
- Plano: `docs/superpowers/plans/2026-11-24-m7-pagamentos-fiscal-e15.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 1 (`revisor-arquitetura`, opus); a rodada 0 bloqueou com 3 Importantes (risco de parsing ausente em `Riscos:`; view de relatório já filtrada, contra a convenção das views `report_*`; pedido de recebimento específico do Pix, sem a "forma").
- Commits (`a3640a5..6c3d355` e o commit de fechamento):
  - roadmap e plano: `57e3846`, `ec8795c`, `542486e`, `dbf8aec`;
  - Task 1 (pedido de recebimento, `POST` e leitura, `held`): `8e13d6d`, `44776c2`;
  - Task 2 (registro pelo `PaymentSucceeded` no turno da H4, "a alocar", alocação): `2a9575d`, `dbd3828`;
  - Task 3 (view, pendência do fechamento, trava da data, ARCHITECTURE §12.2): `b189ce2`, `2a5011e`, `ecef9a5`, `91dc02c`;
  - fim da etapa: `6c3d355` (testador, 16 testes).
- Revisão das fatias (`revisor-seguranca`, opus): Task 1 limpa depois de 1 rodada (a lista de divergências que seguram a cobrança estava repetida em SQL no `held`, fora da trava contra deriva); Tasks 2 e 3 aprovadas na primeira.
- Revisão final (`a3640a5..91dc02c`): **aprovado com ressalvas**, 0 Crítico, 0 Importante. Testador de etapa: 16 testes em 6 arquivos, nenhum defeito de produção. Re-revisão escopada (`91dc02c..6c3d355`): aprovado com ressalvas, pronto para merge; só Menores.
- Critérios verificados:
  - `POST` com `Idempotency-Key` devolve txid, copia-e-cola e vencimento; com depósito, o pagamento nasce como sinal: `ReceiptRequestsApiTest`, `ReceiptRequestConfirmationTest`;
  - confirmação por webhook e por polling registra exatamente um pagamento, no turno da H4, inclusive com o turno guardado fechado: `ReceiptRequestConfirmationTest`, `ReceiptRequestConcurrencyTest`, `ReceiptRequestAttackTest`;
  - sem turno aberto fica "a alocar", aparece na conta (`GET …/receipt-requests?status=UNALLOCATED`) e nas pendências do fechamento, e a alocação registra no turno de quem aloca, com trilha: `ReceiptRequestAllocationTest`, `UnallocatedReceiptRequestPendingTest`, `EndOfDayUnallocatedReceiptTest`, `UnallocatedReceiptExportTest`;
  - confirmação concorrente ao avanço da data nunca cai em data fechada: `ReceiptRequestBusinessDateConcurrencyTest` (`@EndOfDayIntegrationTest`, duas ordens forçadas por `pg_blocking_pids`);
  - gate `./gradlew build` no `6c3d355`: BUILD SUCCESSFUL in 21m 34s, 5248 testes, 0 falhas (no `91dc02c`: 21m 37s, 5232); `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base a3640a5` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H11 (a):** E15 dividida e E16 criada (devolução integrada). Prós: fatias dentro do teto, revisão por diff menor. Contras: o Pix só fecha ponta a ponta na E16. Custo se errada: só organização.
  - **H11 (b):** `cobv` adiada para a E09; o sinal usa a cobrança imediata com validade de até 7 dias. Prós: nenhum dado pessoal do hóspede vai ao PSP antes de haver fornecedor. Contras: sem vencimento além de 7 dias, multa ou juros. Custo se errada: a E09 implementa a `cobv` (campo novo no `POST`, sem quebra).
  - **Pedido de recebimento neutro** (`billing.receipt_request`, coluna `method`, rota `/receipt-requests`, subobjeto `pix`, pendência `RECEIPT_UNALLOCATED`) em vez de específico do Pix. Prós: a E03 (Smart POS) reusa tabela, regra do turno, view e pendência. Contras: nomes menos diretos. Custo se errada: renomear contrato publicado é *breaking change*.
  - **"Aparece na conta" pela lista de pedidos**, sem total "a alocar" no saldo da conta (o saldo só conta pagamento registrado, RN-03).
  - **Conta encerrada na confirmação → "a alocar"**; a alocação pede a conta reaberta. Não há bloqueio do encerramento de conta com cobrança pendente (ponto que a revisão final deixou para o usuário).
  - **Riscos residuais aceitos** (ARCHITECTURE §12.2): a repetição do `POST` com a mesma chave devolve o copia-e-cola guardado, mesmo com a cobrança já paga; na alocação, a anomalia "pagamento da intenção sem pedido registrado" falha com `500` (inalcançável pelos caminhos públicos).
  - Task 1 com 13 arquivos de produção (teto de 12) aceita; trailer do testador com o modelo real do subagente.
- Notas para a próxima etapa:
  - **E16:** o reembolso na conta só nasce com a devolução confirmada, no turno pela H4; decidir como devolver um recebimento ainda "a alocar"; `PAYMENT_REFUND_EXCEEDS_CONFIRMED` ainda cobre "intenção não confirmada"; conferir também no evento a conta e a finalidade contra o pedido (Menor 2 da revisão final).
  - **E03:** o Smart POS acrescenta a forma ao `CHECK` de `method` e o próprio subobjeto; trocar o `'CASH'` do `ReceiptRequestMigrationAttackTest` por uma forma permitida, para o teste isolar o trigger.
  - **E05:** o `billing` só tira o pedido de `AWAITING_PAYMENT` por `PaymentSucceeded` e recusa evento com valor diferente; ficam para a conciliação a cobrança segurada (`held`) e o `PAID_AFTER_EXPIRY` (pedido `AWAITING_PAYMENT` com o dinheiro recebido, hoje sem pendência no fechamento); tirar o valor padrão `false` de `PixChargeView.held`; N+1 na lista de pedidos (3 consultas por linha).
  - **E04:** a caução por Pix que confirma sem turno aberto cai no "a alocar".
  - **E12:** aviso em tempo real quando um pedido vira `UNALLOCATED` (hoje só o `RECORDED` muda a conta) não existe; decidir se entra.
  - Testes: vários deixam pedidos `UNALLOCATED` no banco compartilhado e no isolado do fechamento; quem afirmar pendências filtra pela própria referência. Não atacado pelo testador: H4 sem outro turno pelo job de polling; anomalia do `addIfAbsent` na alocação; exceção real do `sendPixCharge` pelo HTTP; linha do `day-report.txt`; o teste de corrida da data é só fumaça (as duas ordens determinísticas provam). `scan source -r .` do `osv-scanner` não vê os lockfiles dentro de `.worktrees/`: usar `-L`. Uma execução de `checkOpenApi lint` falhou no `RyukResourceReaper` (Testcontainers) e passou na repetição.

---

## E16 — Devolução Pix no provedor — #concluida

**Objetivo:** pedir pelo `payments` a devolução de um Pix confirmado, enviá-la ao provedor da intenção, acompanhar a situação dela pela consulta e publicar o resultado (confirmada ou recusada) para quem é dono do destino. O reembolso na conta, com aprovação e turno, é da E17 (H12).

**Por que agora:** nasceu da divisão da E15 (H11) e ficou com o lado `payments` na H12. Fecha a porta de devolução da RF-PAG-01; a E17 (reembolso integrado na conta) e a E04 (caução via Pix como cobrança seguida de devolução) partem dela.

**Dependências:** E15.

**Escopo:**

- `PaymentsApi`: pedir a devolução de uma intenção confirmada (pedido da devolução e `enqueueRefund` na mesma transação), enviá-la depois que a transação retorna (como na cobrança) e ler a devolução.
- Evento de devolução recusada pelo outbox, ao lado do `PaymentRefunded`, com o código estável da recusa.
- Verificação da situação da devolução no provedor (`RefundProvider.refundStatus`) por job com ShedLock e cadência, que confirma ou recusa a devolução; devolução cujo pedido ao provedor foi encerrado à mão.
- Confirmação ou recusa observada numa devolução já em estado final vira divergência, não exceção (handoff da E01).
- Códigos de erro da devolução publicáveis: "acima do disponível" separado de "intenção não confirmada" e de "provedor sem devolução".

**Fora de escopo:** reembolso na conta, aprovação, turno de caixa e "a alocar" (E17, H12); endpoint HTTP de devolução (o `billing` é quem expõe, na E17); cobrança com vencimento, `cobv` (E09, H11 b); caução via Pix (E04); estorno de cartão (E03 e E04); adaptador real (E09).

**Critérios de aceite:**

- [ ] Pedir e enviar a devolução pela `PaymentsApi` cria uma única devolução no provedor falso (WireMock), com a referência idempotente do servidor; acima do disponível, intenção não confirmada e provedor sem devolução têm cada um o seu `code` estável (teste).
- [ ] A verificação confirma a devolução `DEVOLVIDO` uma única vez, com um único `PaymentRefunded`; a `NAO_REALIZADO` vira recusada, publica o evento de recusa e devolve o valor ao disponível; a `EM_PROCESSAMENTO` segue pedida, pela cadência (teste).
- [ ] Duas verificações simultâneas da mesma devolução geram um único evento (teste concorrente).
- [ ] Confirmação ou recusa observada numa devolução já em estado final vira divergência, sem exceção e sem segundo evento (teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E01 (devoluções: `PaymentRefunds.request`/`confirm`/`fail`, trava da intenção antes da devolução), da E14 (`enqueueRefund`, `RefundRequestHandler`) e da E02 (verificação pela consulta, cadência, expiração com prova).
- `PAYMENT_REFUND_EXCEEDS_CONFIRMED` cobre hoje também "intenção não confirmada" (handoff da E01): decida antes de publicá-lo na API.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Devolução em processamento por muito tempo no PSP: a verificação segue a cadência e a devolução parada fica visível, sem reembolso na conta até a prova.

**Evidências e handoff:**

- **Estado em 2026-11-26:** `#concluida` no quarto lote do M7 (retomada da parada do terceiro lote, sem recomeçar a Task 1).
- Plano: `docs/superpowers/plans/2026-11-24-m7-pagamentos-fiscal-e16.md`, 2 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus; a rodada 0 bloqueou com 2 Importantes e a rodada 1 com 3, contradições internas criadas pela correção).
- Commits (`d224c37..3f19483` e o commit de fechamento):
  - roadmap e plano: `d278169`, `92f827e`, `13dba19`, `9efbd79`, `3ecf41e`, `bea3b6f`, `c052239`; merge da main na branch: `6e092d6` (conteúdo nulo);
  - Task 1 (pedir, enviar e ler a devolução pela `PaymentsApi`, eventos, `apply` com divergência, `refund_check`): `5d2f03e`, `f3f7e4e`, `e3c22e8`, `3447f1b`;
  - Task 2 (verificação pela consulta, job `payments-refund-checks`, `failUnsent` com prova, ARCHITECTURE §12.2 e §13): `96909f4`, `fc56ac8`, `0518b90`;
  - fim da etapa: `52c0b92` e `3f19483` (testador), `7470d3d` e `3032293` (correção da revisão final).
- Revisão das fatias (`revisor-seguranca`, sonnet): Tasks 1 e 2 aprovadas na primeira, sem Crítico nem Importante.
- Revisão final (`d224c37..0518b90`, opus): **aprovado com ressalvas**, 0 Crítico, 1 Importante: a prova do `404` que recusa uma devolução com pedido `DISMISSED` conferia o ambiente lido antes da consulta, e não a conexão vigente sob a trava do pedido (como a E02 faz); uma troca de ambiente na janela poderia recusar uma devolução existente no PSP e liberar o valor para uma segunda devolução. Corrigido em `7470d3d` (com teste), junto com 2 Menores (cadência da linha sem leitura; correlação pelo id do pedido) e o custo aceito que faltava na ARCHITECTURE. Testador de etapa: 5 testes novos e 3 reforçados (duas `apply` simultâneas, `Discrepancy` pela verificação, corridas verificação × `dismiss`/`retry`/envio, logs), nenhum defeito de produção. Re-revisão escopada (`0518b90..3f19483`): todos os achados resolvidos, sem quebra nova.
- Critérios verificados:
  - pedir e enviar cria uma única devolução no `FAKE_PSP` (WireMock) com a referência do servidor; `PAYMENT_REFUND_EXCEEDS_CONFIRMED`, `PAYMENT_REFUND_INTENT_NOT_CONFIRMED`, `PAYMENT_REFUND_NOT_SUPPORTED` e `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` com nada gravado: `PaymentRefundOrdersTest`;
  - `DEVOLVIDO` confirma uma vez com um `PaymentRefunded`; `NAO_REALIZADO` recusa com `PROVIDER_NOT_DONE`, um `PaymentRefundFailed` e o valor de volta ao disponível; `EM_PROCESSAMENTO` segue pela cadência: `RefundChecksJobTest`, `RefundChecksTest`;
  - duas verificações simultâneas geram um único evento: `RefundCheckConcurrencyTest` (também recusa × envio, verificação × `dismiss`/`retry`/envio, duas `apply`);
  - observação contrária a estado final vira divergência, sem exceção nem segundo evento: `PaymentRefundApplyTest`, `RefundChecksTest` (pela verificação);
  - migração sobre linhas existentes de `confirmation_discrepancy`: `RefundCheckMigrationTest` (no lugar do `PaymentsMigrationTest` que o plano citava: exige banco temporário migrado até a versão anterior; aceito pela revisão);
  - gate `./gradlew build` no `3f19483`: BUILD SUCCESSFUL in 25m 41s, 5297 testes, 0 falhas (no `0518b90`: 23m 43s, 5289); `check-api-breaking.sh` sem `ERR` (contrato sem mudança na etapa); `check_test_integrity.py --base d224c37` sem apontamento (aviso `MERGE_IGNORADO` dos 2 merges de conteúdo nulo, justificado pela revisão); `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, todos anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H12:** E16 dividida e E17 criada (reembolso integrado na conta). Custo se errada: só organização.
  - **Devolução recusada no pedido com o provedor sem conexão** (`422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`) e, com o provedor desligado depois, **recusada sem envio depois de `zeny.payments.refunds.unsent-timeout` (24 h)**, só com prova de que nada saiu. Prós: o valor não fica preso para sempre. Contras: um desligamento de mais de 24 h recusa a devolução e o operador pede de novo.
  - **Pedido `PENDING` com marca de escrita e provedor sem conexão** fica `REQUESTED`, com o valor retido, até a conexão voltar ou o pedido ser encerrado: só a consulta prova que nada saiu (custo aceito na ARCHITECTURE §12.2).
  - **`PaymentRefunded` ganha `refundedAt`** e nasce o evento `PaymentRefundFailed` com `failedAt` (ainda sem ouvinte, então sem publicação guardada no outbox; a E17 cria os ouvintes).
  - Divergências de devolução na tabela das de cobrança, com `refund_id` (alternativa descartada: tabela própria).
  - Desenvolvedor, testador e revisões de fatia em modelo intermediário; o mais capaz só na revisão de arquitetura e na revisão final (o limite de uso derrubou um despacho no terceiro lote).
- Notas para a próxima etapa (além das do plano, "Notas para as próximas etapas"):
  - **E17:** a criação da devolução grava duas entradas de trilha (`payments.refund.request` aninhado e `payments.refund.order`), com o mesmo retrato: decidir se o `billing` precisa de uma só; o `RefundView` do `request` sai com `settledAt` nulo; os eventos só vão ao outbox quando houver ouvinte (os testes contam por coletor `@TransactionalEventListener`).
  - Menores que ficaram: `RefundView` montado em dois lugares; `checks.record` conta uma verificação a mais numa devolução que acabou de ficar final; a janela entre ler a conexão e `failUnsent(NoMark)` (segura para o dinheiro: o envio posterior cai em `REQUEST_INVALID`); o teste do `404` cobre só "sem conexão", não "conexão em outro ambiente"; a contagem de trilha no teste do `NotDone` não tem `count > 0` prévio; nomes qualificados inline no teste de `Discrepancy`.
  - Não atacado pelo testador: `checkDue` × `check` e ShedLock entre instâncias; mutantes; `DISMISSED` com tomada vigente é inalcançável (`provider_request_claim_ck`). Uma rodada de teste falhou por indisponibilidade momentânea do Docker no WSL e passou na repetição.

---

## E17 — Reembolso integrado na conta — #concluida

**Objetivo:** reembolsar pelo provedor, com aprovação, um recebimento integrado da conta, e registrar a linha de reembolso quando a devolução é confirmada, no turno certo (H4).

**Por que agora:** nasceu da divisão da E16 (H12). Fecha o Pix ponta a ponta do lado do `billing` (RF-CTA-15); a E04 (caução via Pix como cobrança seguida de devolução, reembolso com aprovação) parte dela.

**Dependências:** E16.

**Escopo:**

- `billing`: o reembolso de um recebimento cuja intenção é de provedor integrado pede a devolução pela `PaymentsApi` do provedor da intenção original (ação sensível com step-up, RF-CTA-15, com o limite sobre o total reembolsado, contando os pedidos em andamento); o reembolso manual continua para o `MANUAL`.
- Pedido de reembolso guardado até o resultado (conta, recebimento original, valor, motivo, turno, operador e aprovação): a linha de reembolso em `billing.payment` (imutável, RN-03) só nasce com a devolução confirmada (`PaymentRefunded`), no turno pela regra da H4; sem turno aberto fica "a alocar", com alocação e pendência do fechamento, como na E15; a devolução recusada encerra o pedido e devolve o valor ao reembolsável.
- Trava da data (RF-FEC-05): o registro do reembolso e a alocação carimbam por `HotelApi.lockBusinessDate()`.
- A conta mostra o reembolso em andamento (leitura HTTP do pedido de reembolso).

**Fora de escopo:** caução via Pix (E04); estorno de cartão (E03 e E04); adaptador real (E09).

**Critérios de aceite:**

- [ ] Reembolso integrado sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, pede a devolução ao provedor da intenção, auditado; valor acima do reembolsável (contando pedidos em andamento) → erro com `code` estável.
- [ ] A devolução confirmada registra exatamente um reembolso na conta, no turno pela regra da H4, inclusive quando o turno guardado já fechou; sem turno aberto fica "a alocar", aparece na conta e nas pendências do fechamento, e a alocação o registra no turno de quem aloca, com trilha (teste).
- [ ] A devolução recusada não gera linha na conta e devolve o valor ao reembolsável (teste).
- [ ] O reembolso de um recebimento `MANUAL` segue como hoje (teste de regressão).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E15 (pedido de recebimento neutro, regra do turno, "a alocar", ordem das travas, view e pendência) e da E16 (API de devolução, eventos, códigos de erro).
- A linha de reembolso em `billing.payment` tem `payment_intent_id` nulo (`CHECK`): a idempotência do registro pelo evento não pode usar o índice da intenção; use a trava e a situação do pedido de reembolso.
- Decida como devolver um recebimento ainda "a alocar" (nota da E15).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Reembolso registrado num turno já conferido: a H4 nunca muda turno fechado; o "a alocar" leva ao turno aberto de quem aloca.

**Evidências e handoff:**

- **Estado em 2026-11-26:** `#concluida` no quarto lote do M7.
- Plano: `docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e17.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus). A rodada 0 bloqueou com 5 Importantes: risco de parsing ausente; o reembolsável com os pedidos em andamento recusaria o próprio pedido no registro; exportação das pendências sem a aba nova; áreas tocadas sem `PaymentService`/`PaymentPorts` e Task 1 acima do teto; bloquear o `/refund` manual de recebimento integrado é decisão do usuário. A rodada 1 bloqueou com 2 Importantes novos (`paymentId` no corpo pede `400 UNKNOWN_PAYMENT`, não `404`; `reason` obrigatório no schema).
- Commits (`7f0e555..bd01c4d` e o commit de fechamento):
  - roadmap e plano: `b23809b`, `b5782a2`, `7e5436e`, `37fdf2c`, `af267e6`, `2f7e781`;
  - Task 1 (tabela `billing.refund_request`, pedir com step-up e limite, enviar depois da transação, ler): `6567b69`, `dbbd505`;
  - Task 2 (`PaymentRefunded`/`PaymentRefundFailed` na conta, turno da H4, "a alocar", recusa, alocação, `refundable` com os em andamento): `034a9c4`;
  - Task 3 (view `billing.report_refund_requests`, pendência `REFUND_UNALLOCATED`, exportação, `day-report`, trava da data, ARCHITECTURE §12.2): `6d5d15d`, `9ee4f2e` (testador: 3 testes de contrato atualizados de forma aditiva), `02f4714` (orquestrador: permissão na ARCHITECTURE);
  - fim da etapa: `a1bae20` e `bd01c4d` (testador), `3a3540b` (correção da revisão final).
- Revisão das fatias (`revisor-seguranca`, sonnet): Tasks 1, 2 e 3 aprovadas na primeira, sem Crítico nem Importante.
- Revisão final (`7f0e555..02f4714`, opus): **aprovado com ressalvas**, 0 Crítico, 0 Importante; dois Menores corrigidos antes do merge em `3a3540b` (`PaymentRefunded` de pedido `FAILED` agora é anomalia visível, não silêncio; a semântica do `refundableAmount` chega ao contrato pela descrição do `PaymentResponse`). Testador de etapa: 10 testes novos (limite cumulativo com os em andamento, confirmação e recusa pelo job do `payments` com WireMock, `fail` × `allocate` e `confirm` × `fail` concorrentes, campo desconhecido no corpo, motivo fora da trilha, da leitura, da lista e do log) e o PDF do fechamento endurecido; nenhum defeito de produção. Re-revisão escopada (`02f4714..bd01c4d`): todos os achados resolvidos, sem quebra nova.
- Critérios verificados:
  - reembolso integrado sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, pede a devolução ao provedor da intenção, auditado (`billing.refund-request.request` com solicitante e aprovador); acima do reembolsável contando os em andamento → `422 REFUND_EXCEEDS_REFUNDABLE`; o limite `maxAmount` conta os em andamento: `RefundRequestsApiTest`, `RefundRequestAttackTest`;
  - a devolução confirmada registra exatamente uma linha no turno da H4, inclusive com o turno guardado fechado; sem turno ou com a conta encerrada fica "a alocar", aparece na conta (`GET …/refund-requests?status=UNALLOCATED`) e nas pendências do fechamento, e a alocação registra no turno de quem aloca, com trilha: `RefundRequestConfirmationTest`, `RefundRequestAllocationTest`, `RefundRequestConcurrencyTest`, `UnallocatedRefundRequestPendingTest`, `EndOfDayUnallocatedRefundTest`, `UnallocatedRefundExportTest`;
  - a devolução recusada não gera linha e devolve o valor ao reembolsável: `RefundRequestConfirmationTest`, `RefundRequestAttackTest` (pelo job com `NAO_REALIZADO`);
  - o reembolso de recebimento `MANUAL` segue como hoje: `PaymentsApiTest` sem edição;
  - a confirmação concorrente ao avanço da data nunca cai em data fechada: `RefundRequestBusinessDateConcurrencyTest` (`@EndOfDayIntegrationTest`, duas ordens forçadas);
  - gate `./gradlew build` no `bd01c4d`: BUILD SUCCESSFUL in 25m 48s, 5348 testes, 0 falhas (no `02f4714`: 30m 20s, 5337); `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base 7f0e555` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **`/refund` manual em recebimento integrado (decisão de contrato que espera o usuário):** a E17 não mudou o comportamento publicado desde a E15 (o manual continua aceito em qualquer recebimento, agora contando os pedidos em andamento no reembolsável). Alternativas: bloquear sempre (`422`, recomendada pelo revisor de arquitetura); aceitar só quando o `payments` prova que não devolve. Vai à entrevista do fim do lote.
  - **Contrato novo `/folios/{folioId}/refund-requests`** (irmão do `/receipt-requests`), com `paymentId` no corpo; alternativas descartadas: resposta polimórfica no `/refund`; rota aninhada em `/payments/{paymentId}`.
  - **`paymentId` de outra conta → `400 UNKNOWN_PAYMENT`**, não o `422` da regra "Erros" da §7 (H16 do M6), para não revelar recebimento de outra conta.
  - **Alocação do reembolso exige `billing.payments.refund`** (não `receive`), sem novo step-up.
  - **Recebimento "a alocar" não é reembolsável direto:** o operador aloca antes.
  - **`refundableAmount` publicado passa a descontar os pedidos em andamento** (mudança de sentido documentada no contrato).
  - **Trilha tripla por pedido** (uma do `billing`, duas do `payments`) aceita.
- Notas para a próxima etapa:
  - **E03:** `refund_request_method_ck CHECK (method IN ('PIX'))` — um segundo método integrado pede migração; o estorno de cartão é outro contrato.
  - **E04:** a caução por Pix pode usar o pedido de reembolso integrado para devolver o excedente.
  - **E05:** pedidos `AWAITING_REFUND` parados (pedido ao provedor `FAILED`/`DISMISSED`); N+1 da lista de pedidos de reembolso (a `PaymentsApi.refund` por linha).
  - **E12:** aviso em tempo real de pedido `UNALLOCATED`/`FAILED`; pendência para `AWAITING_REFUND` antigo.
  - Defesa em profundidade que ficou para depois: o banco não amarra `refund_request.method`/`deposit` ao recebimento nem `refund_payment_id` ao `refund_of_id` (gatilho sugerido); a soma registrado + em andamento ≤ pago só existe na aplicação, sob a trava da conta.
  - Menores que ficaram: o começo do `request` repete o do `/refund` manual; `@field:Schema` redundante em `refundableAmount`; comentário desatualizado em `RefundRequestAttackTest` (a confirmação depois da recusa agora falha); `makeDue` sem `WHERE` em `payments.refund_check` no teste; fixtures de `INSERT` cru repetidas em três testes; `refundRequests` vazio sem teste.
  - Não atacado pelo testador: a anomalia pelo caminho assíncrono do Modulith (o ouvinte foi chamado direto); o `catch` de `RefundRequestSending` não é alcançável com o provedor fora do ar (o `payments` trata o `503`).

---

## E21 — Guarda de PAN nos DTOs e no log — #concluida

**Objetivo:** rejeitar, com `code` estável, qualquer campo de DTO de pagamento com sequência que pareça número de cartão (Luhn, 13–19 dígitos, inclusive o PAN seguido de CVV ou validade) e mascará-la no log, nos dois formatos (texto no `local`, ECS no `prod`), inclusive na exceção (RNF-10, H15).

**Por que agora:** saiu da E03 (H15); o TEF (E03), o Smart POS (E18), a pré-autorização (E19), o token (E20) e o PDV (M8) herdam a regra, com um teste de arquitetura que acusa DTO novo sem a guarda.

**Dependências:** nenhuma.

**Escopo:**

- `shared` (API pública na raiz): a detecção, a anotação de validação e o tratamento do erro com precedência; a máscara no log estruturado e no texto.
- Cobertura: toda propriedade `String` de DTO de request de `billing.web` e `payments.web`, com teste de arquitetura.

**Fora de escopo:** dados de cartão do TEF (E03); token (E20).

**Critérios de aceite:**

- [ ] Qualquer DTO de pagamento com campo que passe no Luhn com 13–19 dígitos é rejeitado com `code` estável e nada é gravado nem logado em claro (teste).
- [ ] Toda propriedade `String` de DTO de request de `billing.web` e `payments.web` está coberta (teste de arquitetura).
- [ ] O log mascara a sequência na mensagem, nos argumentos e na exceção, no texto e no ECS (teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- O plano da E03 (`docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e03.md`, D1 da rodada 1) e a revisão de arquitetura dele (I1 a I5, m5) já detalham a regra de casamento, a abrangência, a precedência do erro e o mecanismo de log; os testes do M3 que esperam `PAYMENT_INVALID`/`PRE_AUTHORIZATION_INVALID` para um PAN válido mudam de propósito.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Falso positivo do Luhn em texto livre (CNPJ sem máscara, telefone com DDI): a mensagem pede para separar ou mascarar; no log, o falso positivo só esconde dígitos.

**Evidências e handoff:**

- **Estado em 2026-11-27:** `#concluida` no quarto lote do M7.
- Plano: `docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e21.md`, 2 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus). A rodada 0 bloqueou com 6 Importantes (troca "só do código" nos testes do M3 impossível; precedência sem valer para erro de leitura do corpo; descrições publicadas desatualizadas; alternativa do erro sem registro; teste da máscara sem provar a instalação; caução do check-in fora da cobertura) e a rodada 1 com 1 (cobrir o `frontdesk.web` inteiro anteciparia a decisão de escopo do usuário).
- Commits (`d8529ff..1ba4ffa` e o commit de fechamento):
  - roadmap e plano: `d8529ff`, `170aa3b`, `a8bcf1d`, `71327b0`, `e5c752e`;
  - Task 1 (`CardNumbers`, `@NoCardNumber`, `CARD_NUMBER_NOT_ACCEPTED` com precedência, máscara no ECS e no texto): `49dcd90`, `2241ab2` (correção: varredor linear no lugar do prefixo quadrático e da regex que estourava a pilha; validador estrito);
  - Task 2 (anotação em 35 propriedades de `billing.web`, `payments.web` e no `CheckInPreAuthorizationRequest`, teste de arquitetura, contrato e §7/§8.3/§16): `c7e2d85`;
  - fim da etapa: `c9e30ab` e `1ba4ffa` (testador), `a2afbab` (correção da revisão final).
- Revisão das fatias (`revisor-seguranca`, sonnet): Task 1 limpa depois de 1 rodada (1 Importante: custo quadrático em entrada não confiável); Task 2 aprovada na primeira.
- Revisão final (`d8529ff..c7e2d85`, opus): **aprovado com ressalvas**, 0 Crítico, 2 Importantes, corrigidos: um PAN precedido de um grupo de dígitos ("parcela 1 4111 1111 1111 1111") escapava da recusa e era gravado → janelas canônicas a partir de qualquer grupo; o teste de arquitetura não travava o `@Valid` → travas no `@RequestBody` e na cascata. Menores corrigidos: CVV depois do PAN mascarado no log; membros estruturais do ECS (`traceId`, `spanId`, `@timestamp`) preservados; descrições do check-in e do walk-in. Testador de etapa: bordas da regra, cascata de validação, brechas do teste de arquitetura, ECS com o profile `prod`, causa aninhada, precedência em DTO real e pelo caminho do webhook; nenhum defeito de produção. Re-revisão escopada (`c7e2d85..1ba4ffa`): todos resolvidos, sem quebra nova.
- Critérios verificados:
  - DTO de pagamento com campo que passa no Luhn com 13–19 dígitos é recusado com `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco, nada gravado nem logado em claro: `CardNumberGuardApiTest`, `CardNumberGuardPrecedenceApiTest`, `CardNumberGuardValidationTest`, `CardNumbersTest`, `CardNumbersEdgeTest`, `CardNumbersWindowsTest`;
  - toda propriedade de texto dos DTOs de request de `billing.web`, `payments.web` e do `CheckInPreAuthorizationRequest` está coberta, com `@Valid` em cascata: `CardNumberGuardArchitectureTest`;
  - o log mascara mensagem, MDC e exceção (com causas) no ECS e no texto: `CardNumberLogMaskingTest`, `CardNumberLogMaskingProdTest`;
  - gate `./gradlew build` no `1ba4ffa`: BUILD SUCCESSFUL in 33m 19s, 5454 testes, 0 falhas (no `c7e2d85`: 28m 57s, 5402); `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base d8529ff` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H15:** a guarda de PAN saiu da E03 para esta etapa. Custo se errada: só organização.
  - **Erro:** `CARD_NUMBER_NOT_ACCEPTED` no nível do problema, com precedência entre as violações de validação (alternativa descartada: `VALIDATION_FAILED` no problema e o código só no campo). Os testes do M3 que esperavam `PAYMENT_INVALID`/`PRE_AUTHORIZATION_INVALID` para um PAN válido mudaram caso a caso pelo Luhn.
  - **Custos aceitos** (ARCHITECTURE §7 e §16): cerca de 1 em 10 sequências de 13 a 19 dígitos que não são cartão (CNPJ sem máscara, telefone com DDI, lista de grupos de 4 dígitos) é recusada num texto livre; o PAN com dígitos colados no primeiro ou no último grupo escapa; separadores fora de espaço e hífen não são detectados (a guarda protege de acidente, não de evasão); no texto do `local`, `%xEx`/`%rEx`/`%X` não são mascarados; o PAN truncado abaixo de 13 dígitos no DEBUG do Spring sai em claro (só com esse logger em DEBUG; `prod` em INFO).
  - **Para a entrevista do fim do lote:** estender a recusa ao texto livre de `reservations`, `guests` e da recepção; a mensagem única de recusa também nas credenciais do provedor (um segredo não se reescreve); o `IdempotencyFilter` guarda por 24 h um SHA-256 sem chave do corpo (anterior ao M7; PCI pede hash com chave para PAN).
- Notas para a próxima etapa:
  - **E03, E18, E19, E20 e o PDV do M8:** todo DTO de request novo nos pacotes da lista leva `@NoCardNumber` e `@Valid` em cascata (o teste de arquitetura acusa); o M8 acrescenta `pos.web`; os tipos de domínio de cartão chamam `CardNumbers.looksLikeCardNumber` no `init`.
  - **E04:** acrescentar à lista do `frontdesk.web` os tipos de pagamento novos e estender as travas de `@Valid` aos tipos que os carregam (`CheckInRequest`, `WalkInRequest`); o walk-in não tem teste de API da guarda.
  - O `traceId` vindo do cliente (W3C) sai sem máscara no ECS (só o que o cliente injeta de propósito).

---

## E03 — Cartão TEF — #concluida

**Objetivo:** receber cartão integrado pelo modo TEF da ARCHITECTURE §12 — o servidor cria a intenção de cartão e o cliente desktop/PDV executa a transação e reporta o resultado — em duas fases (H14 a), sem que o servidor jamais receba número de cartão ou CVV. A guarda de PAN ficou na E21 (H15). O Smart POS ficou na E18, a pré-autorização, a captura e o cancelamento na E19 (H13), e a tokenização na E20 (H14 d).

**Por que agora:** a caução (E04), o PDV (M8) e as etapas E18 e E19 dependem do modelo de transação de cartão e da guarda PCI desta etapa. A decisão TEF × Smart POS ainda está aberta (D2), então os dois modos ficam prontos atrás da porta.

**Dependências:** E01, E14 (H9), E21 (H15). Independente de E02 (podem rodar em branches separadas); conflito de edição na configuração do provedor em `payments` e em `api/openapi.yaml`.

**Escopo:**

- `CardTransaction` (modo, terminal, tipo, origem, adquirente, NSU, autorização, bandeira, 4 últimos).
- TEF: endpoint para criar o `PaymentIntent` de cartão e endpoint para o cliente reportar o resultado da venda (idempotente por NSU + terminal), com o pagamento marcado como "não verificado" até a conciliação (ARCHITECTURE §12); o registro na conta segue o pedido de recebimento neutro da E15 (forma de cartão no `CHECK` de `method`).
- Provedor `TEF` próprio, não integrado, com a rede/adquirente gravada (H14 b); contrato de duas fases, validade da intenção TEF e divergência do aprovado tardio (H14 a).
- Reembolso manual de recebimento integrado só quando o provedor não devolve (H14 c).

**Fora de escopo:** Smart POS (E18, H13); pré-autorização, captura e cancelamento (E19, H13); tokenização (E20, H14 d); caução e renovação (E04); biblioteca TEF nos clientes; adaptador real (E10).

**Critérios de aceite:**

- [ ] TEF: o cliente reporta o resultado de um `PaymentIntent` de cartão; o reporte repetido com o mesmo NSU + terminal não gera segundo pagamento; o pagamento fica marcado como "não verificado" até a conciliação.
- [ ] Reporte de aprovado com a intenção já final vira divergência registrada, sem `409` (H14 a); a intenção TEF expira pela validade (teste).
- [ ] Reembolso manual de recebimento integrado só passa quando o provedor não devolve e sem pedido em andamento; senão `422` (H14 c, teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.
- Inspeção: busca por colunas `pan`, `card_number` ou `cvv` nas migrações → nenhuma.

**Revisão humana:** não

**Notas para o plano:**

- D2 em aberto: modele o reporte de NSU, autorização e bandeira pelo que integradores TEF conhecidos (SiTef, PayGo) devolvem; o modelo de `CardTransaction` precisa servir à E18 (Smart POS) e à E19 (pré-autorização, captura, cancelamento) sem migração incompatível.
- O M3 já recusa NSU e autorização com mais de 12 dígitos e só guarda bandeira e 4 últimos dígitos (regras de cartão do pagamento manual, nota de tema `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`); a guarda por Luhn da E21 é coerente com essas regras, sem afrouxá-las (H15).
- Handoffs da E01 (variante de `Paid` com NSU e terminal; intenção integrada `SUCCEEDED` sem `endToEndId` + `Paid` vira falso `DIFFERENT_END_TO_END_ID`) e da E15 (pedido de recebimento neutro; trocar o `'CASH'` do `ReceiptRequestMigrationAttackTest` por uma forma permitida quando o `CHECK` de `method` crescer).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- TEF reportado pelo cliente não é verificável pelo servidor: marcação "não verificado" e conciliação (E05) cobrem o risco, conforme ARCHITECTURE §12.

**Evidências e handoff:**

- **Estado em 2026-11-27:** `#concluida` no quarto lote do M7.
- Plano: `docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e03.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus). Na rodada 0 (11 Importantes), duas decisões de system design foram ao usuário, que escolheu as opções recomendadas (H14: contrato TEF de duas fases com divergência; provedor `TEF` próprio com o adquirente gravado; e o reembolso manual de recebimento integrado só quando o provedor não devolve). A tokenização saiu para a E20 (H14 d) e, depois da rodada 1 (3 Importantes), a guarda de PAN para a E21 (H15), já concluída.
- Commits (`179da91..5ee7a73` e o commit de fechamento; plano antes, em `5b12cff..f33ff4b` e `88b8b90`):
  - Task 1 (`payments.card_transaction`, provedor `TEF`, `startCardIntent`, `reportCardResult` com `RECORDED`/`DECLINED`, idempotência e conflitos): `5fafc29`, `07c11d7` (correção: o par já gravado antes do valor; TEF fora da porta genérica; terminal em maiúsculas);
  - Task 2 (job `payments-tef-expiry`, `DISCREPANCY` do aprovado tardio em `confirmation_discrepancy`, `refundSupport`): `bd7294b`;
  - Task 3 (TEF na conta, `card-result` por `code` e estrito, `UNVERIFIED`, reembolso manual H14 c, §12.2): `2afab32` (testador prévio), `a333bb7`, `aa83e9f` (testador: guarda PCI do contrato), `729cef7` (correção: `card-result` delega sempre ao `payments`; corpo estrito);
  - fim da etapa: `7927543`, `0ec7a96`, `fe6478e`, `19438ce`, `5ee7a73` (testador), `a04db6f` e `55320b6` (correções da revisão final).
- Revisão das fatias (`revisor-seguranca`, sonnet): Task 1 limpa depois de 1 rodada (o valor conferido antes do par gravado mandaria desfazer uma venda registrada); Task 2 aprovada na primeira; Task 3 limpa depois de 1 rodada (o `409 NOT_AWAITING` antes da idempotência do `payments`; corpo do `card-result` frouxo).
- Revisão final (`179da91..729cef7`, opus): **aprovado com ressalvas**, 0 Crítico, 2 Importantes no contrato de duas fases (o `403` mandava desfazer; aprovado contraditório a uma recusa do mesmo NSU sem rastro), mais um defeito de PCI achado pelo testador (PAN com CVV colado aceito em `terminalId`/`acquirer` e gravado na tabela *append-only*). Corrigidos em duas rodadas: texto do `403` e do `5xx`; o caso contraditório como custo aceito c2 com teste; `terminalId` e `acquirer` com no máximo 12 dígitos no total, no domínio e no `CHECK`. Re-revisões escopadas: todos resolvidos, sem quebra nova.
- Critérios verificados:
  - TEF: o cliente reporta o resultado de uma intenção de cartão; o reporte repetido com o mesmo NSU + terminal não gera segundo pagamento; o pagamento fica `UNVERIFIED` até a conciliação: `CardPaymentsTest`, `CardReportConcurrencyTest`, `CardReceiptRequestTest`, `CardResultAttackTest`;
  - aprovado com a intenção já final vira divergência registrada, sem `409`; a intenção TEF expira pela validade: `CardDiscrepancyTest`, `TefExpiryJobTest`, `CardResultAttackTest` (corrida reporte × job com duas transações reais);
  - reembolso manual de recebimento integrado só quando o provedor não devolve e sem pedido em andamento: `IntegratedManualRefundTest`, `RefundRequestAttackTest`, `RefundSupportTest`;
  - sem colunas `pan`, `card_number` nem `cvv` nas migrações: `CardTransactionMigrationTest` (inspeção do texto dos `.sql`); nenhuma chave de PAN/CVV no contrato: `PaymentsApiTest`;
  - gate `./gradlew build` no `5ee7a73`: BUILD SUCCESSFUL in 23m 16s, 5540 testes, 0 falhas (no `729cef7`: 21m 59s, 5529); `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base 179da91` sem apontamento (aviso `SEM_SOUL` no `2afab32`, justificado pela revisão); `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada; as do usuário estão na H14):
  - **Contrato por `code` do `card-result`** (detalhamento da H14 a): `RECORDED` confirma; `DISCREPANCY` desfaz se puder; `DECLINED` nada a confirmar; `422 CARD_AMOUNT_MISMATCH` e os `400` desfazem; `409 CARD_REPORT_CONFLICT` não desfaz; `409 CONCURRENT_UPDATE` repete com a mesma chave; `5xx`/timeout repetem com chave nova; `403` não confirma e repete com operador autorizado; `404` desfaz.
  - **Custos aceitos** (§12.2): aprovado na janela até a rodada do job fica `RECORDED`; aprovado contraditório a uma recusa do mesmo NSU dá `409` sem rastro além da linha `DECLINED` (a E05 concilia); o `422 CARD_AMOUNT_MISMATCH` não grava nada; o limite cumulativo do `/refund` manual com pedido em andamento deixou de ser alcançável (a H14 c recusa antes); a recusa TEF exige um pedido novo para outro cartão.
  - **`terminalId` e `acquirer` com no máximo 12 dígitos no total** (regra do M3 para NSU e autorização).
  - **Pontos da E21 decididos por delegação do usuário:** a recusa de PAN não se estende agora ao texto livre de `reservations`, `guests` e da recepção (registrado para o M8: o falso positivo derrubaria check-in; a máscara do log já cobre todos os módulos); a mensagem única de recusa nas credenciais fica; o hash sem chave do `IdempotencyFilter` vai para a M8 E15; tratar `_`, `.` e `/` como separadores no detector genérico fica para o M8.
- Notas para a próxima etapa:
  - **E18:** `mode = SMART_POS` e a `source` do provedor na `card_transaction`; a descrição de `terminalId`/`acquirer` no `CardResultRequest` do OpenAPI sem "no máximo 12 dígitos"; os primeiros dígitos da resposta do adquirente nunca gravados.
  - **E19:** `kind` cresce (o índice único já inclui o `kind`); o estorno de cartão faz o `refundSupport` do TEF virar `SUPPORTED`.
  - **E05:** conciliar o `UNVERIFIED` pela fonte do `acquirer` gravado; as divergências `CARD_APPROVED_AFTER_FINAL`; o aprovado contraditório a uma recusa (c2); o pedido `AWAITING_PAYMENT` de cartão com a intenção vencida; N+1 de `cardTransactions` na listagem de pagamentos.
  - A migração `V2026_11_27_1000` foi editada no lugar na branch: um banco local que já a aplicou precisa ser recriado (checksum do Flyway); o Testcontainers sobe sempre limpo.
  - O commit `2afab32` (testador prévio) tem o `Soul:` fora do bloco de trailers; a autoria está no corpo.

---

## E18 — Cartão Smart POS pelo provedor — #concluida

**Objetivo:** vender por cartão no modo Smart POS da ARCHITECTURE §12, no `payments`: o servidor envia o pedido ao terminal pela API em nuvem do adquirente, atrás da porta `TerminalProvider`, pelos pedidos da E14, e confirma, recusa, vence ou registra a divergência só pela consulta ao provedor, por polling com cadência (H13). O webhook do terminal e o recebimento na conta ficaram na E22 (H17).

**Por que agora:** nasceu da divisão da E03 (H13). A E22 (webhook e conta), a E19 (pré-autorização e captura no terminal) e a E05 (conciliação das transações do adquirente) partem dela.

**Dependências:** E03.

**Escopo:**

- `TerminalProvider` no `FAKE_PSP` (WireMock), no molde da API Orders da matriz `docs/payments/provider-port-matrix.md` (criar, consultar e buscar a operação, `external_reference` com a referência idempotente do servidor, terminal do adquirente), com o mapeamento das situações fechado e situação desconhecida como `UNKNOWN_OUTCOME`; terminais configurados por apelido.
- Intenção Smart POS na `PaymentsApi` e handler de `START_TERMINAL_OPERATION` nos pedidos da E14 (um por intenção), com o `CHECK` de `remote_ref` alargado para o id da operação do adquirente.
- Verificação pela consulta, com cadência e job de polling; confirmação idempotente pelo id do pagamento no provedor, gravada na `card_transaction` da E03; expiração com prova e aprovado tardio achado pelo polling.

**Fora de escopo:** webhook do terminal e recebimento na conta (E22, H17); pré-autorização, captura e cancelamento (E19); adaptador real (E10).

**Critérios de aceite:**

- [ ] Smart POS: pedido enviado ao terminal pelo adaptador falso, com o resultado confirmado pelo polling uma única vez (uma transação `RECORDED`, um `PaymentSucceeded`) (teste).
- [ ] Resposta do provedor que não casa (outra referência, outro valor, situação desconhecida) não confirma nada (teste).
- [ ] Aprovado depois de a intenção vencer, só pelo polling, vira divergência registrada uma vez (teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E02 (webhook por credencial de serviço, verificação pela consulta, cadência) e da E03 (modelo de `CardTransaction`, guarda de PAN). A resposta do adquirente traz `card.first_digits`/`last_digits`: o adaptador nunca grava nem registra os primeiros dígitos (RNF-10).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Resultado incerto do terminal: só a consulta prova; reenvio só com a mesma referência idempotente (ARCHITECTURE §12).

**Evidências e handoff:**

- **Estado em 2026-11-27:** `#concluida` no quinto lote do M7.
- Plano: `docs/superpowers/plans/2026-11-27-m7-pagamentos-fiscal-e18.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus). A rodada 0 bloqueou com 7 Importantes (a `providerReference` com o id da order esbarrava no `CHECK` de 12 dígitos; o pedido de terminal sem referência derivada nem unicidade por intenção; o aprovado tardio dependia só do webhook, contra a RNF-02; a busca da conciliação sem regra de prova; envio e consulta pela seleção em vez do provedor da intenção; o id remoto relido da configuração; a etapa com 4 fatias, dividida pela H17 com a E22) e a rodada 1 com 2 (a situação desconhecida segurava logo na primeira vez; dois nomes de código inexistentes).
- Commits (`3bb83e4..bae9a6f` e o commit de fechamento; plano antes, em `70a9407..3bb83e4`):
  - Task 1 (porta `TerminalProvider`, `FAKE_PSP` de terminal, terminais por apelido): `68fc0f8`;
  - Task 2 (intenção Smart POS, `terminal_operation`, pedido `START_TERMINAL_OPERATION` e envio com conciliação por busca): `82ec013` e `91f3e35` (Menores herdados da Task 1), `0a6014a`, `9e36f64`, `f6c6180`;
  - Task 3 (verificação pela consulta, polling, expiração, aprovado tardio, intenção segura, venda na `card_transaction`, §12.2 e §13): `3c1be4c` (Menores herdados da Task 2), `d5689cb`, `91f5002`, `88f0ab4` (rodada 1), `6af2aeb` (rodada 2);
  - fim da etapa: `513314d`, `a94b443` (testador), `177aeda` (correção da revisão final), `c7cd6d7`, `bae9a6f` (testador, redespacho).
- Revisão das fatias (`revisor-seguranca`): Task 1 (sonnet) aprovada na primeira; Task 2 (opus) aprovada na primeira; Task 3 (opus) limpa depois de 2 rodadas (outro `paymentId` aprovado depois de `SUCCEEDED` sem caminho automático; depois, a intenção segura com o pedido ainda `PENDING` numa corrida passageira).
- Revisão final (`3bb83e4..6af2aeb`, opus): **bloqueada** pelo gate vermelho (o `FakePspGatewayEdgeTest` da E01, sensível ao DNS lento desta máquina) e por 2 Importantes (pedido `DISMISSED` com a marca deixava a venda aprovada invisível para sempre; resposta desconhecida em intenção concluída nunca ficava visível). Corrigidos numa rodada: o testador tornou o teste determinístico sem mudar a asserção; o pedido esgotado (`FAILED` ou `DISMISSED` com a marca) com a order achada segura a intenção (`ORDER_NOT_RECORDED`); a resposta desconhecida segura também a intenção vencida ou confirmada ao fim da janela. Testador de etapa: 13 testes, nenhum defeito de produção; redespachado uma vez para os itens de `Riscos:` (PAN, migração sobre linhas existentes, corrida verificação × expiração, valor monetário). Re-revisão escopada (`6af2aeb..bae9a6f`): **pronta para merge com ressalvas**, sem Crítico nem Importante; o resíduo Menor da zona do `UNKNOWN_STATE` ficou como custo aceito na §12.2, com a correção na E22.
- Critérios verificados:
  - pedido enviado ao terminal pelo adaptador falso e confirmado pelo polling uma única vez (uma `RECORDED`, um `PaymentSucceeded`): `TerminalChecksJobTest`, `TerminalOperationSendTest`, `TerminalOperationReconciliationTest`, `TerminalChecksStageGapsTest` (duas verificações concorrentes);
  - resposta que não casa (outra referência, outro terminal, outro valor, situação desconhecida) não confirma nada: `TerminalOperationMismatchTest`, `TerminalRiskAttacksTest` (±1 centavo, valor fora do formato), `FakePspTerminalWireTest`;
  - aprovado depois de a intenção vencer, só pelo polling, vira divergência uma vez (com o polling ligado e desligado): `TerminalOperationExpiryTest`, `TerminalRiskAttacksTest` (corrida verificação × expiração);
  - PCI: `first_digits` e um PAN de teste não chegam a tabela, trilha, `integration_call`, log nem exceção: `FakePspTerminalWireTest`, `TerminalRiskAttacksTest`; migrações sobre linhas existentes sem reescrita: `SmartPosCardTransactionMigrationTest`, `SmartPosMigrationOverExistingRowsTest`, `TerminalOperationMigrationTest`, `CardTransactionMigrationTest`;
  - gate `./gradlew build` no `bae9a6f`: BUILD SUCCESSFUL in 29m 20s, 5637 testes, 0 falhas (no `6af2aeb`: 5621 testes, 1 falha de ambiente no `FakePspGatewayEdgeTest`, corrigida pelo testador); `check-api-breaking.sh` sem mudança; `check_test_integrity.py --base 3bb83e4` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H17:** a E18 foi dividida e a E22 criada (webhook do terminal e Smart POS na conta). Custo se errada: só organização.
  - **Terminais por apelido na configuração** (`zeny.payments.smart-pos.terminals`), com o id remoto gravado na criação da intenção (alternativa descartada: o cliente mandar o id do adquirente). Um apelido vindo por variável de ambiente chega minúsculo e derruba o boot (falha fechada): configure por arquivo ou `SPRING_APPLICATION_JSON`.
  - **Intenção segura** com três motivos (`MISMATCH`, `UNKNOWN_STATE`, `ORDER_NOT_RECORDED`), que sai da verificação automática e não vence, à espera da conciliação (E05).
  - **Custos aceitos** (ARCHITECTURE §12.2, "Cartão Smart POS (M7 E18)"): a intenção segura fica `PENDING` até a E05; a situação desconhecida é consultada por até a validade mais 1 dia antes de segurar; a order pendente de uma intenção vencida segue viva no terminal até a E19 cancelá-la (um aprovado nela vira divergência); o pedido esgotado com a order achada segura a intenção e um aprovado posterior só aparece na E05; o job com trava de `PT10M`; a intenção confirmada é consultada a cada 30 min por 1 dia (~48 consultas por venda, inclusive com o polling desligado; a cota do adquirente fica para a E10); a zona de hold do `UNKNOWN_STATE` na intenção concluída pode ser pulada por uma cadência (~1 a 2% dos casos), com a correção na E22; `paid_amount` maior que `amount` confirma pelo `amount`.
  - **Falha de ambiente no gate:** o `FakePspGatewayEdgeTest` (E01) foi corrigido pelo testador (prazos de 30 s, mesma asserção) em vez de a etapa ficar `#bloqueada` por uma falha repetida de ambiente.
- Notas para a próxima etapa:
  - **E22:** a correção de uma linha da zona do `UNKNOWN_STATE` (começar em `fim − 2 × 30 min` ou limitar a próxima consulta ao início da zona) e o custo aceito correspondente; segurar também o pedido esgotado cuja busca acha duas orders ou uma que não casa (hoje `StillPending` sem fim); o sentido de `held` numa intenção concluída no contrato dos clientes; `CardVerification.PROVIDER_CONFIRMED`; `markRequested` já marca `PENDING`, `EXPIRED` e `SUCCEEDED` dentro da janela; o conjunto em voo e o executor de verificações compartilhados com o Pix; descoberta dos apelidos e situação do envio no contrato; o `billing.CardMode` ainda sem `SMART_POS`. Lacunas de teste que ficaram: o apelido repontado ou removido (o teste atual passa por construção), a atomicidade da criação, o isolamento do `checkDue` (falta um ponto de injeção).
  - **E19:** cancelar a order no vencimento da intenção; `kind` cresce (o índice do Smart POS já inclui o `kind`); o estorno de cartão faz o `refundSupport` do Smart POS virar `SUPPORTED`.
  - **E05:** casar o Smart POS pelo `provider_payment_id`, pela order e pelo `terminal_ref`; resolver as intenções seguras pelos três motivos.
  - Captura do brain: `00 Inbox/2026-11-27 - ZenyHotelManager - atualização m7-pagamentos-fiscal E18 - 3f456463.md`.
  - **E10:** a busca por `external_reference`, o `X-Idempotency-Key` repetido, o mapeamento das situações, vários pagamentos numa order, `amount` × `paid_amount`, `date_approved` com offset, o limite de dígitos dos ids e a cota do adquirente (notas na matriz da porta).
## E22 — Smart POS: webhook do terminal e recebimento na conta — #concluida

**Objetivo:** receber o aviso do adquirente sobre a operação de terminal por webhook (credencial de serviço da H3, o corpo só como aviso e a confirmação pela consulta da E18) e levar o Smart POS à conta pelo pedido de recebimento neutro da E15, com o pagamento registrado uma única vez (H17).

**Por que agora:** nasceu da divisão da E18 (H17). A E19, a E04 e a E05 precisam do Smart POS na conta.

**Dependências:** E18.

**Escopo:**

- `payments`: `POST /api/v1/payments/webhooks/{code}/terminal` no realm `payments-webhook`, com o segredo do provedor, o limite de corpo e a marca de verificação da E18 (`markRequested`), despachado ao executor de verificações.
- `billing`: pedido de recebimento por cartão com `card: { mode: SMART_POS, terminal }`, envio da operação depois da transação, `card-result` recusado num pedido Smart POS, leitura com o modo, o terminal e a verificação pelo provedor.
- Contrato para os clientes (descoberta dos apelidos de terminal, situação do envio na resposta) e a ARCHITECTURE §12.2.

**Fora de escopo:** pré-autorização, captura e cancelamento (E19); adaptador real (E10).

**Critérios de aceite:**

- [ ] Smart POS: pedido de recebimento enviado ao terminal pelo adaptador falso, com resultado recebido por webhook e, em outro teste, por polling; o pagamento aparece na conta uma única vez, no turno da H4.
- [ ] Webhook e polling simultâneos na mesma operação geram um único pagamento e um único `PaymentSucceeded` (teste concorrente).
- [ ] Webhook sem autenticação válida → `401`; de outro provedor → `403`; sem efeito; sem exceção nova no `ApiSecurityTest` (teste).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o plano e o handoff da E18 (`docs/superpowers/plans/2026-11-27-m7-pagamentos-fiscal-e18.md`, "Notas para as próximas etapas") e o padrão do webhook Pix da E02 (`PixWebhooks`, `PixWebhookController`, `PixWebhookBodyLimit`).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Webhook forjado: o corpo nunca confirma; só a consulta ao provedor confirma (H3).

**Evidências e handoff:**

- **Estado em 2026-11-27:** `#concluida` no quinto lote do M7.
- Plano: `docs/superpowers/plans/2026-11-27-m7-pagamentos-fiscal-e22.md`, 2 fatias. Revisão de arquitetura **aprovada com notas** na rodada 1 (`revisor-arquitetura`, opus). A rodada 0 bloqueou com 4 Importantes de contrato, corrigidos pelas opções recomendadas: a leitura do cartão sem a situação da intenção (agora `chargeStatus`, também no TEF); `held` com dois sentidos (agora só no pedido, com o sentido escrito por combinação com `chargeStatus`); `/card-terminals` no controller errado e sem formato (agora controller próprio, lista de objetos, vazia sem provedor); `422 CARD_TERMINAL_UNKNOWN` contra a §7 (agora `400`, sem exceção nova à regra).
- Commits (`0b356a0..662c4f1` e o commit de fechamento; plano antes, em `0896e6d..0b356a0`):
  - Task 1 (webhook do terminal, resíduos da E18 na verificação, `cardTerminals()`, `400 CARD_TERMINAL_UNKNOWN`): `bf89ace`, `bd084ae`, `cb0202b`, `4ec07af` (a linha do `ApiSecurityTest`, pelo plano);
  - Task 2 (Smart POS na conta, `GET /card-terminals`, §12.2): `bc63877` (Menores herdados da Task 1), `51fc2b8`, `ae55ab1`, `6f9f1c2` (testador: `cardterminalresponse` na lista fechada do `PaymentsApiTest`);
  - fim da etapa: `24b5fed`, `467086a` (testador), `662c4f1` (remissões da §12.2, revisão final).
- Revisão das fatias (`revisor-seguranca`, opus): Task 1 aprovada na primeira; Task 2 aprovada na primeira (com o ajuste do teste do testador, julgado justificado).
- Revisão final (`0b356a0..6f9f1c2`, opus): **aprovada com ressalvas**, 0 Crítico, 0 Importante; o Menor que contradizia a §12.2 do TEF foi corrigido antes do merge. Testador de etapa: 7 testes, nenhum defeito de produção. Re-revisão escopada (`6f9f1c2..662c4f1`): aprovada com ressalvas, Menores só de teste.
- Critérios verificados:
  - pedido de recebimento Smart POS enviado ao terminal pelo adaptador falso, confirmado pelo webhook e, em outro teste, pelo polling; o pagamento na conta uma única vez, no turno da H4: `SmartPosReceiptWebhookTest`, `SmartPosReceiptPollingTest`, `SmartPosReceiptGapsTest`;
  - webhook e polling simultâneos → um pagamento, um `PaymentSucceeded`: `SmartPosConfirmationConcurrencyTest`, `TerminalWebhookConcurrencyTest`;
  - webhook sem autenticação válida → `401`, de outro provedor → `403`, sem efeito; o `ApiSecurityTest` só ganhou o controller novo no conjunto do mesmo realm: `TerminalWebhookAttackTest`, `TerminalWebhookTest`, `TerminalWebhooksDispatchTest`, `TerminalWebhooksOrderingTest`, `ApiSecurityTest`;
  - pedido, leitura e `card-result`: `SmartPosReceiptRequestTest`, `CardTerminalsApiTest`;
  - gate `./gradlew build` no `662c4f1`: BUILD SUCCESSFUL in 29m 14s, 5679 testes, 0 falhas (no `6f9f1c2`: 26m 18s, 5672); `check-api-breaking.sh` sem `ERR`; `check_test_integrity.py --base 0b356a0` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, anteriores ao M7 (H8 b), lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **Contrato do cartão na conta:** `chargeStatus` em todo `card` (também no TEF); `requestStatus` e `held` só no pedido de recebimento do Smart POS, com o sentido de `held` por combinação: `PENDING` + `held` → não cobre de novo e espere a conciliação; `EXPIRED`/`FAILED` + `held` → o dinheiro pode ter saído, um novo pedido só depois de conferir; `SUCCEEDED` + `held` → o pagamento vale e a conciliação confere o que o adquirente mostrou depois. `verification = PROVIDER_CONFIRMED` no Smart POS.
  - **`GET /api/v1/card-terminals` no `billing`** (`billing.payments.receive`), lista de objetos com o apelido, vazia sem provedor (alternativa descartada: no `payments.web` com uma permissão nova).
  - **`400 CARD_TERMINAL_UNKNOWN`** (regra da §7; alternativa descartada: manter `422` como exceção nova).
  - **`card-result` só do TEF:** num pedido Smart POS, `409 RECEIPT_REQUEST_NOT_TEF`.
  - **Custos aceitos** (§12.2): o aviso de uma order cuja resposta de criação se perdeu é ignorado com `204` (a conciliação da E14 a acha); o executor de verificações é dividido com o Pix; três chamadas ao `payments` por linha nas listas de pedidos (E05); `chargeStatus = SUCCEEDED` fixo no pagamento registrado (rever na E19 se o estorno criar estado depois de `SUCCEEDED`).
- Notas para a próxima etapa:
  - **E19 (obrigatória):** a descrição de `chargeStatus`/`held` no contrato precisa dizer que, no Smart POS, até a E19 cancelar a order vencida, `EXPIRED` sem `held` não autoriza cobrar de novo sem conferir o terminal (revisão final da E22, M3); cancelar a order no vencimento; o estorno faz o `refundSupport` virar `SUPPORTED`; rever o `chargeStatus = SUCCEEDED` fixo do pagamento.
  - **E05:** as intenções seguras (`MISMATCH`, `UNKNOWN_STATE`, `ORDER_NOT_RECORDED`); condicionar o `UPDATE` do `hold` ao pedido esgotado (`TerminalOperationPersistence.hold`), para fechar a janela entre a releitura e a trava; o N+1 das listas; `PROVIDER_CONFIRMED` × `UNVERIFIED` × conferido.
  - **E10:** o esquema de autenticação e o formato reais do webhook do adquirente (o Mercado Pago assina por cabeçalho); o `data.id` com cara de PAN dá `400` (o provedor pode desativar o webhook).
  - Captura do brain: `00 Inbox/2026-11-27 - ZenyHotelManager - atualização m7-pagamentos-fiscal E22 - a907df40.md`.
  - `cardOf` dá `500` se a intenção de um pedido sumir (ela nunca é apagada; mesmo padrão do `RefundRequestService`).
  - Lacunas de teste que ficaram: o aviso repetido de intenção confirmada pelo webhook contando consultas; o pedido pendente cuja busca acha uma order que não casa; o `retry` por SQL com atraso de 1,2 s no `TerminalOperationExpiryTest`; o `withClue` do `PaymentsApiTest`; e as herdadas da E18 (apelido repontado, atomicidade da criação, isolamento do `checkDue`).
## E20 — Token de cartão para garantia — #concluida

**Objetivo:** guardar o token gerado pelo componente do provedor para garantia de reserva (RF-PAG-04), sem PAN nem CVV, e associá-lo a um titular/reserva (H14 d).

**Por que agora:** saiu da E03 (H14 d, I10 da revisão de arquitetura do plano da E03). A cobrança sobre o token e a ligação com a garantia da reserva vêm depois (E04 ou M8).

**Dependências:** E03.

**Escopo:**

- `CardToken` (token do provedor, bandeira, 4 últimos, titular, validade) no `payments`, com dono opaco ou pela reserva (decidir a aresta `reservations → payments` no plano).
- Endpoint que recebe só o token e o associa; leitura sem o token do provedor.
- Cifragem de campo do token e do titular, com a ARCHITECTURE §8.3 e a pendência de rotação da M8 E15 atualizadas; retenção do titular (LGPD).

**Fora de escopo:** cobrança sobre o token; adaptador real (E10).

**Critérios de aceite:**

- [x] Tokenização grava só token, bandeira, 4 últimos, titular e validade; a resposta nunca traz o token do provedor (teste).
- [x] Corpo com PAN → recusado pela guarda da E03 (teste).
- [x] Build, testes e verificação do contrato oficiais passam (verde no `33c2661` e, no sétimo lote, no `ed112b7`, código igual ao `70a73de`: BUILD SUCCESSFUL, 5857 testes, 0 falhas; `check-api-breaking.sh` sem `ERR`).

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia a revisão de arquitetura do plano da E03 (I9, Menores 5 e 10: §8.3, rotação, `ownerType`, token de uso único que não serve para garantia).
- **Renumerar as migrações antes do merge (2026-11-28):** a `main` já tem a `V2026_11_27_1800__create_fnrh_report_integration_status.sql` (M8 E19), que vai à produção em 03/12. As migrações desta etapa, `payments/V2026_11_27_1600__create_card_tokens.sql` e `payments/V2026_11_27_1700__require_no_end_actor_on_active_card_tokens.sql`, ficam fora de ordem, e o Flyway recusa a validação. Na retomada, renumere as duas acima de `V2026_11_27_1800` (e de qualquer migração mais nova da `main`), mantendo a ordem entre elas e o conteúdo, e atualize as referências ao nome no código, nos testes e na documentação. No fechamento do lote, o merge da `main` na branch confere isso antes do gate (cabeçalho). **Feito em 2026-11-29** (`1f17d73`): `V2026_11_29_1000` e `V2026_11_29_1100`, acima da `V2026_11_28_2000` da `main`.

**Bloqueios:** Nenhum. O bloqueio de 2026-11-29 (gate final caído duas vezes por ambiente no `70a73de`: container do Testcontainers recusando conexão e OOM do executor, com outra sessão rodando Gradle) foi resolvido no sétimo lote pela ação de desbloqueio: o mesmo gate, com a máquina sem outro Gradle e o Docker Desktop iniciado, deu verde no `ed112b7`, sem ajuste de build (o `maxHeapSize` do `Test` segue em 2g).

**Riscos e mitigação:**

- Token de uso único do provedor não serve para garantia: conferir o tipo de token na E10.

**Evidências e handoff:**

- **Estado em 2026-11-29 (sétimo lote):** `#concluida`. O sexto lote a deixou `#bloqueada` só pelo gate final, caído duas vezes por ambiente; o sétimo rodou a ação de desbloqueio (gate de novo, sem mudar código) e ficou verde no `ed112b7`, integrado na `main` no fim do lote. Revisão final **aprovada com notas** (`revisor-seguranca`, opus): 0 Crítico, 0 Importante, 5 Menores (o Menor 1 corrigido; os outros abaixo).
- Plano: `docs/superpowers/plans/2026-11-27-m7-pagamentos-fiscal-e20.md`, 3 fatias. Revisão de arquitetura **aprovada com notas** na rodada 2 (`revisor-arquitetura`, opus). A rodada 0 apontou a âncora da retenção LGPD como decisão do usuário; o orquestrador decidiu pela opção recomendada (retenção pela finalidade: fim da reserva + 30 dias, com a validade do cartão como teto, D3), com a concordância do revisor na rodada 1, e ela vai à revisão do usuário (abaixo).
- Commits (início da etapa `afdb956`; plano em `7d62563..afdb956`):
  - Task 1 (token no `payments`, cifrado, guarda de PAN, expurgo pelo teto, aresta `payments → hotel`): `855ae1e`, `2798fd1`, `9ecbfda`, `60b8519`, com revisão da fatia **aprovada**;
  - Task 2 (retenção pela finalidade, ouvinte do `reservations`, aresta `reservations → payments`): `916974a` (Menores herdados da Task 1), `de06f52`, `8d30ff7`, `dc386c5`, com revisão da fatia **aprovada**;
  - Task 3 (endpoint `/reservations/{id}/card-tokens`, contrato e documentação): `501a689` (Menor herdado da Task 2), `3203c06`, `9492904`, `cb96054`; na retomada, `1f17d73` (renumeração das migrações) e `c6897d2` (lint). Sem revisão de fatia: a revisão final cobriu o diff inteiro.
  - Merge da `main` (`1772346`, M8) na branch antes do gate: `fe8cb8a`, sem conflito.
  - Gate e fechamento: `33c2661` (testador: os 4 schemas do token na lista PCI do `billing/PaymentsApiTest`, que o primeiro gate pegou); `f0c16cf` (testador de etapa, 11 testes); `70a73de` (correção: separador repetido no token); `c35f557` (handoff do bloqueio); `ed112b7` (retomada no sétimo lote, só roadmap).
- Evidências:
  - Verificação da Task 3 (desenvolvedor, depois da renumeração): `payments.*`, `reservations.*`, `architecture.*` e `ModularityTest`, 987 testes, 0 falhas; `checkOpenApi lint` verdes. Rodada de correção: os mesmos pacotes mais o `billing.PaymentsApiTest`, 990 testes, 0 falhas.
  - Gate `./gradlew build`: no `c6897d2`, BUILD FAILED (5844 testes, 1 falha: a lista de chaves `card*` do `billing/PaymentsApiTest` não tinha os schemas do token, já que a verificação da fatia não roda o pacote `billing`); no `33c2661`, BUILD SUCCESSFUL em 28m 46s (5844 testes, 0 falhas); no `70a73de`, a 1ª rodada deu BUILD FAILED em 26m 1s (5857 testes, 18 falhas de conexão recusada pelo container) e a 2ª BUILD FAILED em 29m 51s (OOM do executor, 5627 testes, 0 falhas até cair). Ver "Bloqueios". No sétimo lote, no `ed112b7` (código igual ao `70a73de`; Docker Desktop iniciado, máquina sem outro Gradle): **BUILD SUCCESSFUL em 29m 15s, 5857 testes, 0 falhas, 0 ignorados**.
  - `check-api-breaking.sh` no `33c2661` e no `ed112b7`: sem `ERR` em `/api/v1` ("No breaking changes to report"). A comparação é com o merge-base de `origin/main` (`5d0a815`); o diff do `api/openapi.yaml` desde a `main` local `1772346` só acrescenta 3 operações e 4 schemas.
  - `check_test_integrity.py --base 1772346` no `70a73de` e no `ed112b7`: exit 0, nenhum apontamento, com os avisos `SEM_SOUL` no `6856c2e` (commit só de roadmap) e `MERGE_IGNORADO` no `fe8cb8a` (merge da `main`, a própria base). A `ASSERCAO_REMOVIDA` do `CardNumberGuardArchitectureTest`, que nos intervalos anteriores era a troca por um superconjunto, foi julgada pela revisora e sumiu com a asserção restaurada no `70a73de`.
  - `osv-scanner` 2.7.1 (`-L gradle.lockfile -L buildscript-gradle.lockfile`) no `c6897d2`: 430 + 74 pacotes, **No issues found**. Lockfiles e catálogo não mudaram na etapa.
  - Testador de etapa (opus): 11 testes. 9 ficaram verdes: PAN na bandeira e nos 4 últimos; separadores misturados; bordas de 12 e 13 dígitos; `PRODUCTION` gravado; `ended_by`/`ended_at` imutáveis; prazo × expurgo concorrente; ator sistema no prazo. 2 ficaram vermelhos (`NewCardTokenPanGuardTest`, `ReservationCardTokenStageAttackTest`): o token com separador repetido (`4111__1111__1111__1111`, `4111--1111--…`) era aceito e gravado. Foram corrigidos no `70a73de`: todo `-`, `_`, `.` e `:` é apagado antes de procurar 13 ou mais dígitos. **Não atacado:** `422` com `zeny.payments.card-provider` vazio; registro ao mesmo tempo que o check-out ou o no-show reais; `purge_after` alterado num token já encerrado.
- **Dívida** (Menores abertos da revisão final):
  - `PaymentsApi.kt` (`NewCardToken.refuseCardNumbers`): letra como separador (`4111x1111x1111x1111`) passa pela guarda. Fica para a E10, com o formato real do token, porque apagar letras recusaria tokens legítimos.
  - `reservations/application/ReservationCardTokenRetention.kt:48`: no no-show, o prazo usa `event.markedAt`, porque a reserva não grava o instante do no-show. Um no-show de um ciclo anterior reentregue fora de ordem daria um prazo mais cedo. Gravar o instante quando o M8 mexer na multa.
  - A listagem decifra o titular: um token com chave fora do anel quebra a leitura do dono (M8 E15, com a rotação que passa a re-cifrar `payments.card_token`).
  - **Fora do diff, do `shared` (M0 e E21), apontado pela revisora:** o hash de idempotência é SHA-256 sem chave sobre o corpo inteiro (`IdempotencyFilter.kt:116` e `:312-331`) e fica guardado 24 h, inclusive na recusa `400 CARD_NUMBER_NOT_ACCEPTED`. Quem tem acesso ao banco e conhece o resto do corpo pode recuperar por força bruta o PAN recusado (PCI DSS 3.5.1.1 pede hash com chave). A decisão está abaixo.
- Decisões para o usuário (tomadas e revisáveis):
  - **Retenção LGPD do token pela finalidade** (D3): fim da reserva + `P30D`, para a multa de no-show e o chargeback do M8, com a validade do cartão + `P30D` como teto. Alternativas descartadas: remoção imediata no fim da reserva; só a validade.
  - `DELETE` recusado por trigger em vez de `REVOKE`, o padrão das tabelas do `payments`.
  - **Falha fechada no token:** qualquer sequência de 13 ou mais dígitos, depois de apagar todo `-`, `_`, `.` e `:`, é recusada como PAN, inclusive `1234567_890123`, que não passa no Luhn. A E10 confere o formato real do token. Custo se errada: um token legítimo do provedor com 13 ou mais dígitos entre separadores é recusado até lá.
  - A `main` foi integrada na branch antes do gate, e não só no fechamento.
- Pergunta ao usuário, em forma de entrevista (não bloqueia nada do M7): **"O hash de idempotência deve passar a ter chave?"**
  - (a) **(Recomendado)** HMAC-SHA-256 com uma chave do servidor no hash do corpo, numa etapa de manutenção do `shared` (M8 E15, junto da rotação de chaves). Fecha o PCI DSS 3.5.1.1 para todo corpo guardado. Custa uma chave nova no ambiente e mudar um formato interno (as chaves de 24 h em curso perdem o replay uma vez).
  - (b) Liberar a `Idempotency-Key` e não guardar o hash na recusa de PAN (`400 CARD_NUMBER_NOT_ACCEPTED`). Mais barato, mas só cobre esse caminho.
  - (c) Aceitar como risco documentado.
- Notas: o registro trava a reserva antes do token (ordem reserva → tokens). Os nomes antigos das migrações (`V2026_11_27_1600`/`_1700`) seguem citados no roadmap e no plano da M8 E19, que são histórico.
## E19 — Pré-autorização e captura de cartão no TEF — #concluida

**Objetivo:** pré-autorizar no terminal TEF, capturar total ou parcialmente (liberando a sobra) e liberar sem captura, no `payments`, com o contrato de duas fases do TEF (H14 a), para a caução da E04 (H13, H18).

**Por que agora:** nasceu da divisão da E03 (H13) e da própria E19 (H18). A caução no check-in e a captura no check-out (E04) partem dela.

**Dependências:** E03, E18, E22 (H17).

**Escopo:**

- `payments`: a pré-autorização de cartão no TEF como agregado próprio (não é uma intenção de pagamento: só a captura vira pagamento), reportada pelo cliente em duas fases e idempotente por terminal e NSU; a validade da pré-autorização configurável; a captura total ou parcial como uma intenção TEF ligada à pré-autorização, que confirma o valor capturado (`PaymentSucceeded`) e libera a sobra; a captura acima do autorizado recusada com `code` estável; a liberação sem captura reportada pelo cliente; a expiração da pré-autorização não reportada pelo job do TEF.

**Fora de escopo:** caução na conta, check-in, check-out e renovação no fechamento (E04); cancelamento e estorno da venda com aprovação (E24); pré-autorização no Smart POS (E23); adaptador real (E10).

**Critérios de aceite:**

- [x] Pré-autorização seguida de captura parcial registra o valor capturado e libera a sobra; captura acima do pré-autorizado → erro com `code` estável.
- [x] O reporte da pré-autorização, da captura e da liberação é idempotente por terminal e NSU, e o aprovado tardio vira divergência registrada (H14 a), sem pagamento.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da M3 E09 (`CardPreAuthorization` no `billing`, validade máxima de 90 dias, `BillingApi.cardPreAuthorizationsExpiring`) e os da E03 e da E18.
- O critério do cancelamento com aprovação (`403 APPROVAL_REQUIRED`) foi para a E24 (H18).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Prazo de validade de pré-autorização varia por adquirente: validade configurável, revista na E10.

**Evidências e handoff:**

- **Estado em 2026-11-29:** `#concluida` no oitavo lote do M7 (cadeia automática, sessão não interativa).
- Plano: `docs/superpowers/plans/2026-11-29-m7-pagamentos-fiscal-e19.md`, 2 fatias. Revisão de arquitetura (`revisor-arquitetura`, opus): rodada 0 **bloqueada** por 1 Crítico (a liberação aprovada recusada com `409`, contra a H14 a) e 5 Importantes; **corrigido sem re-revisão** pelo orquestrador (a liberação aprovada fora de `AUTHORIZED` ou com captura pendente vira reporte `DISCREPANCY`; `Riscos:` completos; arquivos e critérios com teste; alternativas descartadas e renovação na §12.2).
- Commits (`dac6b97..3cbde10` e o commit de fechamento; divisão H18 e plano antes, em `f845976..dac6b97`):
  - Task 1 (agregado `payments.card_authorization`, reportes *append-only* `payments.card_authorization_report`, início, reporte em duas fases, leitura, expiração pelo `payments-tef-expiry`, `zeny.payments.tef.pre-authorization-validity`): `441939d`;
  - Task 2 (captura como intenção TEF ligada por `payment_intent.card_authorization_id`, transação `CAPTURE`, sobra liberada, liberação sem captura, §12.2/§13 e matriz): `4ea2a72`, `12e9ab2` (matriz, orquestrador);
  - fim da etapa: `01e5f5a` (heap dos testes 3g e relógio devolvido nos testes), `7c29fb5` (testador), `3cbde10` (correção da revisão final).
- Revisão final (`dac6b97..01e5f5a`, `revisor-seguranca`, opus): **pronta para merge com ressalvas**, 0 Crítico, 1 Importante (o mesmo terminal+NSU aceito como venda e como captura, com dois `PaymentSucceeded` possíveis por erro do cliente) e 4 Menores; todos tratados numa rodada (`3cbde10`: o par já gravado em outro tipo dá `409 CARD_REPORT_CONFLICT`, que não desfaz no terminal; textos de `CARD_AUTHORIZATION_EXPIRED` alinhados ao código; lacunas de teste; relógio). Sem Crítico, sem re-revisão: o orquestrador conferiu no diff. Testador de etapa (opus): 7 testes de borda e corrida (`CardAuthorizationAttackTest`), nenhum defeito de produção.
- Critérios verificados:
  - captura parcial registra o capturado e libera a sobra (300,00 sobre 500,00 → 200,00 liberados; 499,99 → 0,01; teto 1.000.000,00); captura acima → `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED` sem gravar: `CardCaptureTest`, `CardAuthorizationAttackTest`;
  - idempotência por terminal, NSU e tipo, conflito entre tipos, aprovado tardio como `DISCREPANCY` sem pagamento, corrida reporte × expiração e captura × captura: `CardAuthorizationReportTest`, `CardAuthorizationReleaseTest`, `CardAuthorizationExpiryTest`, `CardCaptureConcurrencyTest`, `CardPairAcrossKindsTest`, `CardAuthorizationAttackTest`; migrações sobre linhas existentes: `CardAuthorizationMigrationTest`, `CardCaptureMigrationTest`;
  - gate `./gradlew build`: ver a linha final deste handoff (HEAD do fechamento); no `01e5f5a`, BUILD SUCCESSFUL in 37m 5s, 5910 testes, 0 falhas; `check-api-breaking.sh` sem mudança (nada de web); `check_test_integrity.py --base dac6b97` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 430 + 74 pacotes, "No issues found", lockfiles sem mudança.
- Gate (custo de ambiente): no `12e9ab2`, duas rodadas vermelhas por `OutOfMemoryError` no executor de testes (5680 testes, a base passava com 5857 e o mesmo heap): sem vazamento da E19, a margem já era estreita (16 contextos de ~80 MB + ~0,5 GB do import do ArchUnit no `ExtensibleEnumContractTest` + Kover > 2 GB); o heap dos testes subiu para 3g (`build.gradle.kts`, comentário com a conta). No `01e5f5a`, uma rodada caiu por o container do Postgres do Testcontainers morrer (18 `connection refused` em `persistence`, com outras sessões usando o Docker) e a repetição passou.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H18:** a E19 foi dividida; E24 (cancelamento e estorno com aprovação, com o critério `403 APPROVAL_REQUIRED`) e E23 (Smart POS) criadas. Custo se errada: só organização.
  - **Renovação no TEF** (revisão de arquitetura, I5): o servidor não renova um TEF reportado pelo cliente; renovar é uma pré-autorização nova reportada pelo cliente mais a liberação da antiga, e a etapa 600 da E04 lista e alerta (§12.2 e matriz). Custo se errada: a E04 reabre o critério de renovação.
  - **Uma captura por pré-autorização integrada** (a caução manual do `billing` aceita várias, `PARTIALLY_CAPTURED`): a captura encerra a pré-autorização e libera a sobra. Custo: a E04 não faz captura em duas vezes no TEF.
  - **O terminal+NSU é uma operação só:** o par já gravado em outro tipo (venda, captura, pré-autorização, liberação) dá `409 CARD_REPORT_CONFLICT`; a corrida entre tabelas sem índice comum fica para a E05 (§12.2). Custo: um TEF que reuse NSU entre operações recebe `409`; a E10 confere.
  - **Heap dos testes 3g** em vez de otimizar já o `ExtensibleEnumContractTest`. Custo: esconde crescimento de memória da suíte; a otimização está na "Dívida".
  - Índice único `payment_intent_card_capture_open_uk` (uma captura `PENDING` ou `SUCCEEDED` por pré-autorização, no banco), além da trava.
- Dívida: otimizar o `ExtensibleEnumContractTest` (descobrir os campos com `@ExtensibleEnum` por reflexão, ou rodar o ArchUnit num `Test` sem contextos Spring) para devolver a margem de heap; o testador não atacou o rollback da `api` com `CAPTURE` gravado (custo aceito na §12.2), o `job.run()` com o lote cheio no banco compartilhado e a trava do ShedLock, e a liberação × expiração e a liberação duplicada concorrentes.
- Notas para a próxima etapa:
  - **E04:** a caução TEF integrada usa `startCardAuthorization`, `reportCardAuthorizationResult`, `cardAuthorization`, `startCardCapture` (o `purpose` da captura, o `target` da pré-autorização) e `reportCardAuthorizationRelease`; uma captura só; renovação como pré-autorização nova + liberação; o `billing` liga a sua `CardPreAuthorization` (teto 1.000.000,00, validade até 90 dias; a integrada vai de `P1D` a `P30D`, padrão `P7D`) a esta pelo id; a `PENDING` de janela vencida antes do job dá `409 CARD_AUTHORIZATION_NOT_ACTIVE` na captura.
  - **E05:** as divergências da pré-autorização e da liberação ficam só em `payments.card_authorization_report` (`outcome = DISCREPANCY`), sem `ConfirmationDiscrepancy` (que exige intenção); a captura aprovada depois do vencimento da intenção de captura é a `CARD_APPROVED_AFTER_FINAL` da E03; a corrida do mesmo par entre `card_transaction` e `card_authorization_report`.
  - **E23:** o modelo da pré-autorização nasce aqui; o Smart POS precisa de evento para as transições assíncronas, que a E19 não tem; `CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` sai quando o modo `SMART_POS` entrar.
  - **E24:** o `refundSupport` da intenção de captura é `NOT_SUPPORTED`; a matriz (linha da devolução de cartão) passou a decisão à E24.
  - **E10:** a validade da pré-autorização (`zeny.payments.tef.pre-authorization-validity`) e o NSU único por operação no TEF escolhido.
  - Captura do brain: `00 Inbox/2026-11-29 - ZenyHotelManager - atualização m7-pagamentos-fiscal E19 - 4b4db7e8.md`.
- Gate do fechamento no `5d4e407` (código igual ao merge): `./gradlew build` BUILD SUCCESSFUL in 24m 26s, 5924 testes, 0 falhas, 0 ignorados; `check-api-breaking.sh main` sem mudança.

---

## E24 — Cancelamento e estorno de cartão Smart POS com aprovação — #concluida

**Objetivo:** cancelar (estornar) a venda Smart POS a partir da conta, como ação sensível com aprovação, pela operação do adquirente, e cancelar no terminal a order Smart POS da intenção vencida (H13, H18, H19).

**Por que agora:** nasceu da divisão da E19 (H18) e da própria E24 (H19). A E25 (estorno TEF), a E04 (reembolso do cartão na conta) e a E23 (liberação da pré-autorização no Smart POS, pela mesma operação de cancelar a order) partem dela.

**Dependências:** E17, E22.

**Escopo:**

- `payments`: a operação de cancelar a order entra na porta do terminal e no `FAKE_PSP`; a order pendente da intenção Smart POS vencida é cancelada no terminal; o estorno da venda Smart POS pela operação do adquirente (só total, quando o adquirente não aceitar parcial), distinto da devolução Pix, com a verificação pela consulta; o `refundSupport` do Smart POS passa a `SUPPORTED`.
- `billing`: o estorno do Smart POS pelo pedido de reembolso integrado da E17, com aprovação; a regra do reembolso manual (H14 c) passa a apontar o Smart POS para `/refund-requests`.
- Contrato: as notas obrigatórias da E22 (a descrição de `chargeStatus`/`held` e o `chargeStatus = SUCCEEDED` fixo do pagamento).

**Fora de escopo:** estorno TEF reportado pelo cliente (E25, H19); pré-autorização (E19, E23); caução (E04); adaptador real (E10).

**Critérios de aceite:**

- [x] Cancelamento (estorno Smart POS) sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado com solicitante e aprovador.
- [x] A order Smart POS da intenção vencida é cancelada no terminal pelo adaptador falso, e um aprovado nela continua virando divergência.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E16, da E17, da E03, da E18 e da E22 (notas "E19" deles, que passam a esta etapa) e a matriz `docs/payments/provider-port-matrix.md` (cancelar e reembolsar a order).
- Ajuste da conferência (2026-11-30): a etapa foi dividida pela H19; o estorno TEF reportado pelo cliente foi para a E25.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- O estorno parcial de cartão depende do adquirente: só total até a E10.

**Evidências e handoff:**

- **Estado em 2026-11-30:** `#concluida` no nono lote do M7 (cadeia automática, sessão não interativa).
- Plano: `docs/superpowers/plans/2026-11-30-m7-pagamentos-fiscal-e24.md`, 3 fatias. Revisão de arquitetura (`revisor-arquitetura`, opus): **aprovado com notas** na rodada 0, sem Crítico; 10 Importantes e 9 Menores aplicados no plano sem re-revisão (o `CHECK` de `last_state` com `REFUNDED`; o rollback da `api` com linhas novas como custo; a conciliação das duas escritas novas; o `409` do reembolso com o marcador no `remote_ref`; `REFUNDED` coerente só com devolução nossa; áreas tocadas completas e a virada do `refundSupport` na Task 3; contrato do `/refund` manual; alternativas e textos desatualizados pela H19).
- Commits (`db424c5..1628d0c` e o commit de fechamento; H19 e plano em `40620b9`, `74db691`, `e5c7c9f`):
  - Task 1 (porta `cancelOperation`, `FAKE_PSP`, pedido `CANCEL_TERMINAL_OPERATION` gravado no vencimento e enviado depois do commit, conciliação pela order, contrato de `chargeStatus`/`held`): `2b9bdcb`, `a2d4e4a`;
  - Task 2 (estorno Smart POS pela `refundOperation`, só total, verificação pelo `refunds[]` da order, marcador do `409`, `REFUNDED` na consulta pós-confirmação, §12.2 e matriz): `af7f957`, `05fabdd`;
  - Task 3 (`refundSupport` do Smart POS `SUPPORTED`, pedido de reembolso de cartão pela conta com aprovação, `REFUND_PARTIAL_NOT_SUPPORTED`, H14 c no `/refund` manual): `cb4f0d1`, `49ba4f9`;
  - fim da etapa: `5321305` (testador), `1628d0c` (correção da revisão final).
- Revisão final (`db424c5..49ba4f9`, `revisor-seguranca`, opus): **aprovado com ressalvas, pronto para merge**, 0 Crítico, 1 Importante (sem teste o `DISMISSED` com marca + order aprovada sem reembolso e a corrida de dois estornos: coberto pelo testador em `5321305`) e 6 Menores; M-1, M-2 (as recusas do provedor sem conexão e da intenção segura passam a vir antes da aprovação, como o contrato diz), M-4 e M-5 corrigidos em `1628d0c`; M-3 e M-6 na "Dívida". Sem Crítico, sem re-revisão: o orquestrador conferiu no diff. Testador de etapa (opus): 13 testes de ataque (`TerminalRefundAttackTest`, `CardRefundRequestAttackTest`), nenhum defeito de produção.
- Critérios verificados:
  - estorno Smart POS sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado com solicitante e aprovador; aprovação de outro recebimento, aprovador sem permissão e solicitante como aprovador recusados; parcial → `422 REFUND_PARTIAL_NOT_SUPPORTED` antes da aprovação: `CardRefundRequestTest`, `CardRefundRequestAttackTest`, `TerminalRefundOrdersTest`, `TerminalRefundAttackTest`, `IntegratedManualRefundTest`, `TerminalRefundSupportTest`;
  - a order da intenção Smart POS vencida é cancelada no terminal pelo `FAKE_PSP` (um `POST …/cancel`, mesma chave nas repetições, `409` sem alerta, falha definitiva com alerta) e a aprovação achada depois vira divergência uma vez: `TerminalCancelTest`, `FakePspTerminalCancelWireTest`, `TerminalCancelMigrationTest`;
  - estorno confirmado e recusado pela verificação da order, `REFUNDED` na consulta pós-confirmação e migrações sobre linhas existentes: `TerminalRefundChecksTest`, `TerminalRefundStateTest`, `TerminalRefundMigrationTest`, `CardRefundRequestMigrationTest`;
  - gate `./gradlew build` no `49ba4f9`: BUILD SUCCESSFUL in 24m 22s, 5975 testes, 0 falhas; gate do fechamento: ver a última linha deste handoff; `check-api-breaking.sh main` sem `ERR` (descrições e o valor `CANCEL_TERMINAL_OPERATION` num `x-extensible-enum`); `check_test_integrity.py --base db424c5` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 430 + 74 pacotes, "No issues found", lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H19:** a E24 foi dividida por modo; a E25 (estorno TEF) criada. Custo se errada: só organização.
  - **Estorno de cartão só total, uma devolução por venda** (`PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` no `payments`, `REFUND_PARTIAL_NOT_SUPPORTED` na conta, antes da aprovação). Custo: o estorno parcial espera a E10.
  - **Estorno Smart POS pela porta do terminal** (`refundOperation`), reaproveitando a devolução da E16; alternativas descartadas: capacidade própria `CardRefundProvider`; estender `RefundProvider` pelo id da order. Custo (D8): um adquirente sem API de reembolso implementaria o `TerminalProvider` pela metade.
  - **`/refund` manual de recebimento Smart POS** passa a `422 REFUND_REQUIRES_PROVIDER` (H14 c, decidida pelo usuário); o TEF segue manual até a E25.
  - **Recusas do provedor antes da aprovação** também no Pix (M-2): `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` e `PAYMENT_REFUND_NOT_SUPPORTED` antes do `403`.
  - **`chargeStatus = SUCCEEDED` mantido** no pagamento estornado (o estorno é o pedido de reembolso e a linha de reembolso).
  - **Estorno recusado pelo adquirente (fora dos 90 dias) sem caminho manual na conta** (o `refundSupport` segue `SUPPORTED`, H14 c): mesmo beco do Pix desde a E17; proposta: a E04 ou a E05 abre o reembolso manual com prova da recusa. Custo até lá: uma devolução feita por outro meio não se registra na conta.
  - **Custos aceitos** (§12.2, E24): a versão anterior da `api` não lê `CANCEL_TERMINAL_OPERATION`, `REFUNDED` nem o método de cartão no pedido de reembolso (rollback); a order achada pela conciliação depois de um vencimento `NotFound` não é cancelada; um reembolso feito fora do servidor é tomado como o nosso na conciliação do pedido; a order `REFUNDED` sem devolução nossa segura a intenção na hora (`UNKNOWN_STATE`); o `404` da order na conciliação do cancelamento é `Ambiguous`.
- Dívida: M-3 (a intenção `EXPIRED` aprovada tarde e reembolsada no terminal antes de a verificação ver a aprovação vira `UNKNOWN_OUTCOME`, sem `CARD_APPROVED_AFTER_FINAL`; E05); M-6 (o `CHECK` de `remote_ref` livre do `REFUND` não recusa PAN no banco, só na aplicação). Não atacado pelo testador: vencimento × aprovação × cancelamento; estorno × verificação pós-confirmação; dois `POST /refund-requests` simultâneos; estorno depois de um reembolso manual anterior; token de aprovação expirado ou reusado; corpo malformado no cancelamento.
- Notas para a próxima etapa:
  - **E25:** o pedido de reembolso já aceita `CREDIT_CARD`/`DEBIT_CARD` (`refund_request_method_ck`); o TEF ainda dá `PAYMENT_REFUND_NOT_SUPPORTED` no pedido integrado (agora antes da aprovação) e o `/refund` manual o aceita; a virada é o `refundSupport` do TEF e o reporte em duas fases do estorno.
  - **E23:** a porta `cancelOperation(orderId)` serve à liberação da pré-autorização Smart POS; o pedido `CANCEL_TERMINAL_OPERATION` é por intenção (`provider_request.payment_intent_id NOT NULL`), então a pré-autorização precisa do próprio pedido.
  - **E05:** M-3; as intenções seguras pela order `REFUNDED` sem devolução nossa; o estorno recusado sem caminho manual.
  - **E10:** a semântica real da API Orders (cancelar, reembolsar, `refunds[]`, pagamento `refunded`, janela de 90 dias, reembolso parcial) não foi conferida na fonte.
- Gate do fechamento (décimo lote, 2026-12-01): o do `a2db7f5` foi interrompido no lote anterior (o comando em segundo plano tinha o limite padrão de 10 min do Bash) e a E24 não entrou na `main`; com a `main` integrada na branch (`6bcac16`, só docs do M8), `./gradlew build` BUILD SUCCESSFUL in 29m 57s, 5989 testes, 0 falhas, 0 ignorados; integrada na `main` no décimo lote, antes da E25.

---

## E25 — Estorno de cartão TEF com aprovação — #concluida

**Objetivo:** estornar a venda TEF a partir da conta, como ação sensível com aprovação, pelo pedido de reembolso integrado, com o estorno reportado pelo cliente em duas fases (H14 a, H19).

**Por que agora:** nasceu da divisão da E24 (H19). A E04 (reembolso do cartão na conta, inclusive a captura da pré-autorização TEF da E19) parte dela.

**Dependências:** E24.

**Escopo:**

- `payments`: o estorno da venda TEF (e da captura TEF da E19) reportado pelo cliente em duas fases, idempotente por terminal e NSU (o par é uma operação só, E19), com validade e o aprovado tardio como divergência; o `refundSupport` do TEF passa a `SUPPORTED`.
- `billing`: o estorno TEF pelo pedido de reembolso integrado da E17 e da E24, com aprovação, e o reporte do resultado pelo cliente; a regra do reembolso manual (H14 c) passa a apontar o TEF para `/refund-requests`.

**Fora de escopo:** Smart POS (E24); pré-autorização (E19, E23); caução (E04); adaptador real (E10).

**Critérios de aceite:**

- [x] Estorno TEF sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado com solicitante e aprovador.
- [x] O reporte do estorno é idempotente por terminal e NSU, e o aprovado depois de o estorno vencer vira divergência registrada, sem linha de reembolso na conta.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E03 (contrato TEF de duas fases por `code`), da E17, da E19 (o terminal+NSU como operação só) e da E24 (o método de cartão no pedido de reembolso).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- O estorno TEF reportado pelo cliente não é verificável pelo servidor: "não verificado" e conciliação (E05), como a venda TEF.

**Evidências e handoff:**

- **Estado em 2026-12-01:** `#concluida` no décimo lote do M7 (cadeia automática, sessão não interativa).
- Plano: `docs/superpowers/plans/2026-12-01-m7-pagamentos-fiscal-e25.md`, 3 fatias. Revisão de arquitetura (`revisor-arquitetura`, opus): **aprovado com notas** na rodada 0, 0 Crítico; 4 Importantes e 5 Menores aplicados no plano sem re-revisão (I1: o `card-result` do estorno aceita quem pediu o estorno, além de `billing.payments.refund`; I2: descrições do contrato que ficariam erradas; I3: quatro testes existentes que mudam pela H14 c; I4: alternativas descartadas na §12.2).
- Commits (`ee89ef8..e49c6a2` e o commit de fechamento; tag e plano em `4350180`, `ee89ef8`; antes da etapa, a E24 foi integrada na `main` em `64ed501`):
  - Task 1 (estorno TEF pedido no `payments` sem pedido ao provedor, `payments.tef_refund` com o prazo de `zeny.payments.tef.intent-validity`, `CLIENT_REPORT`, `expiresAt`, vencimento pelo `payments-tef-expiry`): `c6d77dd`;
  - Task 2 (reporte em duas fases `reportCardRefundResult`, `payments.tef_refund_report` *append-only*, par terminal+NSU entre as três tabelas de reporte, aprovado tardio como `REFUNDED_AFTER_FAILURE`): `8ddb89a`, `49febaf` (trilha do vencimento);
  - Task 3 (`refundSupport` do TEF `SUPPORTED`, `POST …/refund-requests/{id}/card-result`, `REFUND_REQUEST_NOT_TEF`, H14 c para o TEF, contrato, §12.2, §13 e matriz): `0f5e136`;
  - fim da etapa: `f9e2c01` (testador), `e49c6a2` (correção da revisão final).
- Revisão final (`ee89ef8..0f5e136`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 2 Importantes e 6 Menores. I1 (depois de um aprovado tardio, o reembolsável voltava e um segundo estorno da mesma venda passaria) corrigido em `e49c6a2`: a intenção com estorno aprovado depois da falha recusa novo estorno (`PAYMENT_REFUND_NOT_SUPPORTED`) e o `refundSupport` dela vira `NOT_SUPPORTED`, o que libera o `/refund` manual para registrar o dinheiro que já saiu. I2 (`Riscos:` sem dado de cartão) coberto pelo testador. M1 (oráculo 404/403 no `card-result`), M4 (descrições dos schemas) e M5 (custo da §12.2) corrigidos em `e49c6a2`; M2 e M3 na "Dívida"; M6 (Task 3 sem RED isolado) aceito como processo. Sem Crítico, sem re-revisão: o orquestrador conferiu no diff. Testador de etapa (opus): 9 testes de ataque (`TefRefundAttackTest`), nenhum defeito de produção.
- Critérios verificados:
  - estorno TEF sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, `201` com `provider.sending = CLIENT_REPORT` e `provider.expiresAt`, auditado com solicitante e aprovador; parcial → `422 REFUND_PARTIAL_NOT_SUPPORTED` antes da aprovação; quem pediu reporta sem `billing.payments.refund`, outro operador sem ela → `403`: `TefRefundRequestTest`, `TefRefundAttackTest`;
  - o reporte é idempotente por terminal e NSU (replay devolve o mesmo `outcome`, sem segundo `PaymentRefunded` nem segunda linha); o par já gravado como venda, captura, pré-autorização ou liberação → `409 CARD_REPORT_CONFLICT`, nos dois sentidos; o aprovado depois de o estorno vencer vira `DISCREPANCY` com a divergência `REFUNDED_AFTER_FAILURE`, sem linha de reembolso na conta, e barra novo estorno: `TefRefundReportTest`, `TefRefundPairAcrossKindsTest`, `TefRefundReportConcurrencyTest`, `TefRefundExpiryTest`, `TefRefundLateApprovalTest`, `TefRefundRequestTest`, `TefRefundAttackTest`;
  - `/refund` manual de recebimento TEF → `422 REFUND_REQUIRES_PROVIDER`; aceito com o TEF desligado ou depois do aprovado tardio: `IntegratedManualRefundTest`, `TefRefundRequestTest`;
  - migrações só aditivas sobre linhas existentes, *append-only*, sem coluna de PAN: `TefRefundMigrationTest`, `TefRefundReportMigrationTest`;
  - gate `./gradlew build` no `0f5e136`: BUILD SUCCESSFUL in 37m 14s, 6040 testes, 0 falhas; no `e49c6a2` (depois da correção): BUILD SUCCESSFUL in 35m 1s, 6053 testes, 0 falhas, 0 ignorados (o HEAD que entra na `main` só acrescenta docs a ele); `check-api-breaking.sh main` sem `ERR`; `check_test_integrity.py --base ee89ef8` sem apontamento (aviso `MERGE_IGNORADO` do merge da E24, justificado pela revisão); `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 430 + 74 pacotes, "No issues found", lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **Estorno TEF como devolução sem pedido ao provedor**, com prazo de reporte (`payments.tef_refund`, o mesmo `zeny.payments.tef.intent-validity`) e reporte em tabela própria (`payments.tef_refund_report`); alternativas descartadas na §12.2 (coluna em `payments.refund`; `card_transaction` com `kind = REFUND`; chave própria do prazo). Custo: duas tabelas *append-only* em produção.
  - **Permissão do `card-result` do estorno:** `billing.payments.refund` ou quem pediu aquele estorno (a aprovação do pedido já cobriu a ação); descartadas só `refund` (o `403` desfaria no terminal o estorno de quem pediu com aprovação) e `receive` (como a venda). Custo: o solicitante sem a permissão reporta o resultado.
  - **Recusa no terminal encerra a devolução:** tentar de novo é pedido novo com nova aprovação.
  - **Aprovado tardio barra novo estorno** (I1 da revisão final) e libera o `/refund` manual para registrar o dinheiro que já saiu. Custo: um estorno legítimo depois de um aprovado tardio exige o manual.
  - **O NSU do `card-result` do estorno é o do estorno, não o da venda** (um terminal+NSU é uma operação só, E19). Custo: se o TEF escolhido reusar o NSU da venda, todo estorno dá `409 CARD_REPORT_CONFLICT` até a E10.
  - **Trilha do reporte só no `payments`** (`payments.refund.card-report`, com quem reportou), como a venda TEF da E03; o `billing` não grava entrada própria (o plano dizia `billing.refund-request.card-result`).
  - **Custos aceitos** (§12.2, E25): o rollback da `api` não vence nem lê o estorno TEF; o aprovado na janela até a rodada do job fica `RECORDED`; o segundo aprovado por outro NSU fica só como reporte `DISCREPANCY`; a corrida do par entre três tabelas fica para a E05; o estorno recusado não tem caminho manual (como Pix e Smart POS); o recebimento TEF reembolsado à mão antes da E25 só é protegido pelo "só total" e pelo reembolsável do `billing`.
- Dívida: M2 (`TefSwitchTestSupport` troca `tef.enabled` por reflexão num campo `final` do contexto compartilhado: frágil diante da JEP 500 e de leitura assíncrona; trocar por interruptor de teste ou contexto próprio); M3 (o despacho TEF de `requestRefund`/`sendRefund`/`refund` ficou no `PaymentIntentService` em vez de `PaymentRefundOrders`). Não atacado pelo testador: o estorno da captura TEF da E19 pela conta (a captura do `billing` ainda cria intenção `MANUAL`; o `payments` cobre a captura em `TefRefundOrdersTest`; caminho ponta a ponta na E04); a ordem 404/403 (corrigida depois, com teste do desenvolvedor).
- Notas para a próxima etapa:
  - **E23:** nada do estorno TEF muda a pré-autorização Smart POS; o `CANCEL_TERMINAL_OPERATION` da E24 continua por intenção.
  - **E04:** a caução TEF capturada se estorna pelo pedido de reembolso integrado (a intenção de captura é `SUPPORTED`), só total.
  - **E05:** os reportes `DISCREPANCY` de `payments.tef_refund_report` (aprovado tardio e segundo aprovado por outro NSU); a corrida do par entre `card_transaction`, `card_authorization_report` e `tef_refund_report`; o estorno recusado sem caminho manual.
  - **E10:** se o TEF escolhido dá NSU novo ao estorno ou reusa o da venda (custo (h) da §12.2).

---

## E23 — Pré-autorização no Smart POS — #concluida

**Objetivo:** pré-autorizar no Smart POS pela porta do terminal, sobre o modelo da E19, com a verificação pela consulta e o vencimento da pendente (H18, H20).

**Por que agora:** nasceu da divisão da E19 (H18) e da própria E23 (H20). A captura e a liberação no Smart POS (E26) e a caução no Smart POS (E04) partem dela.

**Dependências:** E19, E24 (a operação de cancelar a order).

**Escopo:**

- `payments`: a operação de pré-autorizar na porta do terminal e no `FAKE_PSP`; a pré-autorização da E19 no modo `SMART_POS`, enviada pelos pedidos da E14; a verificação pela consulta com polling e webhook; o vencimento da pré-autorização pendente com a order cancelada no terminal pela operação de cancelar a order da E24.

**Fora de escopo:** captura e liberação (E26, H20); caução na conta (E04); adaptador real (E10).

**Critérios de aceite:**

- [x] Pré-autorização Smart POS enviada ao terminal pelo adaptador falso fica `AUTHORIZED` pela consulta, por polling e, em outro teste, por webhook; recusada no terminal fica `DECLINED`.
- [x] A pré-autorização pendente vencida tem a order cancelada no terminal, e uma aprovação achada depois vira divergência registrada, sem mudar a pré-autorização.
- [x] O resultado incerto do envio da pré-autorização e do cancelamento da order vencida é conciliado pela consulta, sem repetir às cegas (ARCHITECTURE §12).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E18, da E22, da E19 e da E24. A API Orders do adquirente de exemplo pode não ter pré-autorização no Point: confira e registre na matriz; o adaptador real fica com a E10.
- Ajuste da conferência (2026-12-01): a etapa foi dividida pela H20; a captura e a liberação foram para a E26. A API Orders do Mercado Pago Point não documenta pré-autorização nem captura manual (`type: point`; o `capture_mode` e o `POST /v1/orders/{id}/capture` só aparecem nas Orders online).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Pré-autorização no terminal pode não existir no adquirente escolhido (Q-13): a porta fica neutra e a E10 confere.

**Evidências e handoff:**

- **Estado em 2026-12-01:** `#concluida` no décimo primeiro lote do M7 (cadeia automática, sessão não interativa).
- Plano: `docs/superpowers/plans/2026-12-01-m7-pagamentos-fiscal-e23.md`, 3 fatias. Revisão de arquitetura (`revisor-arquitetura`, opus): **aprovado com notas** na rodada 0, 0 Crítico; 10 Importantes e 8 Menores aplicados no plano sem re-revisão (I1: os pedidos com dono pré-autorização fora da API de pedidos viram exceção temporária à §12, encerrada na E26, que ganhou o item e o critério; I2: o `payments-tef-expiry` vence só o TEF; I3: `AUTHORIZED` não final e a conciliação do cancelamento fixada; I4: reenvio do início só na janela e `ORDER_NOT_RECORDED`; I7: o dono do pedido foi para a Task 1).
- Commits (`a057dae..9e9839e` e o commit de fechamento; H20 e plano em `42391a8`, `6f5bf91`, `a70a301`, `a057dae`):
  - Task 1 (porta com `TerminalCaptureMode` e `AUTHORIZED`, fio do `FAKE_PSP`, venda recusando order de pré-autorização, `provider_request.card_authorization_id` com `payment_intent_id` anulável e as operações `START_TERMINAL_AUTHORIZATION`/`CANCEL_TERMINAL_AUTHORIZATION`, pedidos da pré-autorização fora da listagem, matriz): `ea90a16`;
  - Task 2 (início e envio da pré-autorização Smart POS, `payments.terminal_authorization`, `provider_payment_id`, conciliação do início pela busca, `pre-authorization-validity`, `payments-tef-expiry` só no TEF): `226fa67`;
  - Task 3 (verificação pela consulta por polling e webhook, vencimento com prova e a order cancelada, divergência `PROVIDER` da aprovação tardia, §12.2 e §13): `84440e4`, `694c0eb`;
  - fim da etapa: `3c48c86` (testador), `9e9839e` (correção da revisão final).
- Revisão final (`a057dae..694c0eb`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 1 Importante e 5 Menores. I1 (a order `AUTHORIZED` achada depois de um vencimento sem prova de cancelamento ficava reservada no cartão) corrigido em `9e9839e`: a divergência da pré-autorização `EXPIRED` enfileira o cancelamento da order. M1 (dependência anulável no `TerminalWebhooks`), M2 (passagens do job isoladas) e M5 (caso `FAILED` do `404`) corrigidos em `9e9839e`; M3 e M4 na "Dívida". Sem Crítico, sem re-revisão: o orquestrador conferiu no diff. Testador de etapa (sonnet): 5 testes de ataque (`TerminalAuthorizationAttackTest`), nenhum defeito de produção.
- Critérios verificados:
  - `AUTHORIZED` pela consulta por polling e por webhook, `DECLINED` na recusa, order que não casa segura: `TerminalAuthorizationChecksTest`, `TerminalAuthorizationWebhookTest`, `FakePspTerminalAuthorizationWireTest`, `TerminalOperationCaptureModeMismatchTest`, `TerminalOperationStatusTest`;
  - a pendente vencida tem a order cancelada no terminal (mesma chave nas repetições, `409` sem alerta) e a aprovação achada depois vira uma divergência `PROVIDER`, sem mudar a pré-autorização, e o cancelamento da order: `TerminalAuthorizationExpiryTest`, `TerminalAuthorizationAttackTest`, `TerminalAuthorizationConcurrencyTest`;
  - resultado incerto do início (busca por referência, reenvio só na janela) e do cancelamento (consulta da order) conciliados sem repetir às cegas: `TerminalAuthorizationRequestTest`, `TerminalAuthorizationExpiryTest`; pedidos da pré-autorização fora da API (`404`): `PaymentProviderRequestsApiTest`; migrações sobre linhas existentes: `ProviderRequestAuthorizationOwnerMigrationTest`, `TerminalAuthorizationMigrationTest`, `ProviderCardAuthorizationReportMigrationTest`; `payments-tef-expiry` só no TEF: `CardAuthorizationSmartPosStartTest`;
  - gate `./gradlew build` no `694c0eb`: BUILD SUCCESSFUL in 28m 39s, 6132 testes, 0 falhas; no `9e9839e` (depois da correção): BUILD SUCCESSFUL in 33m 42s, 6141 testes, 0 falhas, 0 ignorados (o HEAD que entra na `main` só acrescenta docs a ele); `check-api-breaking.sh main`: "No changes detected"; `check_test_integrity.py --base a057dae` sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 430 + 74 pacotes, "No issues found", lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H20:** a E23 foi dividida; a E26 (captura e liberação no Smart POS e a exposição dos pedidos com dono pré-autorização) criada. Custo se errada: só organização.
  - **Pedido ao provedor com dono pré-autorização** (`payment_intent_id` anulável, `card_authorization_id`, `CHECK` de um dono); descartadas uma tabela de pedidos própria (duplicaria a E14) e uma intenção para a pré-autorização (contra a E19). Custo: formato persistido de `provider_request` mudou (só alargou).
  - **Exceção temporária à §12 até a E26:** os pedidos da pré-autorização não aparecem na API de pedidos (`404` no `retry`/`dismiss`); um pedido `FAILED` fica só com o alerta. Nenhum caminho HTTP cria pré-autorização antes da E04.
  - **`FAKE_PSP` com captura manual pelo padrão das Orders online** (`capture_mode: manual`, `action_required`/`waiting_capture`), sem documentação do Point; a E10 confere.
  - **Order `canceled`/`expired` vira `DECLINED`** na pré-autorização pendente; **order de venda (`APPROVED`/`REFUNDED`) ou mais de uma order achada segura na hora** como `MISMATCH` (a E18 espera no caso de mais de uma).
  - **Validade pelo `approvedAt` limitado a `[criação, agora]`** mais `zeny.payments.smart-pos.pre-authorization-validity` (`P1D` a `P30D`, padrão `P7D`).
  - **Custos aceitos** (§12.2, E23): o rollback da `api` não lê pedidos sem intenção nem a `terminal_authorization`, e o `payments-tef-expiry` dela venceria Smart POS sem cancelar a order; a divergência `PROVIDER` guarda o apelido e não o NSU nem o id do pagamento.
- Dívida: M3 (a divergência `PROVIDER` não guarda o id do pagamento; a E05 chega à order pelo `remote_ref` do pedido de início); M4 (o `check_test_integrity.py` não apontou a remoção de um teste da E19 substituído pela D11: lacuna do script, fora do repositório). Não atacado pelo testador: INSERT da versão anterior da `api` além dos testes de migração; webhook com order de venda e de pré-autorização juntas; dois `approve` simultâneos sobre uma `EXPIRED`.
- Notas para a próxima etapa:
  - **E26:** a captura usa a intenção ligada (`payment_intent.card_authorization_id`, E19) com pedido por intenção; a liberação usa o `CANCEL_TERMINAL_AUTHORIZATION` (um por pré-autorização: se o vencimento já o gravou, a liberação não tem outro); a verificação para na `AUTHORIZED` e a E26 a retoma; `CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` sai de `startCardCapture` e da liberação no Smart POS; expor os pedidos com dono pré-autorização (encerra a exceção à §12).
  - **E04:** consome `startCardAuthorization` (`SMART_POS`, `terminal`), `sendCardAuthorization` e `cardAuthorizationTerminal` (`requestStatus`, `held`).
  - **E05:** as divergências `source = PROVIDER` em `payments.card_authorization_report`; as pré-autorizações seguras (`MISMATCH`, `UNKNOWN_STATE`, `ORDER_NOT_RECORDED`).
  - **E10:** eco de `capture_mode` no GET das orders, cancelamento de order `action_required`/`waiting_capture` (o `x-allow-cancelable-status`) e se o Point tem pré-autorização.
  - Captura do brain: `00 Inbox/2026-12-01 - ZenyHotelManager - atualização m7-pagamentos-fiscal E23 - a5238f8a.md`.
- Gate do fechamento: o do `9e9839e` (BUILD SUCCESSFUL, 6141 testes, 0 falhas); o merge na `main` só acrescenta este commit de docs, e a `main` não andou desde o início da etapa (`f63bf43`).

---

## E26 — Captura e liberação da pré-autorização no Smart POS — #concluida

**Objetivo:** capturar total ou parcialmente, liberando a sobra, e liberar sem captura a pré-autorização Smart POS da E23 pela porta do terminal, com a captura como intenção ligada à pré-autorização, como na E19 (H20).

**Por que agora:** nasceu da divisão da E23 (H20). A captura e a liberação da caução no Smart POS (E04) partem dela.

**Dependências:** E23.

**Escopo:**

- `payments`: a operação de capturar na porta do terminal e no `FAKE_PSP`; a captura da pré-autorização Smart POS como intenção ligada a ela (`payment_intent.card_authorization_id`, E19), enviada pelos pedidos da E14 e confirmada pela consulta, com o `PaymentSucceeded` do valor capturado e a venda `CAPTURE` na `card_transaction`; a liberação sem captura pela operação de cancelar a order da E24, com o pedido da pré-autorização da E23, confirmada pela consulta.
- `payments.web`: os pedidos ao provedor com dono pré-autorização (`START_TERMINAL_AUTHORIZATION`, `CANCEL_TERMINAL_AUTHORIZATION`, E23) listáveis, com reenvio e encerramento, por endpoint aditivo próprio (a resposta com `authorizationId` obrigatório), encerrando a exceção temporária à §12 da E23 (D5 do plano da E23).

**Fora de escopo:** caução na conta (E04); adaptador real (E10).

**Critérios de aceite:**

- [x] Pré-autorização Smart POS seguida de captura parcial registra o valor capturado e libera a sobra; captura acima do pré-autorizado → o mesmo erro da E19.
- [x] Pré-autorização Smart POS liberada sem captura fica `RELEASED`, com o pré-autorizado todo liberado, depois de a consulta mostrar a order cancelada.
- [x] O resultado incerto da captura e da liberação é conciliado pela consulta, sem repetir às cegas (ARCHITECTURE §12).
- [x] Os pedidos com dono pré-autorização aparecem numa listagem própria, com `retry` e `dismiss`, sem *breaking change* no `GET /api/v1/payment-provider-requests`.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E19 (captura TEF: uma captura por pré-autorização, `CARD_CAPTURE_EXCEEDS_AUTHORIZED`, `CARD_CAPTURE_IN_PROGRESS`, índice `payment_intent_card_capture_open_uk`) e da E23 (o dono do pedido da pré-autorização e a verificação dela). A captura parcial no adquirente real (a API Orders online documenta só a captura total) fica com a E10.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Captura parcial pode não existir no adquirente escolhido: a porta fica neutra, o `FAKE_PSP` aceita o valor e a E10 confere.

**Evidências e handoff:**

- **Estado em 2026-12-01:** `#concluida` no décimo segundo lote do M7 (cadeia automática, sessão não interativa; retomada numa sessão nova depois da correção da revisão final).
- Plano: `docs/superpowers/plans/2026-12-01-m7-pagamentos-fiscal-e26.md`, 3 fatias (Task 2 crítica, opus high). Revisão de arquitetura (`revisor-arquitetura`, opus): **aprovado com notas** na rodada 0, 0 Crítico; 5 Importantes e 5 Menores aplicados no plano sem re-revisão (I1: captura e liberação pelo provedor da pré-autorização, não pela seleção atual; I2: a captura só sai se ainda cabe; I3: webhook e `dueIds` pegam a `AUTHORIZED` com captura pendente ou liberação pedida; I4: cancelamento `SENT` com a order ainda `AUTHORIZED` depois da janela segura a pré-autorização; I5: `refundSupport` da captura Smart POS por ramo explícito).
- Commits (`a232f00..e6543d9` e o commit de fechamento; plano e revisão em `a232f00`, `a4f511f`):
  - Task 1 (`TerminalProvider.captureOperation`, fio `POST /v1/orders/{id}/capture` do `FAKE_PSP`, operação `CAPTURE_TERMINAL_AUTHORIZATION`, `TerminalCaptureRequestHandler`, migração `payments/V2026_12_01_1500__add_terminal_capture_requests.sql`): `8b9404a`;
  - Task 2 (`startCardCapture`/`sendCardCapture` no Smart POS, confirmação pela consulta com `CardPayments.recordProviderCapture`, vencimento com prova, divergências, `refundSupport`): `d8e228d`;
  - Task 3 (liberação `releaseCardAuthorization`/`sendCardAuthorizationRelease` → `RELEASED`, `releaseStatus`, `CARD_RELEASE_IN_PROGRESS`, `GET /api/v1/card-authorization-provider-requests` com `retry`/`dismiss`): `b80e483`;
  - fim da etapa: `ba6443c` (correção do gate), `fec7cc3` (testador), `5f2faf0` e `e6543d9` (correção da revisão final).
- Revisão final (`2f1b8bf..ba6443c`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 1 Importante e 5 Menores, todos corrigidos. I1 (a cadência da verificação contava a idade da pré-autorização, e a captura ou a liberação feita dias depois esperava até 30 min pelo `PaymentSucceeded`) corrigido em `5f2faf0`: a idade passa a contar da intenção de captura ou do pedido de liberação, com teste da cadência tardia. M1 (teste do `refundSupport` que não distinguia o ramo) e M2 (valor exato do evento) em `5f2faf0`; M3 (relógio em `try/finally`), M4 (texto do custo (e) na §12.2) e M5 (troca de provedor ponta a ponta, `CardCaptureSmartPosProviderSwitchTest`) em `e6543d9`. Sem Crítico, sem re-revisão: o orquestrador conferiu I1 no diff. A preocupação do desenvolvedor sobre retry concorrente com o vencimento `NotPaid` foi refutada pela revisora e pelo testador (`stillFits` recusa). Testador de etapa (opus high): 6 testes de ataque (`CardCaptureSmartPosAttackTest`), nenhum defeito de produção.
- Critérios verificados:
  - captura parcial com a sobra liberada e o `PaymentSucceeded` do capturado; acima do pré-autorizado → `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED`: `CardCaptureSmartPosTest` ("a partial capture confirms the captured amount by polling and releases the rest", "the captured plus the released is always the pre authorized amount"), `CardCaptureSmartPosAttackTest` (valor do evento nas bordas), `CardCaptureSmartPosWebhookTest`;
  - liberação sem captura `RELEASED` com tudo liberado depois da order cancelada: `CardAuthorizationSmartPosReleaseTest` ("a release is sent and confirmed by polling as RELEASED…", webhook, idempotência, vencida liberável);
  - resultado incerto conciliado pela consulta: `TerminalCaptureRequestHandlerTest` ("a read timeout followed by the captured order records sent and never posts the capture again", "…still authorized resends with the same key", "…neither captured nor authorized stays ambiguous"), `CardAuthorizationSmartPosReleaseTest` ("a cancel that timed out and a canceled order sends no second cancel and releases"), `CardCaptureSmartPosMismatchTest`, `CardCaptureSmartPosConcurrencyTest`, `CardCaptureReleaseConcurrencyTest`;
  - listagem própria com `retry`/`dismiss` e a antiga sem mudança: `CardAuthorizationProviderRequestsApiTest`, `PaymentProviderRequestsApiTest` ("the old list stays without the authorization requests and without the new fields"); migração sobre linhas existentes: `ProviderRequestCaptureMigrationTest`;
  - gate `./gradlew build` no `ba6443c`: BUILD SUCCESSFUL in 33m, 6206 testes, 0 falhas; no `e6543d9` (depois da correção): BUILD SUCCESSFUL in 28m 7s, 6214 testes, 0 falhas, 0 ignorados (uma rodada anterior no mesmo HEAD caiu por ambiente: 18 falhas `Connection refused` só nos testes de migração do `persistence`, com o stack Docker de outra sessão subindo; isolados, 19 testes verdes); `check-api-breaking.sh main`: "No breaking changes to report… Nenhuma mudança incompatível (nível ERR) em /api/v1"; `check_test_integrity.py --base 2f1b8bf` (HEAD `e6543d9`): exit 0, sem apontamento; `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 430 + 74 pacotes, "No issues found", lockfiles sem mudança.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **`refundSupport` da captura Smart POS = `NOT_SUPPORTED`** por ramo explícito: o `billing` aceita o reembolso manual dela (H14 c) sem estorno no cartão até haver estorno da captura pela order (E04 ou E10). Alternativa descartada: estender o estorno da E24 à captura (escopo novo). Custo se errada: um reembolso manual sem devolução no cartão até lá.
  - **`FAKE_PSP` aceita captura parcial** pelo padrão das Orders online (a documentação online só traz a total, e o Point não documenta captura); a porta fica neutra e a E10 confere.
  - **Pedido da captura com dono a intenção** (`CAPTURE_TERMINAL_AUTHORIZATION`, um por intenção) e **endpoint próprio** `GET /api/v1/card-authorization-provider-requests` (com `retry`/`dismiss`) para os pedidos com dono pré-autorização, em vez de `intentId` anulável na resposta publicada (que quebraria o contrato). Encerra a exceção temporária à §12 da E23.
  - **Liberação pedida bloqueia a captura** em qualquer situação do pedido (`409 CARD_RELEASE_IN_PROGRESS`): um pedido `DISMISSED` deixa a pré-autorização `AUTHORIZED` até a validade.
  - **Custos aceitos (§12.2, E26):** a `api` anterior falha no `valueOf` de `CAPTURE_TERMINAL_AUTHORIZATION` (voltar a `api` com um desses pedidos aberto exige encerrá-lo antes); a intenção `PENDING` e a order reservada enquanto a pré-autorização está segura, até a E05; a captura feita por fora sem intenção nossa não é vista.
- Dívida: nenhum Importante aberto. Notas do testador (não defeitos): o `CardCaptureReleaseConcurrencyTest` segue probabilístico (a técnica do diário do WireMock fixaria a ordem); o pedido `FAILED` pelo `409` vence com a prova gravada `NeverSent`, nome que não descreve o `409`. Não atacado pelo testador: migração além dos testes existentes; parsing malformado da captura no `FAKE_PSP` (`first_digits`, PAN no id, valores sem duas casas); webhook × polling e captura × liberação determinísticos; liberação sem `PaymentSucceeded` além dos testes da etapa.
- Notas para a próxima etapa:
  - **E04:** a caução no Smart POS consome `startCardAuthorization` (E23), `startCardCapture`/`sendCardCapture` (captura total ou parcial, `CardIntentView` com `mode = SMART_POS`) e `releaseCardAuthorization`/`sendCardAuthorizationRelease`; a leitura `cardAuthorizationTerminal` traz `releaseStatus`; a confirmação é assíncrona (o `PaymentSucceeded` do capturado chega pela verificação, com cadência curta a partir da intenção de captura). O estorno de uma captura Smart POS não existe ainda (`refundSupport = NOT_SUPPORTED`).
  - **E05:** pré-autorizações seguras (`MISMATCH`, `UNKNOWN_STATE`) com captura ou liberação pendente, e a divergência `CARD_APPROVED_AFTER_FINAL` da captura achada depois da intenção final.
  - **E10:** se o adquirente tem captura manual e parcial no terminal, o `409` do cancelamento da order autorizada e a matriz (`docs/payments/provider-port-matrix.md`, duas linhas novas).
  - Maior migração da branch: `payments/V2026_12_01_1500` (acima da `V2026_12_01_1400` da `main`).
  - Captura do brain: `00 Inbox/2026-12-01 - ZenyHotelManager - atualização m7-pagamentos-fiscal E26 - cdc24eb2.md`.
- Gate do fechamento: o do `e6543d9` (BUILD SUCCESSFUL, 6214 testes, 0 falhas); o merge na `main` só acrescenta docs a ele (este commit e o roadmap do M8 que a `main` mudou desde `2f1b8bf`).

---

## E04 — Caução por cartão integrada na conta — #concluida

**Objetivo:** implementar no `billing` a caução integrada da RF-CTA-08 por cartão: a pré-autorização TEF ou Smart POS do `payments` (E19, E23, E26) pedida na conta e vinculada a ela, a captura total ou parcial registrada como recebimento na conta e a liberação sem captura, com o reembolso do capturado sob aprovação (RF-CTA-15). O check-in, o check-out e a caução Pix ficam na E27; a renovação no fechamento, na E28 (H21).

**Por que agora:** o `payments` já tem a pré-autorização, a captura e a liberação nos dois modos (E19, E23, E26), sem consumidor; a conta é o que liga a caução integrada à recepção (E27) e ao fechamento (E28).

**Dependências:** E02, E03, E15 (H10), E16 (H11), E17 (H12), E18 e E19 (H13), E22 (H17), E23 e E24 (H18), E25 (H19), E26 (H20). Independente de E05 (podem rodar em branches separadas); conflito de edição em `api/openapi.yaml`.

**Escopo:**

- `billing`: a caução integrada na conta, ligada pelo id à pré-autorização do `payments` (a caução manual do M3 segue como está); o reporte TEF da pré-autorização e da liberação pela conta, no contrato de duas fases (H14 a); o Smart POS enviado ao terminal depois do commit; a captura pela `PaymentsApi.startCardCapture`, com o recebimento registrado pelo `PaymentSucceeded` no turno da H4 ou "a alocar"; a liberação sem captura nos dois modos.
- Reembolso do recebimento capturado a partir da conta, com aprovação e auditoria, pelos caminhos que já existem (E17, E24, E25 e H14 c).

**Fora de escopo:** check-in, check-out e caução Pix (E27); renovação no fechamento (E28); contas a receber (M10); PDV (M8).

**Critérios de aceite:**

- [x] A caução por cartão integrada (TEF ou Smart POS) pedida na conta cria a pré-autorização do `payments` vinculada à conta, e a leitura da conta mostra a situação dela (teste de módulo).
- [x] O reporte TEF da pré-autorização e da liberação pela conta segue o contrato de duas fases (H14 a); no Smart POS, a pré-autorização, a captura e a liberação saem para o terminal só depois do commit.
- [x] A captura total ou parcial pela conta é limitada ao pré-autorizado e, confirmada, vira recebimento na conta no turno da H4 (ou "a alocar"), uma vez só, com a sobra liberada.
- [x] Reembolso sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado e refletido na conta como nova linha (RN-03), também no recebimento de uma caução capturada.
- [x] `ApplicationModules.verify()` passa; toda dependência nova segue a regra por camadas e está na tabela da ARCHITECTURE §3.1.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da M3 E09 (caução manual: `CardPreAuthorization` já existe no `billing`, com a expiração calculada na leitura, sem job, validade máxima de 90 dias e `BillingApi.cardPreAuthorizationsExpiring` feita para o fechamento do dia e a renovação do M7), da E15, da E17, da E22 (pedido de recebimento, regra H4, Smart POS na conta) e as notas da E19 e da E26 para a E04 (a `PaymentsApi` da pré-autorização).
- Os testes de módulo seguem o `Scenario` do Spring Modulith, como nos marcos anteriores.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Prazo de validade de pré-autorização varia por adquirente: a validade é a do `payments` (`pre-authorization-validity`), revista na E10.

**Evidências e handoff:**

- **Estado em 2026-12-01:** `#concluida` no décimo terceiro lote do M7 (cadeia automática, sessão não interativa).
- **Ajuste na conferência (H21):** a E04 original somava cerca de seis fatias e foi dividida em E04 (esta, `billing`), E27 (check-in, check-out e caução Pix) e E28 (renovação no fechamento); os critérios do check-in, do check-out, da caução Pix e da renovação foram para elas.
- Plano: `docs/superpowers/plans/2026-12-01-m7-pagamentos-fiscal-e04.md`, 3 fatias, nenhuma crítica (R3). Revisão de arquitetura (`revisor-arquitetura`, opus): **aprovado com notas** na rodada 0, 0 Crítico; 8 Importantes e 7 Menores aplicados no plano sem re-revisão (I1: o encerramento da conta considera a caução integrada; I2: a mudança do modo do pedido de recebimento atualiza a E22; I3: lista paginada; I4: contrato de duas fases exaustivo; I5: `Riscos:` completos; I6: reporte TEF para a Task 3; I7: comandos de verificação; I8: estorno da captura Smart POS para a E10).
- Commits (`86b450d..6f43552` e o commit de fechamento; plano em `06817b3`, `59c18f8`):
  - Task 1 (recurso `/folios/{folioId}/card-authorization-requests`: pedido, leitura paginada, envio Smart POS depois da transação; tabela imutável `billing.card_authorization_request`, migração `billing/V2026_12_01_1600__create_card_authorization_requests.sql`): `b14cf04`, `2ac06f5`, `efbca1f`;
  - Task 2 (captura pela conta como pedido de recebimento de cartão, registrado pelo `PaymentSucceeded` no turno da H4; modo do cartão do pedido de recebimento tirado da intenção): `69139e1`;
  - Task 3 (reportes TEF `card-result`/`release-result`, liberação Smart POS, encerramento da conta com caução integrada aberta, reembolso do capturado, ARCHITECTURE §12.2 "Caução integrada na conta (M7 E04)"): `2e3f3d5`, `d1e3ef1`, `64681ca`, `4b03021`, `954bb73`, `c5e1850`;
  - fim da etapa: `e0129b8` (correção do gate: a tabela registrada em `billingAppendOnlyTables` e o guarda de cartão do contrato), `b75b512` (testador), `6f43552` (correção da revisão final).
- Revisão final (`86b450d..e0129b8`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 2 Importantes e 5 Menores. I1 (a `PENDING` de janela vencida não bloqueava o encerramento, mas o `payments` ainda a aprova nos dois modos) corrigido em `6f43552`: toda `PENDING` bloqueia (R9, revoga a R6). I2 (403 de `capture`/`release`, captura com conta encerrada) coberto pelo testador em `b75b512`. M1 (corpo da captura estrito), M2 (`checkNotNull` na leitura ausente), M3 (a Smart POS vencida pela validade sem liberação bloqueia o encerramento, R10) e M4 (trilha no teste do `/refund` manual) corrigidos em `6f43552`, conferidos no diff pelo orquestrador (sem Crítico, sem re-revisão); M5 (`valueOf` dos enums do `payments`) só registrado (padrão do projeto).
- Testador de etapa (opus high): 12 testes novos (`CardAuthorizationRequestAttackTest`), todos verdes, nenhum defeito de produção. Não atacou: concorrência reporte TEF × captura × `PaymentSucceeded`; `release-result` depois de uma captura; reporte TEF da captura com valor divergente; captura com a caução vencida (`422`); MDC e log de produção.
- Verificação mecânica (`check_test_integrity.py --base 86b450d`): exit 0, sem apontamentos (também por fatia e depois de cada correção).
- Scanner: `osv-scanner 2.7.1 scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → 504 pacotes, "No issues found"; o `settings-gradle.lockfile` não tem extrator no osv-scanner (R8); a etapa não muda dependências.
- Gate: construção em `c5e1850` vermelho (6254 testes, 2 falhas em testes-guarda), corrigido; `e0129b8` verde (6254, 0 falhas); **pós-correção em `6f43552`: `./gradlew build` BUILD SUCCESSFUL in 26m 27s, 6270 testes, 0 falhas; `check-api-breaking.sh main`: nenhuma mudança `ERR` em `/api/v1`**. A `main` não andou desde `e611b1c`; o commit de fechamento só acrescenta docs.
- Critérios verificados: (1) `CardAuthorizationRequestsApiTest`, `CardAuthorizationRequestSmartPosTest`; (2) `CardAuthorizationRequestReportTest`, `CardAuthorizationRequestReleaseTest`, envio depois da transação nos testes Smart POS; (3) `CardAuthorizationCaptureFlowTest`, `CardAuthorizationCaptureSmartPosTest` (300,00 de 500,00, sobra 200,00, um só pagamento com webhook e polling); (4) `CardAuthorizationCaptureRefundTest` (TEF pela E25 e Smart POS pelo `/refund` manual, `403 APPROVAL_REQUIRED` sem aprovação, linha nova auditada com aprovação); (5) `ModularityTest` no gate, nenhuma aresta nova; (6) gate pós-correção.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H21:** E04 dividida em E04, E27 e E28 (só organização).
  - **R9 (encerramento):** toda caução integrada `PENDING` bloqueia o encerramento da conta (`409 FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION` com `cardAuthorizationRequestIds`), porque o `payments` ainda pode aprová-la; custo: uma `PENDING` Smart POS segura (`held`) bloqueia até a conciliação (E05). Alternativa descartada: bloquear só até a janela mais a `expiry-grace` e sem `held`.
  - **R10 (encerramento):** no Smart POS, a pré-autorização vencida pela validade sem liberação pedida bloqueia o encerramento (a order ainda reserva o valor); no TEF, a vencida segue sem bloquear (decisão do usuário de 2026-10-20, para a caução manual).
  - **D9 (e):** o estorno no cartão da captura Smart POS fica para a E10; até lá, o recebimento de uma caução Smart POS capturada só tem o `/refund` manual (H14 c), com aprovação.
  - **R5:** os reportes TEF e a liberação pela conta não gravam trilha no `billing` (`audit.noChanges()`, como o `card-result` da E03); a trilha é a do `payments`, com o ator.
- Notas para a próxima etapa:
  - **E27:** a `BillingApi` não ganhou nada nesta etapa (D8): o check-in precisa de uma operação para pedir a caução integrada na transação do check-in (o `CardAuthorizationRequestService.request` confere a permissão e trava a conta), e o check-out, para capturar (o pedido de recebimento da captura exige turno aberto) e liberar; a captura e a liberação são assíncronas (Smart POS pela consulta, TEF pelo reporte). O `closeFolio` já recusa a caução integrada aberta (R9, R10). O extrato da conta (`FolioStatementService`) segue só com as cauções manuais. O check-out de hoje libera as cauções manuais pela `BillingApi.releaseCardPreAuthorization`.
  - **E28:** a ARCHITECTURE §12.2 diz que o servidor não renova a pré-autorização TEF (renovar é uma nova mais a liberação da antiga); a integrada vence pela validade do `payments` (`pre-authorization-validity`, padrão `P7D`); a listagem por vencimento das integradas não existe (a `cardPreAuthorizationsExpiring` só lê as manuais).
  - **E05:** pré-autorizações `PENDING` Smart POS seguras bloqueiam o encerramento da conta até a conciliação (R9).
  - **E10:** o estorno da captura Smart POS pela order (D9 e) e o `refundSupport` da captura.
  - Maior migração da branch: `billing/V2026_12_01_1600` (acima da `payments/V2026_12_01_1500` da `main`).
  - Captura do brain: `00 Inbox/2026-12-01 - ZenyHotelManager - atualização m7-pagamentos-fiscal E04 - bba6ffb5.md`.

---

## E27 — Caução no check-in e no check-out, e caução Pix — #concluida

**Objetivo:** levar a caução integrada da E04 à recepção (RF-CTA-08): o check-in oferece a caução por cartão integrada, o check-out captura só o saldo devido, limitado ao pré-autorizado, e libera a sobra, e a caução por Pix é uma cobrança seguida da devolução do excedente (H21).

**Por que agora:** depende da caução integrada na conta (E04).

**Dependências:** E04.

**Escopo:**

- `frontdesk`: check-in passa a oferecer caução integrada; check-out captura o necessário e libera a sobra (`frontdesk` → `payments`, `billing`, permitido pelo grafo).
- `billing`: caução via Pix como cobrança (E15) seguida de devolução do excedente (E17).

**Fora de escopo:** renovação no fechamento (E28); contas a receber (M10); PDV (M8).

**Critérios de aceite:**

- [x] Check-in com caução por cartão cria pré-autorização vinculada à conta da reserva (teste de módulo).
- [x] Caução por Pix gera cobrança e, no check-out, devolução do excedente.
- [x] Check-out captura só o saldo devido (limitado ao pré-autorizado) e libera a sobra; o saldo da conta fica zero (RN-06).
- [x] `ApplicationModules.verify()` passa; toda dependência nova segue a regra por camadas e está na tabela da ARCHITECTURE §3.1.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da E04 e os do M5 (check-in, que já registra a caução manual pela `BillingApi.registerCardPreAuthorization`, e check-out no `frontdesk`, que libera as cauções manuais pela `BillingApi`).
- A captura e a liberação integradas são assíncronas (o Smart POS se confirma pela consulta; o TEF, pelo reporte do cliente): o plano decide como o check-out espera ou encadeia a captura.
- Check-in e check-out: `frontdesk` ainda não depende de `payments` (só da `BillingApi`); a aresta está na §3.1 e entra no `FrontdeskModule` e no `ModularityTest` se a etapa a usar.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- O check-out com captura assíncrona pode ficar à espera do terminal: o plano define o caminho de quem não completa a captura.

**Evidências e handoff:**

- **Estado em 2026-12-02:** `#concluida` no décimo quarto lote do M7 (cadeia automática, sessão não interativa, uma etapa).
- **Ajuste na conferência:** o check-out continua de uma transação só (§6.1) e não espera nem encadeia a captura assíncrona: entra um passo explícito, o **acerto da caução** (`POST /api/v1/reservations/{id}/deposit-settlement`), que lança as cobranças da noite da chegada e o late, captura das cauções por cartão só o saldo devido de cada conta, libera as que sobram e devolve sugestões de devolução do excedente Pix; o check-out vem depois, com tudo confirmado. A rota real é `/reservations/{id}` (o `StaysController` é mapeado em `/reservations`).
- Plano: `docs/superpowers/plans/2026-12-01-m7-pagamentos-fiscal-e27.md`, 3 fatias, todas críticas (T1 autorização; T2 valor e autorização; T3 valor). Revisão de arquitetura (`revisor-arquitetura`, opus): **bloqueado** na rodada 0 com 1 Crítico, corrigido sem re-revisão (C1: a devolução Pix automática dentro do acerto não funcionava, porque o token de aprovação vale uma vez para um recebimento e um valor, §8.2, e punha ação sensível na `BillingApi`; o acerto passou a devolver `refundSuggestions`, pedidas pelo cliente no `refund-requests` da E17). 8 Importantes e 7 Menores aplicados (turno antes de lançar; o acerto trava a conta e serializa; "em andamento" com os "a alocar"; variantes `…Authorized` sem permissão na `BillingApi`; o cálculo numa operação por conta do `billing`; o late sobre o que resta da chave; `Riscos:` com parsing; DTOs na guarda de PAN; a D4 na Task 3).
- Commits (`45e2058..e2b9678` e o commit de fechamento; plano em `7b0fe10`, `fad017d`):
  - Task 1 (`deposit` no check-in e no walk-in: `CARD` TEF/Smart POS pela pré-autorização da E04 ou `PIX` pelo pedido de recebimento da E15, `billing.payments.receive` exigida, envio depois da transação): `c2336ee`, `84039ee`;
  - Task 2 (acerto da caução por cartão: `FolioDepositSettlementRules` puro e `FolioDepositSettlementService` no `billing`, `DepositSettlementService` no `frontdesk`, `409 DEPOSIT_SETTLEMENT_IN_PROGRESS`): `afdb028`, `1d2b126`, `20c9a67`, `4c895b0`;
  - Task 3 (sugestões de devolução do excedente Pix, late com a chave `frontdesk:late-check-out:<reservationId>` no acerto e no check-out com `409 LATE_CHECK_OUT_ALREADY_POSTED`, ARCHITECTURE §12.2 "Caução na recepção (M7 E27)" e §7): `5c23dcd`, `c68c3f7`, `d36956a`, `feba7cc`;
  - fim da etapa: `34dfec6` (gate: `@Audited` no acerto, ação `billing.folio.deposit-settlement`), `9b8003c` e `063f4a3` (testador), `c70fe8b`, `fd49e37`, `e2b9678` (correção da revisão final).
- Revisão final (`45e2058..063f4a3`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 1 Importante e 9 Menores. I1 (um recebimento por cartão comum ainda pendente não segurava o acerto: cobrança em dobro) corrigido em `c70fe8b` (todo pedido de recebimento em andamento ou "a alocar" segura o acerto; teste vermelho antes da correção), conferido no diff pelo orquestrador, sem re-revisão (sem Crítico). M1 (corrida acerto × check-out no late), M2 (a caução `PENDING` também exige o turno antes de lançar), M3 (custo da liberação Smart POS com envio falho), M4 (`requestPixDeposit` recusa validade fora de 1 a 60 min), M5 (o late já lançado aceito sem a política), M7 (repetir o `409` com outra `Idempotency-Key`) e M8 (§7) corrigidos; M6 (teste escrito depois do código) e M9 (lacunas de teste declaradas) só registrados.
- Testador de etapa (opus high): as duas listas-guarda (`PaymentsApiTest` com `cardAuthorizationRequestId`; `GUARDED_FRONTDESK_TYPES` com `StayDepositRequest` e `DepositSettlementRequest`) e 8 ataques (`FrontdeskDepositSettlementAttackTest`), todos verdes, nenhum defeito por teste. Não atacou: acerto × `card-result` da caução; acerto × pagamento (achado depois pela revisão, I1); walk-in com PAN em `deposit.card.terminal` pela API (coberto pela guarda de arquitetura); a trilha `frontdesk.stay` com `depositMethod`.
- Verificação mecânica (`check_test_integrity.py --base 45e2058`): exit 0, sem apontamentos (também por fatia e depois da correção); avisos `SEM_SOUL` só nos dois commits do plano do orquestrador (trailer separado do `Co-Authored-By` por linha em branco), justificados pela revisora.
- Scanner: `osv-scanner 2.7.1 scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → 504 pacotes, "No issues found"; a etapa não muda dependências.
- Gate: construção em `feba7cc` vermelho (6321 testes, 2 falhas em testes-guarda: `@Audited` e a lista do `PaymentsApiTest`), corrigido; `063f4a3` verde (6329, 0 falhas); **pós-correção em `e2b9678`: `./gradlew build` BUILD SUCCESSFUL in 25m 12s, 6331 testes, 0 falhas; `check-api-breaking.sh main`: nenhuma mudança `ERR` em `/api/v1`**. A `main` não andou desde `d0ca6ed`; nenhuma migração; o commit de fechamento só acrescenta docs.
- Critérios verificados: (1) `FrontdeskCheckInDepositApiTest`, `FrontdeskWalkInApiTest`; (2) `FrontdeskPixDepositSettlementTest` (caução Pix 500,00, lançamentos 320,00, sugestão de 180,00, devolução confirmada e check-out com saldo zero) e `FolioDepositSettlementTest`; (3) `FrontdeskDepositSettlementApiTest` (TEF e Smart POS: 300,00 de 500,00, sobra 200,00, check-out com saldo zero; roteamento; recusada; "a alocar"; concorrência) e `FrontdeskDepositSettlementAttackTest`; (4) `ModularityTest` no gate, nenhuma aresta nova (`frontdesk` → `billing` já existia); (5) gate pós-correção.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **D2 (fluxo do check-out):** o acerto da caução é um passo explícito do cliente antes do check-out, que lança o late e as cobranças da noite da chegada antes da saída; o hóspede que desiste do check-out fica com o late lançado (o operador estorna). Alternativas descartadas: check-out assíncrono (`202` e conclusão por evento) e check-out que espera a captura.
  - **D5/C1 (devolução Pix):** o acerto só sugere as devoluções do excedente; o cliente pede cada uma pelo `refund-requests` da E17, com aprovação. O reembolso automático no acerto exigiria um token que aprove vários reembolsos (mudaria a §8.2): decisão de arquitetura, não tomada.
  - **D1:** a caução no check-in exige também `billing.payments.receive`; a caução Pix tem validade de 1 a 60 min e exige turno aberto (sem turno, o check-in inteiro é desfeito).
  - **D4:** o late tem a chave da reserva; um late de outro valor depois de lançado pelo acerto é `409 LATE_CHECK_OUT_ALREADY_POSTED`; depois de estornado, um late novo entra só pelo `billing` (custo aceito).
- Notas para a próxima etapa:
  - **E28:** a caução integrada da recepção é a mesma da E04 (`billing.card_authorization_request`); o acerto não renova nada. A liberação Smart POS com envio `FAILED`/`DISMISSED` segura o acerto e o encerramento até `retry` ou conciliação.
  - **E05:** pré-autorizações `PENDING` seguras e pedidos de recebimento ou reembolso "a alocar" seguram o acerto (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS` com os ids).
  - Custos aceitos (§12.2 "Caução na recepção"): o desfazer check-in não libera a caução integrada nem o Pix pedidos no check-in; o extrato da conta segue só com as cauções manuais; a caução TEF é liberada no terminal pelo cliente (`TERMINAL_RELEASE`).
  - Maior migração da branch: segue `billing/V2026_12_01_1600` (a etapa não criou migração).
  - Captura do brain: ver o commit de fechamento.

---

## E28 — Renovação da caução no fechamento do dia — #concluida

**Objetivo:** implementar o controle de validade da caução da RF-CTA-08 no fechamento do dia: a etapa 600 trata as cauções perto do vencimento, de forma idempotente, com alerta em falha (RF-NOT-01) (H21).

**Por que agora:** depende da caução integrada na conta (E04).

**Dependências:** E04.

**Escopo:**

- `endofday`: a etapa existente `card-pre-authorizations` (posição 600) renova ou aponta as pré-autorizações perto do vencimento (ARCHITECTURE §13), com alerta em falha.

**Fora de escopo:** check-in e check-out (E27); contas a receber (M10).

**Critérios de aceite:**

- [x] A etapa de renovação do fechamento renova pré-autorizações que vencem antes da próxima data configurada e, retomada após falha, não renova de novo as já renovadas (teste). **Ajustado (D1 do plano, ARCHITECTURE §12.2):** o servidor não renova (TEF, Smart POS e manual exigem o cartão ou o operador); a etapa 600 aponta cada caução que vence antes do próximo fechamento mais o horizonte e, retomada após falha, não aponta de novo para a mesma data.
- [x] Falha na renovação gera notificação via `notifications` (RF-NOT-01). **Ajustado:** cada caução a renovar vira pendência da etapa 600, avisada agrupada por `notifications.end-of-day-pending`; a falha da própria etapa já gera pendência e aviso pelo motor.
- [x] `ApplicationModules.verify()` passa; toda dependência nova segue a regra por camadas e está na tabela da ARCHITECTURE §3.1.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff do M6 (como uma etapa do fechamento do dia é definida e tornada idempotente) e o da E04.
- **Renovação no fechamento (M6):** a etapa já existe, `CardPreAuthorizationsStep` (`card-pre-authorizations`, posição 600, nome publicado que nunca muda), e hoje termina sempre `NOT_APPLICABLE`; a renovação entra nela, sem etapa nova nem posição nova. Ela age sobre o hotel inteiro: os testes que a rodam com as etapas reais usam `@EndOfDayIntegrationTest` (H10 do M6), e os que afirmam pendências filtram pelas próprias referências ou pelo `step_name`, porque a etapa 950 levanta as pendências que outros testes deixam no banco isolado (handoff da M6 E13). A aresta `endofday → payments` está na ARCHITECTURE §3.1, mas não no `EndOfDayModule`: se a renovação passar pelo `payments`, entra no módulo e no `ModularityTest` nesta etapa. O KDoc do `EndOfDayModule` já justifica `billing` pelas pré-autorizações.
- **Renovação no TEF e no Smart POS:** a ARCHITECTURE §12.2 ("Pré-autorização TEF (M7 E19)") diz que o servidor não renova um TEF reportado pelo cliente (renovar é uma pré-autorização nova, reportada pelo cliente, mais a liberação da antiga) e que a etapa 600 lista as pré-autorizações perto do vencimento e alerta; a pré-autorização Smart POS também precisa do cartão no terminal. O plano ajusta o primeiro critério a isso e registra o ajuste no handoff.
- Falha de renovação: decida no plano se vira `EndOfDayIssue` da etapa 600, notificação ou as duas, sem parar o fechamento por uma pré-autorização (a etapa que lança exceção deixa a execução `FAILED` e a data parada).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Prazo de validade de pré-autorização varia por adquirente: tornar a antecedência de renovação configurável e revisar em E10.

**Evidências e handoff:**

- **Estado em 2026-12-03:** `#concluida` no décimo quinto lote do M7 (cadeia automática, sessão não interativa, uma etapa), com dívida (abaixo).
- **Ajuste na conferência:** os critérios 1 e 2 foram ajustados de "renova" para "aponta e avisa", como as notas da etapa previam: a §12.2 já dizia que o servidor não renova o TEF, e o Smart POS e a caução manual também exigem o cartão no terminal ou o operador.
- Plano: `docs/superpowers/plans/2026-12-02-m7-pagamentos-fiscal-e28.md`, 2 fatias, nenhuma crítica, `Riscos:` dado pessoal ou segredo. Revisão de arquitetura **dispensada** (a §12.2 já decidia listar e alertar; sem contrato público, migração, aresta nem peça de runtime nova); a revisora final conferiu a dispensa contra o diff: válida.
- Commits (`48eab02..130508f` e o commit de fechamento):
  - Task 1 (`PaymentsApi.cardAuthorizationsToReview(from, to, limit)`: gravadas `AUTHORIZED` com `valid_until < to` e (`valid_until >= from` ou Smart POS), até 1000; `BillingApi.cardAuthorizationRequestsExpiring(from, to)` com `IntegratedDepositExpiry`, só tipos do `billing`): `90eb374`, `62f1e7f`;
  - Task 2 (`CardPreAuthorizationsStep` aponta as cauções; propriedade `zeny.endofday.card-pre-authorizations.warning-horizon`, padrão `P1D`, de `PT0S` a `P30D`; ARCHITECTURE §12.2 e §13): `2d49298`;
  - fim da etapa: `915471d`, `d732eb1` (testador), `66d87ae` (correção da revisão final), `001ee40`/`f01bc33` (relatório do testador versionado por engano e tirado do índice), `99b10ae`, `130508f` (plano).
- O que a etapa 600 faz: janela `[agora, max(vencimento do próximo fechamento, agora) + horizonte)` (o vencimento é o `EndOfDaySchedule.dueAt` de `businessDate + 1`, com o horário do fechamento e o fuso do hotel); uma pendência por caução: `CARD_PRE_AUTHORIZATION_EXPIRING` (manual não vencida), `CARD_AUTHORIZATION_EXPIRING` (integrada `AUTHORIZED` sem liberação pedida, TEF ou Smart POS), `CARD_AUTHORIZATION_EXPIRED_HOLDING` (Smart POS vencida que ainda segura valor) e `CARD_AUTHORIZATIONS_TRUNCATED` (uma leitura atingiu o corte de 1000); referência = id opaco; mensagem só com conta (id), modo, situação e validade. `DONE` com pendência, `NOT_APPLICABLE` sem. Só lê; a falha da leitura falha a etapa e a retomada a repete.
- Revisão final (`48eab02..d732eb1`, `revisor-seguranca`, opus): **bloqueado**, 1 Crítico, 0 Importante, 5 Menores. C1 (a janela terminava no início de `businessDate + 1` mais o horizonte e deixava de fora, todo dia, as cauções que vencem entre 00:00 e o horário do fechamento, padrão 03:00; com o fechamento atrasado, a janela ficava vazia) corrigido em `66d87ae`, com a janela ancorada no próximo fechamento; M1 (corte silencioso), M3 (teste determinístico, `CardPreAuthorizationsStepWindowTest`), M4 (teste frágil no banco compartilhado) corrigidos; M5 (plano) corrigido em `130508f`; M2 (SPEC ainda diz "renovar") vai às decisões abaixo. **Re-revisão escopada** (`d732eb1..130508f`, opus): **aprovado com ressalvas**, 0 Crítico, 1 Importante (dívida), 1 Menor (dívida), C1 fechado sem buraco entre execuções (sobreposição = o horizonte).
- Testador de etapa (sonnet, rodado antes do gate por ruling, para ajustar no mesmo despacho dois testes seus que afirmavam a 600 sempre `NOT_APPLICABLE`): 3 testes novos (situações nunca apontadas, TEF vencida acumulada não empurra a viva do corte, pendência e aviso sem dado do cartão), nenhum defeito de produção. Não atacou: captura manual pela API, boot do contexto com horizonte inválido, concorrência.
- Verificação mecânica (`check_test_integrity.py --base 48eab02`): exit 1, dois apontamentos justificados pela revisora: `ASSERCAO_REMOVIDA` (`raised.shouldBeEmpty()` em `RoomsAndPreAuthorizationStepsAttackTest`, contrato antigo da 600) e `DEV_TESTE_DO_TESTADOR` (`window()` do `CardPreAuthorizationsStepTest`, pedido pelo C1). Por fatia: exit 0.
- Scanner: `osv-scanner 2.7.1 scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → 504 pacotes, "No issues found"; a etapa não muda dependências.
- Gate: construção em `f01bc33` vermelho (6351 testes, 1 falha num teste do testador ancorado no relógio de parede), corrigido; `d732eb1` verde (6351, 0 falhas, 37m 24s); **pós-correção em `130508f`: `./gradlew build` BUILD SUCCESSFUL in 35m 32s, 6360 testes, 0 falhas; `check-api-breaking.sh main`: "No changes detected"**. Nenhuma migração; a `main` não andou desde `28e69a9`; o commit de fechamento só acrescenta docs.
- Critérios verificados: (1) `CardPreAuthorizationsStepTest` (três tipos com o motor real, borda início(D+2)+1h, retomada após falha na 600 e na 700), `CardPreAuthorizationsStepWindowTest`, `CardAuthorizationRequestsExpiringTest`, `CardAuthorizationsExpiringTest`; (2) aviso agrupado `notifications.end-of-day-pending` no `CardPreAuthorizationsStepTest`; (3) `ModularityTest` no gate, nenhuma aresta nova; (4) gate pós-correção.
- **Dívida** (Importante e Menor da re-revisão, abertos):
  - `src/test/kotlin/com/zeny/hotel/endofday/RoomsAndPreAuthorizationStepsAttackTest.kt:310-321` (teste do testador) ainda calcula o fim da janela pela fórmula antiga (início de `today + 1` mais `P1D`): uma caução que vença entre o fim antigo e o novo é apontada e o teste espera lista vazia; pode falhar de forma intermitente. Correção: o testador troca pelo `dueAt` e pelo `max(agora)` da etapa.
  - `CardPreAuthorizationsStep`: o corte da leitura integrada vale antes dos filtros do `billing` (sem pedido, liberação pedida), então 1000 lidas e menos sobreviventes não sinalizam `CARD_AUTHORIZATIONS_TRUNCATED`; e `READ_LIMIT` duplica os dois `MAX_EXPIRING`. Correção: o `billing` informa o corte. Risco baixo para 30 UHs.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **D1 (aponta, não renova):** a etapa 600 aponta e avisa, sem renovar; a SPEC RF-CTA-08 ("renovação no fechamento do dia") e RF-FEC-02 (passo 6) ainda dizem "renovar" (M2 da revisão): proposta, ajustar o texto da SPEC para "controle de validade, com aviso das cauções a renovar no fechamento do dia". Alternativas descartadas: renovar a manual estendendo a validade (o servidor não sabe se o adquirente estendeu); `notifications.integration-failure` por caução (não há integração que falhou).
  - **D2 (janela e horizonte):** `zeny.endofday.card-pre-authorizations.warning-horizon` padrão `P1D` (cada caução é avisada em dois fechamentos seguidos); revisto na E10 com a validade real do adquirente.
  - **D4 (leitura):** a TEF vencida segue gravada `AUTHORIZED` no `payments` (lida `EXPIRED`); a leitura tem limite inferior para ela não ocupar o corte; a Smart POS vencida com liberação travada (`FAILED`/`DISMISSED`) ainda acumula (raro).
- Notas para a próxima etapa:
  - **E05:** a Smart POS vencida que segura valor aparece todo dia como `CARD_AUTHORIZATION_EXPIRED_HOLDING` até a liberação ou a conciliação.
  - **E10:** rever o horizonte e a validade (`pre-authorization-validity`) com o adquirente real; a renovação de verdade, se o adquirente permitir estender, entra ali.
  - Maior migração da branch: segue `billing/V2026_12_01_1600` (a etapa não criou migração).
  - Captura do brain: `00 Inbox/2026-12-03 - ZenyHotelManager - atualização m7-pagamentos-fiscal E28 - 48caa0e5.md`.

---

## E05 — Conciliação de pagamentos — #concluida

**Objetivo:** confrontar as transações informadas pelo provedor com os pagamentos registrados (RF-PAG-05) e destacar divergências: pagamento sem transação, transação sem pagamento, valor diferente e TEF "não verificado" sem correspondência.

**Por que agora:** é o controle que cobre o risco do TEF reportado pelo cliente (ARCHITECTURE §12) e de confirmações tardias de Pix (E02).

**Dependências:** E02, E03, E18 (H13), E22 (H17). Independente de E04 (podem rodar em branches separadas); conflito de edição em `api/openapi.yaml`.

**Escopo:**

- `payments`: consulta de transações do provedor por período via porta; importação manual de extrato (CSV) como alternativa quando o provedor não oferecer API.
- Execução de conciliação por período e provedor, com resultado persistido e divergências classificadas; marcação de TEF como verificado quando conciliado.
- Endpoint de consulta e de resolução manual de divergência (com motivo, auditada).
- Job diário opcional com ShedLock e alerta quando houver divergência.

**Fora de escopo:** conciliação bancária e financeiro administrativo (SPEC Q-01, fora da v1).

**Critérios de aceite:**

- [x] Testes cobrem os quatro tipos de divergência com dados falsos.
- [x] Pagamento TEF com transação correspondente passa a "verificado".
- [x] A importação de CSV produz o mesmo resultado que a consulta pela porta para o mesmo conjunto de transações (teste).
- [x] Transações perto da meia-noite são comparadas no fuso do hotel, sem falso positivo (teste).
- [x] Resolução manual exige motivo, é auditada e não altera o pagamento original.
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- A marcação "não verificado" do TEF vem de E03 e a confirmação tardia de cobrança Pix expirada fica registrada como divergência em E02: leia os handoffs das duas.
- O handoff da M3 E08 ("Notas para o marco M7") indica a chave da comparação: as intenções do provedor contra `billing.payment` pelo `payment_intent_id` e pela referência do provedor (`payments.payment_intent.provider_reference`); o TEF reportado pelo cliente entra como um provedor cuja confirmação vem pela API.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Formato do extrato depende do fornecedor: importação de CSV com mapeamento configurável, revisada em E09 e E10.

**Evidências e handoff:**

- **Estado em 2026-12-03:** `#concluida` no décimo sexto lote do M7 (cadeia automática, sessão não interativa, uma etapa), com dívida (abaixo).
- **Ajuste na conferência (H22):** a E05 foi dividida; o núcleo da conciliação ficou aqui e as notas "E05" dos handoffs da E01 à E28 que mudam estado de intenção, pré-autorização ou pedido foram para a etapa nova E29. Nesta etapa essas situações já aparecem como divergência da execução.
- Plano: `docs/superpowers/plans/2026-12-03-m7-pagamentos-fiscal-e05.md`, 3 fatias, nenhuma crítica; `Riscos:` autorização, dado pessoal (PAN no extrato), valor monetário, migração, concorrência e entrada externa. Revisão de arquitetura (`revisor-arquitetura`, opus, rodada 0): **bloqueado** por 1 Crítico (C1: a `divergence_key` do lado do provedor colidia entre adquirentes e entre NSUs reutilizados) e 9 Importantes, todos aplicados no plano sem re-revisão (**corrigido sem re-revisão**): chave v1 com adquirente e data local; Pix pelo endToEndId; Smart POS pelo aprovado no período; desempate do TEF; D11 registrada; cursor; `text/csv` em memória; job por gatilho frequente; prazo total e `correlationRef`.
- Commits (`7b7a3ce..fd91d12` e o commit de fechamento):
  - roadmap e plano: `092d496`, `0674555`, `e358d31`;
  - Task 1 (fontes: `TransactionSource` no `FAKE_PSP` com `GET /pix` e pesquisa de pagamentos paginados, `StatementCsvParser` com formatos configuráveis e guarda de PAN em toda célula): `04fc3fb`;
  - Task 2 (`ReconciliationService`, migração `payments/V2026_12_03_1000__create_reconciliations.sql` com três tabelas *append-only*, `reconciledAt` e `CardVerification.RECONCILED`): `e479b74`;
  - Task 3 (seis endpoints em `/api/v1/payments/reconciliations`, permissão `payments.reconciliation.manage`, resolução auditada, `ReconciliationJob` `payments-reconciliation-daily`, ARCHITECTURE §3.1, §12.2 "Conciliação (M7 E05)" e §13): `dc23a84`;
  - fim da etapa: `019dfa2` (correção do gate, só testes), `1d89bce` (testador), `b2f6301` (correção da revisão final), `fd91d12` (testador, teste contestado).
- Revisão final (`7b7a3ce..019dfa2`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 5 Importantes, 5 Menores. I1 (referência de cartão com 13+ dígitos dava 500 pelo `CHECK`, e o job parava a data sem alerta), I2 (`acquirer` com 13+ dígitos ou PAN dava 500), I3 (`provider` do extrato não conferido nem guardado contra PAN), I4 (motivo com espaços dava 500) e I5 (`POST …/statements` sem `requestBody` no contrato) corrigidos em `b2f6301`, conferidos pelo orquestrador no diff (sem Crítico, sem re-revisão); M1, M2, M3 e M5 corrigidos; M4 nas notas da E29.
- Testador de etapa (opus, effort high): 10 testes novos (`StatementCsvParserAttackTest`, `ReconciliationHardeningTest`, `ReconciliationPortHardeningTest`); 3 defeitos de produção, os mesmos I1, I2 e I4, corrigidos no código; um teste contestado (extrato com `FAKE_PSP` desligado) corrigido por ele em `fd91d12`. Não atacou: o job concorrendo com a execução manual, a meia-noite além dos testes existentes, PAN no cabeçalho do CSV.
- Verificação mecânica (`check_test_integrity.py --base 7b7a3ce`): exit 1, um apontamento justificado pela revisora (`ASSERCAO_REMOVIDA` em `PaymentProvidersSelectionTest`: `transactions(fake)` deixou de ser nulo e a asserção virou `shouldNotBeNull().code shouldBe fake`). Por fatia e na correção: exit 0.
- Scanner: `osv-scanner scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → 430 + 74 pacotes, "No issues found"; a etapa não muda dependências (o `settings-gradle.lockfile` não tem extrator no osv-scanner).
- Gate: construção em `dc23a84` vermelho (6440 testes, 3 falhas: a lista de campos `card*` do teste de PAN sem o `cardTransactionId`, o teste da janela ancorado na data operacional do banco compartilhado e o `FnrhIntegrationLogAttackTest`, que passou isolado duas vezes e no gate seguinte), corrigido; `019dfa2` verde (6440, 0 falhas); **pós-correção em `fd91d12`: `./gradlew build` BUILD SUCCESSFUL in 27m 45s, 6456 testes, 0 falhas; `check-api-breaking.sh main`: "Nenhuma mudança incompatível (nível ERR) em /api/v1"**. Migração acima da maior da `main` (`billing/V2026_12_01_1600`); a `main` não andou desde `7b7a3ce`; o commit de fechamento só acrescenta docs.
- Critérios verificados: (1) `ReconciliationClassificationTest` (os quatro tipos, casado, ambíguo, desempate e chave por adquirente e data); (2) `ReconciliationTefVerificationTest` (reporte TEF real, `reconciledAt` e `RECONCILED` no recebimento do `billing`, `card_transaction` intacta); (3) `StatementEquivalenceTest` e `ReconciliationSourceEquivalenceTest`; (4) `ReconciliationMidnightTest` (23:58 × 00:01 em `America/Sao_Paulo`, sem falso positivo nem `MATCHED` duplicado); (5) `ReconciliationResolutionTest` e `ReconciliationReviewFixesTest` (motivo obrigatório e aparado, trilha `payments.reconciliation.resolve`, intenção, venda e pagamento iguais antes e depois, `409` na corrida); (6) gate pós-correção e breaking check.
- **Dívida** (abertos):
  - `src/test/kotlin/com/zeny/hotel/architecture/CardNumberGuardArchitectureTest.kt`: a guarda de PAN só cobre `@RequestBody`; estendê-la aos `@RequestParam` `String` do `payments` exige `@NoCardNumber` no `format` de `ReconciliationController.runFromStatement` (o testador a escreveu e reverteu por isso). O `acquirer` fica como exceção explícita (recusado pelo serviço com `400 VALIDATION_FAILED`).
  - O prazo total da leitura pela porta é conferido ao fim de cada página: uma página lenta passa do prazo por até um `read-timeout` (20 s).
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H22 (divisão):** E05 com o núcleo; E29 com a resolução das intenções seguras e das divergências herdadas.
  - **D11:** "pagamento registrado" é a intenção `SUCCEEDED` do `payments`, não o `billing.payment` (a §3.1 proíbe `payments → billing`); o evento abandonado no outbox ou recusado pelo `billing` sai `MATCHED`.
  - **Regra do par:** o par pertence à janela estrita do instante do nosso lado (no Smart POS, o `reported_at`); a confirmação Smart POS atrasada perto da meia-noite pode apontar nos dois dias.
  - **Referências de cartão:** id Smart POS com 13+ dígitos aceito (como `card_transaction.provider_payment_id`); só o NSU do TEF limitado a 12 dígitos.
  - **Alerta:** `notifications.integration-failure` também para divergência (um tipo próprio exigiria mexer no catálogo do `notifications`).
  - **Sem `Idempotency-Key`** nas execuções (só leem e gravam resultado interno) e `404 RECONCILIATION_NOT_FOUND` acrescentado.
- Notas para a próxima etapa:
  - **E29:** a resolução da E05 é só ciência com motivo e não encerra intenção segura; tratar a intenção `SUCCEEDED` sem pagamento no `billing` (evento abandonado ou recusado, D11); ligar as divergências gravadas desde a E02 ao item da conciliação pelo `provider_our_reference` (txid ou `external_reference`).
  - **E09/E10:** conferir o formato real de `GET /pix` e da pesquisa de pagamentos do adquirente (o falso fixou o protocolo em `docs/payments/provider-port-matrix.md`) e os formatos de extrato.
  - Maior migração da branch: `payments/V2026_12_03_1000__create_reconciliations.sql`.
  - Captura do brain: `00 Inbox/2026-12-03 - ZenyHotelManager - atualização m7-pagamentos-fiscal E05 - 767badc0.md`.

---

## E29 — Resolução das intenções seguras de venda — #concluida

**Objetivo:** dar caminho, a partir da conciliação da E05, à intenção de venda que ficou **segura** (`PENDING`, fora da verificação automática e sem vencer): confirmá-la com a prova da conciliação ou encerrá-la com a prova de que a transação do provedor não a paga, com aprovação de superior, motivo e trilha, sem alterar o registro original (RN-03), e liberar o que ela segura na conta.

**Por que agora:** nasceu da divisão da E05 (H22) e da E29 (H23). Sem ela, uma intenção segura fica `PENDING` para sempre, segura o pedido de recebimento, o acerto e o encerramento da conta (R9 da E04, E27) e, no Pix, prende o dinheiro que entrou sem registro.

**Dependências:** E05.

**Escopo:**

- Intenções seguras de venda `PENDING`: Pix com `AMOUNT_MISMATCH` ou `DUPLICATE_END_TO_END_ID` (E02) e Smart POS com `MISMATCH`, `UNKNOWN_STATE` ou `ORDER_NOT_RECORDED` (E18, E22, E24).
- Listagem das intenções seguras com o motivo; confirmação pela prova da conciliação (o item da execução que mostra a transação do provedor com a nossa referência e o valor da intenção); encerramento pela prova de que a execução, cobrindo a validade da intenção, não traz transação que a pague; no Smart POS, a order pendente cancelada no terminal pela operação da E24.
- Efeito na conta: a confirmação registra o recebimento pelo `PaymentSucceeded` (turno da H4 ou "a alocar"); o encerramento tira a intenção do estado que segura o pedido de recebimento, o acerto e o encerramento.

**Fora de escopo:** pré-autorizações seguras e a intenção `SUCCEEDED` sem pagamento no `billing` (E30); intenções seguras depois de finais (`SUCCEEDED`, `EXPIRED` ou `FAILED` com `held`) e as divergências gravadas (E31); pedidos parados (E32); corridas, `hold` condicionado e N+1 (E33); o núcleo da conciliação (E05); adaptadores reais (E09, E10).

**Critérios de aceite:**

- [x] Cada intenção segura de venda (os dois motivos do Pix e os três do Smart POS) tem um caminho de resolução (confirmar com a prova da conciliação ou encerrar), com aprovação de superior, motivo e trilha, sem alterar a intenção além da transição de estado nem os registros de divergência (testes).
- [x] A confirmação sem prova que case pela referência e pelo valor, ou com a transação que já paga outra intenção, é recusada sem gravar nada; o encerramento com uma transação que pagaria a intenção é recusado (testes).
- [x] Resolvida, a intenção deixa de segurar o pedido de recebimento, o acerto e o encerramento da conta; confirmada, o recebimento entra na conta pelo `PaymentSucceeded` (testes).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia as notas "E05" dos handoffs da E02, E15, E18, E22 e E24 e o handoff da E05 (D5, D6, D9 e D11 em ARCHITECTURE §12.2 "Conciliação (M7 E05)").
- Da E05 (M4 da revisão final): a resolução da E05 é só ciência e não encerra intenção segura.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Confirmar uma intenção segura às cegas registra dinheiro que não entrou: a resolução só confirma com a prova da conciliação (transação do provedor casada pela referência e pelo valor) e encerra só com a prova de que nenhuma transação a paga, como a §12.

**Evidências e handoff:**

- **Ajuste na conferência (H23):** a E29 foi dividida; ficaram aqui as intenções seguras de venda `PENDING`, e o resto do escopo original foi para as etapas novas E30 a E33.
- **Estado em 2026-12-03:** `#concluida` no décimo sétimo lote do M7 (cadeia automática, sessão não interativa, uma etapa), com dívida (abaixo).
- Plano: `docs/superpowers/plans/2026-12-03-m7-pagamentos-fiscal-e29.md`, 3 fatias, nenhuma crítica; `Riscos:` autorização, migração, concorrência e entrada externa. Revisão de arquitetura (`revisor-arquitetura`, opus, rodada 0): **bloqueado** por 2 Críticos (C1: o encerramento Smart POS sem consulta nova não provava que o cliente não pagou; C2: a prova aceitava execução de extrato CSV enviado pelo operador) e 5 Importantes, todos aplicados no plano sem re-revisão (**corrigido sem re-revisão**): consulta nova ao adquirente no encerramento Smart POS (toda order final sem pagamento aprovado), só execução `PROVIDER` como prova, predicado único `paysIntent` (encerramento = complemento exato da confirmação), `held` mantido no encerramento com dinheiro sem dono, `400 …_UNKNOWN_…` para referência inexistente no corpo, `operationsByReference` no `ORDER_NOT_RECORDED`, ARCHITECTURE na Task 2.
- Commits (`473daee..9603b1e` e o commit de fechamento):
  - roadmap e plano: `c414927` (H23), `5e69f57`, `253c78a`;
  - Task 1 (migração `payments/V2026_12_03_1200__create_held_intent_resolutions.sql`, *append-only*; permissão sensível `payments.heldIntents.resolve`; `GET /api/v1/payments/held-intents`; `POST …/{intentId}/closure`; encerramento Pix; `held` derivado da resolução): `0547f75`;
  - Task 2 (`POST …/{intentId}/confirmation` do Pix pela prova da conciliação, `PaymentSucceeded`, ARCHITECTURE §12.2 "Intenção segura de venda (M7 E29)"): `a341b68`;
  - Task 3 (Smart POS: confirmação e encerramento com a consulta nova ao adquirente, `HeldIntentActions` fora de transação, venda gravada pelos dados da consulta): `91aa791`;
  - fim da etapa: `467531d` (correção do gate: `@Audited`, expectativa do modelo Gerente, migração da E05 conferida até a própria versão), `5d6c64e` (testador), `26bd1b1` (correção da revisão final), `9603b1e` (testador, montagem da prova com o e2e observado).
- Revisão final (`473daee..467531d`, `revisor-seguranca`, opus): **aprovado com ressalvas**, 0 Crítico, 2 Importantes, 8 Menores. I1 (o encerramento Pix `AMOUNT_MISMATCH` aceitava uma listagem do PSP sem a transação que a divergência registrou) e I2 (o fim da janela da prova sem teste) corrigidos em `26bd1b1`, conferidos pelo orquestrador no diff (sem Crítico, sem re-revisão); M1 (só `DuplicateKeyException` e o índice do e2e viram `409`), M2 (`held` em todo `FAILED` com divergência, contrato e D3), M3 (instante Smart POS = `approvedAt`), M5 (testes), M6 (`transactionKind`), M7 (guarda de transação em `recordHeldApproval`) corrigidos; M4 como custo aceito; M8 neste handoff.
- Testador de etapa (opus, effort high): 15 testes novos (`HeldIntentAttackTest`, `HeldIntentSmartPosAttackTest`), nenhum defeito de produção; três testes dele ajustados à prova do I1 em `9603b1e`, sem mudar asserções. Não atacou: webhook Pix real durante a resolução, corrida no índice de `card_transaction`, a mesma `Idempotency-Key` com corpo diferente, a `api` anterior subindo com a migração.
- Verificação mecânica (`check_test_integrity.py`): `--base 473daee` até `9603b1e`: exit 0, "nenhum apontamento"; por fatia, na correção do gate e na rodada de correção: exit 0. O commit da Task 2 foi refeito por `--amend` só para o trailer `Soul:` (árvore idêntica).
- Scanner: `osv-scanner scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → 430 + 74 pacotes, "No issues found"; a etapa não muda dependências.
- Gate: construção em `91aa791` vermelho (6491 testes, 3 falhas: `LayerArchitectureTest`, `AuthorizationTest`, `ReconciliationMigrationTest`), corrigido; `467531d` verde (6491, 0 falhas); **pós-correção em `9603b1e`: `./gradlew build` BUILD SUCCESSFUL in 29m 38s, 6511 testes, 0 falhas; `check-api-breaking.sh main`: "Nenhuma mudança incompatível (nível ERR) em /api/v1"**. Migração acima da maior da `main` (`payments/V2026_12_03_1000`); a `main` não andou desde `473daee`; o commit de fechamento só acrescenta docs.
- Critérios verificados: (1) `HeldIntentPixClosureTest`, `HeldIntentPixConfirmationTest`, `HeldIntentSmartPosTest` (os cinco motivos), `HeldIntentResolutionAuthorizationTest` (aprovação de Gerente, `403 APPROVAL_REQUIRED`, token não consumido na recusa), `HeldIntentResolutionMigrationTest` (*append-only*), divergências intactas antes e depois; (2) `refusesConfirmationWithoutProof`, `refusesClosureWithoutProof`, `HeldIntentAttackTest` e `HeldIntentSmartPosAttackTest` (outra intenção, outro provedor, extrato, R$ 0,01, e2e de outra intenção, order que não casa, PAN na resposta, janela nas duas pontas); (3) `HeldPixReceiptClosureTest`, `HeldPixReceiptConfirmationTest`, `HeldSmartPosReceiptTest` (acerto liberado, recebimento no turno da H4 ou "a alocar"); (4) gate pós-correção e breaking check.
- **Dívida** (abertos):
  - Custo aceito (M4): quem só tem `payments.reconciliation.manage` e manda um `X-Approval-Token` inválido dispara uma consulta ao adquirente antes do `403` (o `shared` não valida token sem consumi-lo).
  - A intenção `ORDER_NOT_RECORDED` confirmada fica sem `orderId` e sem estorno integrado (`PaymentRefundOrders.kt:255`); sobra o reembolso manual.
  - A `MISMATCH` Smart POS com pagamento aprovado de outro valor não se resolve aqui (o encerramento exige toda order final sem pagamento aprovado): fica para a E31.
- Decisões para o usuário (tomadas pela opção recomendada e revisáveis):
  - **H23 (divisão):** E29 com as intenções seguras de venda `PENDING`; E30 a E33 com o resto.
  - **Pix `AMOUNT_MISMATCH` encerrado:** a intenção vira `FAILED` (`HELD_INTENT_CLOSED`) e o dinheiro que chegou com outro valor fica como item da conciliação (ligado em `reconciliation_item_id`, `held = true` como aviso), até a devolução por fora e a ciência da E05; não há devolução integrada sem a intenção `SUCCEEDED`. Alternativa: devolução integrada pelo e2e (escopo novo, E31).
  - **Prova só pela porta:** o extrato CSV não prova dinheiro na E29; um provedor sem `TransactionSource` não resolve intenção segura até a E09/E10.
  - **Encerramento Pix exige a transação do e2e observado (I1):** uma execução do PSP que não lista essa transação não encerra.
  - **Permissão nova em produção:** `payments.heldIntents.resolve` (sensível) é sugerida ao modelo Gerente; se o administrador já editou o modelo, precisa concedê-la à mão (§8.2).
- Notas para a próxima etapa:
  - **E30:** reusar o mecanismo (`HeldIntentResolutions`, `held_intent_resolution`, `paysIntent`, `HeldIntentActions` para a consulta fora de transação) nas pré-autorizações seguras.
  - **E31:** a lista "`FAILED` com `held`" deve excluir as intenções com resolução (o `FAILED` encerrado com dinheiro sem dono continua `held = true` de propósito); a `MISMATCH` Smart POS com pagamento aprovado de outro valor.
  - Maior migração da branch: `payments/V2026_12_03_1200__create_held_intent_resolutions.sql`.

---

## E30 — Pré-autorizações seguras — #concluida

**Objetivo:** resolver, a partir da conciliação, a pré-autorização que ficou segura, com motivo, trilha e sem alterar o registro original (RN-03). A intenção `SUCCEEDED` cujo pagamento não chegou à conta foi para a E34 (H24).

**Por que agora:** nasceu da divisão da E29 (H23). A pré-autorização Smart POS segura bloqueia o encerramento da conta (R9 da E04) e o acerto (E27), e a vencida que segura valor aparece todo dia no fechamento (`CARD_AUTHORIZATION_EXPIRED_HOLDING`, E28).

**Dependências:** E29.

**Escopo:**

- Pré-autorizações seguras (`MISMATCH`, `UNKNOWN_STATE`, E23 e E26), inclusive com captura ou liberação pendente, e a Smart POS vencida que segura valor (E28): confirmar, capturar ou liberar com a prova da conciliação, ou encerrar com a prova de que nada ficou retido.

**Fora de escopo:** as intenções seguras de venda (E29); divergências gravadas (E31); pedidos parados (E32); a intenção `SUCCEEDED` sem pagamento no `billing` (E34, H24).

**Critérios de aceite:**

- [ ] Cada pré-autorização segura tem caminho de resolução com a prova da conciliação, com aprovação de superior, motivo e trilha, e deixa de segurar o acerto, o encerramento e o fechamento (testes).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia as notas "E05" dos handoffs da E19, E23, E26, E04, E27 e E28 e o da E29 (o mecanismo de resolução que ela criou).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Liberar às cegas uma pré-autorização que o provedor capturou perde a cobrança; capturar às cegas cobra o hóspede: só com a prova da conciliação ou da consulta, como a §12.

**Evidências e handoff:**

- **Ajuste na conferência (H24):** a E30 foi dividida; a intenção `SUCCEEDED` sem pagamento na conta foi para a E34. A "Smart POS vencida que segura valor" já tem caminho pela liberação da E26 (D6 aceita a `AUTHORIZED` vencida); o que trava nela é a liberação segura (`UNKNOWN_STATE`/`MISMATCH`), que entra aqui como qualquer pré-autorização segura.
- Plano (sessão `/dev:etapa`, 3 fatias, o mecanismo da E29 aplicado à `payments.terminal_authorization`):
  - **Modelo.** Segura = `terminal_authorization.held_reason` não nulo. A resolução grava uma linha *append-only* em `payments.held_card_authorization_resolution` (migração aditiva `payments/V2026_12_03_1300__…`, acima da maior da `main`; várias por pré-autorização, porque ela pode voltar a `AUTHORIZED` e ser segura de novo) e **limpa** o `held_reason` (`UPDATE … SET NULL WHERE held_reason = :visto`; a coluna não é fixa por gatilho; a `api` anterior lê "não segura"). Diferente da E29 (derivado), porque a `held_reason` só é gravada quando nula: derivada, a pré-autorização resolvida nunca mais seguraria.
  - **API** (`HeldCardAuthorizationsController`, permissões da E29: `payments.reconciliation.manage` + sensível `payments.heldIntents.resolve` ou `X-Approval-Token`, sem permissão nova): `GET /api/v1/payments/held-card-authorizations`; `POST …/{authorizationId}/confirmation` `{reconciliationRunId, reconciliationItemId?, reason}`; `POST …/{authorizationId}/closure` `{reconciliationRunId, reason}`; `Idempotency-Key`. Ações `payments.held-card-authorization.confirm`/`.close`; entrada da trilha `payments.held-card-authorization-resolution`.
  - **Prova.** Execução `PROVIDER` do provedor da pré-autorização (o do pedido de início), `windowStart <= createdAt` e `reportExpiresAt + margem < windowEnd`; nenhum item `CARD` da execução com a nossa referência (`external_reference` do início) ou com o id do pagamento da pré-autorização, salvo o item da captura na confirmação. Mais a **consulta nova** à order fora de transação (`HeldCardAuthorizationActions`, como `HeldIntentActions`): order gravada por `operation`, `ORDER_NOT_RECORDED` por `operationsByReference`; a order tem de casar (referência, terminal, valor, captura manual, id gravado).
  - **Encerrar** (nada ficou retido): toda order achada `CANCELED`/`DECLINED` sem pagamento, ou nenhuma achada. `PENDING` → `DECLINED` (ou `EXPIRED` sem order); `AUTHORIZED` → `RELEASED` (a intenção de captura pendente falha, `HELD_CARD_AUTHORIZATION_RESOLVED`, `PaymentFailed`); `EXPIRED` não muda (só deixa de ser segura).
  - **Confirmar**: order `AUTHORIZED` que casa e sem item de captura → `PENDING` aprovada (`authorizeByProvider`), ou `AUTHORIZED` que segue aprovada (a captura pendente falha, para uma nova); com liberação já pedida ou vencida, `422 HELD_INTENT_ORDER_NOT_FINAL` (cancelar no terminal). Order `APPROVED` com o pagamento da pré-autorização, captura pendente do mesmo valor e item que a prova (`CARD`, id do pagamento, valor, nossa referência) → `CardPayments.recordHeldCapture` na transação (transação `CAPTURE`, `PaymentSucceeded`, `CAPTURED` com a sobra liberada). Qualquer outra → `422 HELD_INTENT_PROOF_MISMATCH`.
  - **Travas:** intenção de captura (se houver) → pré-autorização `FOR UPDATE`, relida; `409 CONCURRENT_UPDATE` em `40P01`/`55P03`. Recusas de regra antes do consumo do token (D7 da E29). Erros novos: `CARD_AUTHORIZATION_NOT_HELD` (422), `CARD_AUTHORIZATION_NOT_FOUND` (404) se não existir.
- Fatias e testes:
  1. Migração, store, lista, encerramento nos três estados, limpeza da marca, controller (GET e closure): `HeldCardAuthorizationClosureTest`, `HeldCardAuthorizationMigrationTest` (*append-only*), autorização (`403`, `APPROVAL_REQUIRED`, token não consumido na recusa), `AuthorizationTest`/`LayerArchitectureTest` verdes.
  2. Confirmação (aprovada e captura): `HeldCardAuthorizationConfirmationTest`; efeito na conta: `HeldCardAuthorizationBillingTest` (encerramento da conta e acerto liberados; captura vira recebimento no turno da H4; a caução vencida liberada sai da etapa 600).
  3. Contrato (`updateOpenApi`), ARCHITECTURE §12.2 "Pré-autorização segura (M7 E30)", `docs/modules/payments.md`.
- Riscos: autorização (sensível com aprovação), migração (aditiva, `REVOKE`), concorrência (travas na ordem do módulo), entrada externa (resposta do adquirente com cara de PAN = `422` sem eco).
- Commits: `9e1a110` (plano, H24), `ad3b3e9` (encerramento), `bef3b06` (confirmação e efeito na conta), `ad07b6a` (contrato e docs), `751aea7` (correção da revisão).
- Gate: `./gradlew build` passa dos 10 min da ferramenta, então rodou em partes no `ad07b6a`: `build -x test` verde (lint, detekt, `checkOpenApi`, `koverVerify` sem regra) e os testes em 6 lotes por pacote, 6531 testes, 0 falhas (6511 da E29 + 20 novos); `check-api-breaking.sh main` sem ERR; `checa_testes.py` limpo. Depois da correção (só teste e doc): `build -x test` e o lote `payments` verdes de novo.
- Revisão final (`dev:revisor`): aprovado com notas, sem Crítico. Importante (riscos do plano sem teste) corrigido: 502 sem gravar, 422 sem eco do PAN, 403 antes da consulta e token preservado na recusa. O "token gasto se `requireOrApproval` vier antes do `shownBy`" não procede: o consumo desfaz com a transação (`Authorization.requireOrApproval`). Menores registrados como custos (e)–(g) da §12.2 e a linha do D1 corrigida.
- Critérios verificados: (1) `HeldCardAuthorizationClosureTest` (três estados, sem prova, 404/422/400, aprovação), `HeldCardAuthorizationConfirmationTest` (aprovada, captura falha e nova aceita, captura provada uma vez, recusas, 502, PAN, token), `HeldCardAuthorizationMigrationTest`, `HeldCardAuthorizationFolioTest` (encerramento da conta e acerto liberados, recebimento no turno da H4, saída da etapa 600); (2) gate acima.
- Dívida: pedido `CAPTURE_TERMINAL_AUTHORIZATION` marcado fica ambíguo depois da resolução até a dispensa (E32); corrida entre fases sem teste de concorrência próprio (E33).
- Decisões para o usuário: H24 (E30 dividida, E34 nova); marca `held_reason` limpa pela resolução (não derivada); `ORDER_NOT_RECORDED` só se encerra; nenhuma permissão nova (as da E29).
- Notas para a próxima etapa: E34 e E31 reaproveitam `HeldCardAuthorizationActions`/`ConsultedOrders`; a prova filtra só pela nossa referência (D3 da §12.2).

---

## E31 — Divergências gravadas ligadas à conciliação — #concluida

**Objetivo:** ligar cada divergência já gravada desde a E01 ao item da conciliação da E05 que a cobre e dar a ela uma resolução com motivo e trilha, sem alterar o registro original (RN-03).

**Por que agora:** nasceu da divisão da E29 (H23) e da E31 (H27). Hoje essas divergências ficam em tabelas próprias, sem tela e sem resolução.

**Dependências:** E29.

**Escopo:**

- `payments.confirmation_discrepancy` (todos os tipos: `AMOUNT_MISMATCH`, `PAID_AFTER_EXPIRY`, `PAID_AFTER_FAILURE`, `DIFFERENT_END_TO_END_ID`, `DUPLICATE_END_TO_END_ID`, `REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`, `CARD_APPROVED_AFTER_FINAL`), `payments.card_authorization_report` e `payments.tef_refund_report` com `outcome = DISCREPANCY`.
- Ligação ao item da conciliação pela intenção, pela venda de cartão, pelo `endToEndId` observado, pela nossa referência (`provider_our_reference`: txid, `external_reference` ou `terminal_ref`) ou pelo NSU; listagem com a ligação e a resolução; resolução como ciência com motivo, só com a ligação, numa tabela *append-only* nova.

**Fora de escopo:** intenções seguras `PENDING` (E29); pré-autorizações seguras (E30); pedidos parados (E32); as situações que ainda não gravam divergência (E39); intenções seguras depois de finais e o caminho do dinheiro delas (E40).

**Critérios de aceite:**

- [x] Cada divergência gravada listada no escopo aparece ligada à conciliação e tem resolução com motivo e trilha, sem alterar o registro original (testes).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia as notas "E05" dos handoffs da E01, E02, E15, E03, E19, E24, E25, E23 e E26, o handoff da E05 e o da E29.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Uma resolução que apague ou edite a divergência perde a prova: resolução só como linha nova (*append-only*).

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-03):
  - **Fatia 1 — leitura e ligação (`payments`):** `application/RecordedDiscrepancies.kt` (fonte `CONFIRMATION`/`CARD_AUTHORIZATION_REPORT`/`TEF_REFUND_REPORT`, visão, porta `RecordedDiscrepancyStore`, serviço com `payments.reconciliation.manage`), `infrastructure/RecordedDiscrepancyPersistence.kt` (união das três tabelas por SQL, cursor pelo id UUIDv7, filtro `resolved`, item ligado mais recente por `LATERAL`: intenção, venda de cartão, `endToEndId` observado, nossa referência da intenção ou do terminal, NSU ou id do pagamento do cartão), migração `payments/V2026_12_03_1400__create_recorded_discrepancy_resolutions.sql` (tabela *append-only* `recorded_discrepancy_resolution`, uma por fonte + id, `REVOKE`, índices de ligação no `reconciliation_item`), `PaymentsPersistence` (lista *append-only*).
  - **Fatia 2 — resolução e contrato:** `POST /api/v1/payments/recorded-discrepancies/{source}/{id}/resolution` (ciência com motivo 3..500 sem PAN, item ligado gravado pelo servidor; sem ligação: `422 RECORDED_DISCREPANCY_NOT_RECONCILED`; inexistente: `404 RECORDED_DISCREPANCY_NOT_FOUND`; já resolvida ou corrida: `409 RECORDED_DISCREPANCY_ALREADY_RESOLVED`), trilha `payments.recorded-discrepancy.resolve` com o motivo, `GET /api/v1/payments/recorded-discrepancies`, `api/openapi.yaml`, `docs/modules/payments.md` e ARCHITECTURE §12.2.
  - **Testes:** `RecordedDiscrepancyTest` (cada fonte listada com o item ligado e resolvida; registro original igual antes e depois; trilha; `422`/`404`/`409`/`400`; corrida), `RecordedDiscrepancyMigrationTest` (*append-only*, `REVOKE`).
  - **Riscos:** migração (só aditiva, acima da maior da `main`), concorrência (índice único), PAN no motivo, consulta por linha (a ligação sai na mesma consulta).
- **Estado em 2026-12-03:** `#concluida` (sessão `/dev:etapa` não interativa, uma etapa); a E31 original foi dividida (H27: E39 e E40 novas).
- Commits: `08369e8` (plano e H27), `db3ce56` (migração `payments/V2026_12_03_1400`, `RecordedDiscrepancies`, persistência, controller, contrato, docs), `06074b4` (campo `cardAuthorizationId` na lista do teste de PAN), `17cb588` e `903925a` (correções da revisão).
- Revisão final (`dev:revisor`): aprovado com notas, 0 Crítico, 1 Importante (testes não isolavam os ramos da ligação nem cobriam cartão, devolução e Smart POS) e 1 Menor (preferir a chave da observação à intenção), ambos corrigidos com teste e mutação conferida; sem re-revisão (sem Crítico).
- Critérios verificados: (1) `RecordedDiscrepancyTest` (7 testes: as três fontes listadas, ligadas e resolvidas com o registro original igual e a trilha `payments.recorded-discrepancy.resolve`; um ramo da ligação por teste: `endToEndId`, nossa referência, intenção da devolução, venda de cartão, id do pagamento e `terminal_ref`, e a preferência pela chave da observação; `422`/`404`/`409`/`400`/`403`, corrida e *append-only*); (2) gate `./gradlew build` no `903925a`: BUILD SUCCESSFUL in 41m 43s, 6541 testes, 0 falhas; `check-api-breaking.sh main` sem `ERR`; `checa_testes.py`: limpo. O primeiro gate (`06074b4` antes da correção) achou só o `PaymentsApiTest` (campo `card*` novo).
- Dívida: nenhuma aberta da revisão. Custos aceitos em ARCHITECTURE §12.2 "Divergências gravadas (M7 E31)": ligação por NSU sem adquirente, lista calcula a ligação antes de paginar, ligação pela intenção é ciência e não prova.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis): **H27** (divisão em E31, E39 e E40); **resolução só com item ligado** (`422 RECORDED_DISCREPANCY_NOT_RECONCILED`; alternativa: resolver sem conciliação); **item de qualquer execução, também extrato** (é ciência; a prova de dinheiro segue só `PROVIDER`); **permissão `payments.reconciliation.manage`, sem aprovação nem `Idempotency-Key`** (como a E05, porque não move estado nem dinheiro).
- Notas para a próxima etapa: **E39** grava as divergências que faltam e elas já aparecem na lista da E31 se usarem `confirmation_discrepancy` (tipo novo: lista do `@Schema` de `kind` e `CHECK`); **E40** move dinheiro: prova `PROVIDER` e aprovação, como a E29. Maior migração da branch: `payments/V2026_12_03_1400__create_recorded_discrepancy_resolutions.sql`. Fluxo da sessão: a worktree da branch estava com o índice da E29 (sem trabalho próprio) e foi sincronizada com `reset --hard` antes de começar.

## E32 — Pedidos parados e reembolso manual com prova da recusa — #concluida

**Objetivo:** dar saída aos pedidos do `billing` que ficam parados porque o pedido ao provedor falhou ou a intenção venceu, e abrir o reembolso manual quando o provedor recusa a devolução.

**Por que agora:** nasceu da divisão da E29 (H23). Hoje o reembolso parado segura o valor (custo (a) da E17), e a devolução feita por outro meio depois da recusa do provedor não se registra na conta (E24, E25).

**Dependências:** E29.

**Escopo:**

- `AWAITING_REFUND` com o pedido ao provedor `FAILED`/`DISMISSED` (E17).
- `AWAITING_PAYMENT` de cartão com a intenção vencida (E03).
- O estorno recusado pelo provedor sem caminho manual (E24, E25): reembolso manual com a prova da recusa.

**Fora de escopo:** intenções e pré-autorizações seguras (E29, E30); divergências gravadas (E31).

**Critérios de aceite:**

- [x] Os pedidos parados listados no escopo têm caminho de saída, com motivo e trilha (testes).
- [x] O reembolso manual com a prova da recusa do provedor é aceito com aprovação e recusado sem ela (testes).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia as notas "E05" dos handoffs da E03, E17, E24 e E25 e a regra da H14 c.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Reembolso manual com devolução ainda possível pelo provedor devolve duas vezes: só com a prova da recusa definitiva e sem pedido integrado em andamento (H14 c).

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-03; conferido no código):
  - **Achado:** as saídas dos dois pedidos parados já existem no `payments` e não precisam de estado novo. `AWAITING_REFUND` com o pedido `FAILED`: `dismiss` em `/payment-provider-requests` (`payments.integration.manage`, trilha) e o job `payments-refund-checks` recusa a devolução com `REQUEST_DISMISSED` (sem a marca, ou com o `404` no ambiente da marca), o `PaymentRefundFailed` leva o pedido a `FAILED` com o código (o motivo) e libera o reembolsável e o acerto. `AWAITING_PAYMENT` de cartão: a intenção vence pelo job do TEF ou pela prova do Smart POS (trilha do `payments`), o pedido mostra `chargeStatus = EXPIRED` e deixa de segurar o acerto; o aprovado tardio é da E39/E40. O que falta é o fim da corrente: o reembolso manual depois da recusa.
  - **Fatia 1 (`payments`):** `PaymentsApi.refundRefusalProven(refundId)`: devolução `FAILED` com recusa definitiva (`PROVIDER_NOT_DONE`, `TEF_REFUND_DECLINED`, `REQUEST_DISMISSED`; não `TEF_REFUND_EXPIRED` nem `REQUEST_NOT_SENT`) e sem divergência `REFUNDED_AFTER_FAILURE`. Teste: `RefundRefusalProofTest` (cada código, a divergência, a devolução pedida ou confirmada).
  - **Fatia 2 (`billing`):** `refundRequestId` opcional (aditivo) no corpo de `POST …/payments/{id}/refund`; na H14 c, o recebimento integrado com `SUPPORTED` passa com a prova: pedido desta conta e deste recebimento (senão `400 UNKNOWN_REFUND_REQUEST`), `FAILED` com a recusa provada pelo `payments` e valor até o do pedido recusado (senão `422 REFUND_REFUSAL_NOT_PROVEN`); pedido em andamento continua `422 REFUND_REQUIRES_PROVIDER`; aprovação e limite como hoje. Teste: `ManualRefundAfterRefusalTest` (com aprovação 201, sem ela `403 APPROVAL_REQUIRED`, sem prova 422, prova de outro recebimento 400, vencida ou acima 422, a corrente parada `FAILED` → `dismiss` → job → `FAILED REQUEST_DISMISSED` → manual 201).
  - **Fatia 3 (testes das saídas e docs):** `StuckRequestsExitTest`: o `AWAITING_REFUND` dispensado sai `FAILED` e o acerto deixa de ser segurado; o cartão TEF vencido mostra `EXPIRED` e não segura o acerto. `docs/modules/billing.md`, ARCHITECTURE §12.2 e `api/openapi.yaml`.
  - **Riscos:** devolução em dobro (só recusa definitiva, sem pedido em andamento, a divergência `REFUNDED_AFTER_FAILURE` desfaz a prova); contrato só aditivo; nenhuma migração.
- Commits: `e99c49f` (plano), `82491a5` (`PaymentsApi.refundRefusalProven`), `32d4e58` (`refundRequestId` no `/refund` manual, testes das saídas, docs e contrato), `1c02e05` (correção da revisão: a prova cobre só o valor recusado, somando os manuais).
- Revisão final (`dev:revisor`, uma rodada): **aprovado com notas**, 0 Crítico, 1 Importante (a prova sem uso único deixava a soma dos manuais passar do valor recusado) corrigido com teste em `1c02e05`; Menores corrigidos (pedido `RECORDED` como prova testado, relógio do teste, descrição do `refundRequestId` alinhada: conferida sempre que enviada); o "vencida" no `billing` só é provado no `payments` (`RefundRefusalProofTest`), registrado.
- Critérios verificados: (1) `ManualRefundAfterRefusalTest` (o `AWAITING_REFUND` com o pedido ao provedor `FAILED` por `422` sai pelo `dismiss` e pela verificação: `FAILED REQUEST_DISMISSED`, trilha `payments.request.dismiss`, acerto solto) e `StuckCardReceiptExitTest` (cartão TEF vencido: `EXPIRED`, trilha `payments.payment-intent.expire`, acerto solto, pedido novo aceito); (2) `ManualRefundAfterRefusalTest` (com aprovação `201`, sem ela `403 APPROVAL_REQUIRED`; sem prova `422 REFUND_REQUIRES_PROVIDER`; prova alheia `400 UNKNOWN_REFUND_REQUEST`; acima, devolvida depois ou `RECORDED`: `422 REFUND_REFUSAL_NOT_PROVEN`), `RefundRefusalProofTest`, `IntegratedManualRefundTest` sem edição; (3) gate `./gradlew build` em `1c02e05`: BUILD SUCCESSFUL in 54m 34s, 6554 testes, 0 falhas; `check-api-breaking.sh main`: sem `ERR`; `checa_testes.py --base 6a18cbc`: limpo. Sem migração.
- Dívida: o `dismiss` não recebe motivo do operador (o motivo é o código `REQUEST_DISMISSED`); o pedido `AWAITING_PAYMENT` vencido não muda de situação (lido por `chargeStatus`, para não gravar enum novo); a dívida da E30 (pedido `CAPTURE_TERMINAL_AUTHORIZATION` marcado depois da resolução) e a devolução confirmada sem linha de reembolso (citada na E34) não foram tratadas aqui.
- Decisões para o usuário (opção recomendada, revisáveis): **prova explícita** (`refundRequestId` opcional no corpo, aditivo) em vez de procurar sozinho um pedido recusado; **recusas que provam**: `PROVIDER_NOT_DONE`, `TEF_REFUND_DECLINED`, `REQUEST_DISMISSED` (não `TEF_REFUND_EXPIRED` nem `REQUEST_NOT_SENT`); **pedidos parados sem estado novo** no `billing` (as saídas do `payments` bastam; estado `CLOSED` seria enum novo gravado).
- Notas para a próxima etapa: E33 segue `#pendente`; ARCHITECTURE §12.2 "Pedidos parados e reembolso manual com a prova da recusa (M7 E32)" descreve a regra; maior migração da branch continua `payments/V2026_12_03_1400`.

---

## E33 — Corridas, trava do `hold` e consultas por linha — #concluida

**Objetivo:** fechar as corridas e os custos de desempenho que os handoffs da E03 à E25 deixaram para a conciliação.

**Por que agora:** nasceu da divisão da E29 (H23). São custos aceitos registrados na ARCHITECTURE §12.2, sem dono depois da E05.

**Dependências:** E29.

**Escopo:**

- Corrida do par terminal+NSU entre `card_transaction`, `card_authorization_report` e `tef_refund_report` (E19, E25).
- `UPDATE` do `hold` condicionado ao pedido esgotado (`TerminalOperationPersistence.hold`, E22).
- N+1 das listas de pagamentos e de pedidos (E03, E15, E17, E22).
- `PixChargeView.held` sem valor padrão (E15).

**Fora de escopo:** as resoluções (E29 a E32).

**Critérios de aceite:**

- [x] O mesmo par terminal+NSU não é gravado em duas tabelas por pedidos concorrentes (teste de concorrência).
- [x] O `hold` só segura a intenção cujo pedido está esgotado no momento da escrita (teste).
- [x] As listas citadas no escopo não fazem uma consulta por linha (teste com contagem de consultas).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia as notas "E05" dos handoffs da E03, E15, E17, E19, E22 e E25.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Uma trava nova entre três tabelas pode causar *deadlock*: ordem de trava única, e `40P01` vira `409 CONCURRENT_UPDATE` (M6 E21).

**Evidências e handoff:**

- Plano (sessão `/dev:etapa` não interativa, 3 fatias, commits por fatia):
  1. **Par terminal+NSU.** Trava consultiva da transação `pg_advisory_xact_lock(hashtext('payments.card-pair'), hashtext(terminal || ':' || nsu))`, método novo `CardTransactionStore.lockPair` (`infrastructure/CardTransactionPersistence.kt`), tomada **antes de qualquer outra trava** nos quatro reportes TEF com NSU (`CardPayments.report`, `CardAuthorizations.report`/`release`, `TefRefundReports.report`): par → intenção → pré-autorização/devolução; folha nova sem ciclo (só reportes a tomam, e sempre primeiro). Teste `CardPairRaceTest`: a venda aberta e não confirmada numa transação do teste, a pré-autorização (e o estorno TEF) do mesmo par em outra thread espera (`pg_blocking_pids`) e, depois do commit, dá `409 CARD_REPORT_CONFLICT` sem gravar; sem a trava, gravaria. Docs: `payments.md` (par e ordem das travas), ARCHITECTURE §12.2 (o custo aceito sai).
  2. **`hold` condicionado e `held` sem padrão.** `TerminalOperationStore.holdExhausted(intent, request, reason)` (e o par em `TerminalAuthorizationStore`) com `AND EXISTS (provider_request r WHERE r.id = :request AND r.in_flight AND r.status IN ('FAILED','DISMISSED'))`; os caminhos `ORDER_NOT_RECORDED` de `TerminalOperationChecks`/`TerminalAuthorizationChecks` passam a usá-lo e, sem gravar, seguem `StillPending`. Teste no `TerminalOperationExpiryTest` (o `retry` entre a releitura e a escrita: nada seguro) e direto no store. `PixChargeView.held`/`RefundView…` sem valor padrão (construtores ajustados).
  3. **N+1.** Leituras em lote na `PaymentsApi` (`intents`, `pixCharges`, `terminalOperations`, `cardTransactions(ids)`, `refunds(ids)`), com SQL `= ANY(:ids)` e a leitura de um só delegando ao lote; `PaymentService.list`, `ReceiptRequestService.list` e `RefundRequestService.list` montam a página com uma chamada por tipo. Teste `FolioListsQueryCountTest` com um contador de comandos JDBC por thread (`QueryCountConfiguration`, só de teste, contexto próprio): a lista com 2 e com 6 linhas faz o mesmo número de comandos. Docs: ARCHITECTURE §12.2 (o custo do N+1 sai).
  - Riscos: deadlock pela trava nova (mitigado pela ordem: o par primeiro); contexto Spring novo do contador (um só, justificado); contrato sem mudança (só `PaymentsApi` interna).
- Commits: `316c9aa` (plano), `49da644` (trava do par), `f859691` (`hold` condicionado e `held` sem padrão), `626d9ca` (listas em lote) e o commit de fechamento.
- Revisão final (`dev:revisor`, uma rodada): **aprovado com notas**, 0 Crítico, 0 Importante, 3 Menores registrados: (1) os testes do `hold` condicionado chamam o store, não a verificação (`heldWhileExhausted`); (2) a contagem não cobre estorno TEF na lista de reembolsos nem Smart POS na de recebimentos; (3) `heldWhileExhausted` devolve `StillPending` também para a intenção já segura por outra rodada concorrente (só o resumo e o log da rodada mudam).
- Critérios verificados: (1) `CardPairRaceTest` (venda × pré-autorização, pré-autorização × estorno TEF, estorno × venda e liberação: o segundo espera a trava, `pg_blocking_pids`, e dá `409 CARD_REPORT_CONFLICT` sem gravar; vermelho antes da trava); (2) `TerminalOperationExpiryTest` e `TerminalAuthorizationChecksTest` (`hold` com o pedido ainda pendente não grava; esgotado grava); (3) `FolioListsQueryCountTest` (recebimentos Pix e cartão 2×6 linhas, pagamentos com cartão 1×3, reembolsos 1×3: mesmo número de comandos JDBC; vermelho antes, 10→24 e 5→9); (4) gate `./gradlew build` em `626d9ca`: BUILD SUCCESSFUL in 30m 47s, 6561 testes, 0 falhas (num worktree isolado: a primeira rodada no worktree da branch quebrou com `NoSuchFileException` em `build/test-results/.../in-progress-results-generic.bin` porque o hook de verificação rápida rodou um Gradle na mesma pasta de build, sem falha de teste); `check-api-breaking.sh main`: sem mudança; `checa_testes.py`: limpo. Sem migração.
- Dívida: os três Menores da revisão (testes da verificação com `retry` no meio; contagem com estorno TEF e Smart POS). A "corrida entre fases sem teste de concorrência próprio" da dívida da E30 não estava no escopo da E33 e segue aberta.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis): trava consultiva do par (`hashtext('payments.card-pair')`) em vez de tabela comum com índice único (que pediria migração e carga dos pares já gravados); a trava é a primeira do `payments` nos reportes TEF; o contador de consultas `QueryCountConfiguration` ganhou um contexto Spring próprio (o `DataSource` embrulhado não deve chegar aos outros contextos); `held` sem padrão só no `PixChargeView` (o `TerminalOperationView` ficou fora do escopo).
- Notas para a próxima etapa: as leituras em lote da `PaymentsApi` (`intents`, `pixCharges`, `terminalOperations`, `cardTransactions(ids)`, `refunds`) servem a qualquer lista nova; testes de contagem entram no contexto de `FolioListsQueryCountTest` (docs/platform/testes.md). Maior migração da branch continua `payments/V2026_12_03_1400`.

---

## E34 — Intenção confirmada sem pagamento na conta — #concluida

**Objetivo:** achar a intenção `SUCCEEDED` cujo pagamento não chegou à conta e levá-la à conta uma única vez, com trilha.

**Por que agora:** nasceu da divisão da E30 (H24). É o custo aceito da D11 da E05: o `PaymentSucceeded` abandonado no outbox (24 h, ADR 0008) ou recusado pelo `billing` deixa a intenção paga e o pedido de recebimento `AWAITING_PAYMENT`, e a conciliação diz `MATCHED`.

**Dependências:** E29.

**Escopo:**

- No `billing`: o pedido de recebimento `AWAITING_PAYMENT` cuja intenção está `SUCCEEDED` no `payments` (leitura pela `PaymentsApi`, sem aresta nova), achado e registrado pelo mesmo caminho do `PaymentSucceeded` (turno da H4 ou "a alocar"), idempotente pelo pedido travado.
- A recusa do `billing` (valor diferente, pagamento já existente) apontada sem lançar.

**Fora de escopo:** devolução confirmada sem linha de reembolso (E32); divergências gravadas (E31).

**Critérios de aceite:**

- [x] A intenção `SUCCEEDED` sem pagamento na conta é apontada e registrada uma única vez, com trilha (testes).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da E05 (D11), o `ReceiptRequestService.confirm` e o ADR 0008 (reenvio do outbox).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- O evento que chega atrasado e o registro pela busca no mesmo pedido: o pedido travado e `RECORDED` uma vez só, como o ouvinte já faz.

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-04; conferido no código):
  - **Achado:** o `PaymentSucceededListener` falha de propósito no valor diferente e no pagamento já existente, e o outbox reenvia até abandonar em 24 h (ADR 0008); a intenção abandonada fica `SUCCEEDED` com o pedido `AWAITING_PAYMENT` para sempre. Nenhuma migração: a busca lê `billing.receipt_request` por `status` (tabela pequena) e a intenção pela `PaymentsApi.intents` em lote.
  - **Fatia 1 (`ReceiptRequestService`):** o miolo do `confirm` vira `settle(receipt, amount, succeededAt)` com resultado (`RECORDED`, `UNALLOCATED`, `UNCHANGED`, `AMOUNT_MISMATCH`, `PAYMENT_EXISTS`, `SALE_MISSING`), com as recusas conferidas antes de qualquer escrita; o `confirm` do evento continua falhando nas recusas. Novo `recover(intent)` (`@Audited("billing.receipt-request.recover")`, transação própria): trava o pedido pela intenção, registra pelo mesmo caminho (turno da H4 ou "a alocar") e devolve a recusa sem lançar. Testes: `ReceiptRequestRecoveryTest` (intenção paga sem evento entregue → um `Payment` no turno guardado, trilha `recover`; sem turno → `UNALLOCATED`; o evento atrasado depois não duplica; a busca depois do evento não muda nada; valor diferente e pagamento já existente → recusa, nada lançado).
  - **Fatia 2 (busca e job):** `ReceiptRequestStore.awaitingPayment(afterId, limit)`; `ReceiptRecoveries.run()` pagina os `AWAITING_PAYMENT`, lê as intenções em lote, recupera as `SUCCEEDED` há mais de `min-age` (padrão 10 min, para não correr com o evento), cada uma na sua transação, uma falha não para as outras; recusa nova (na memória do processo) vai ao log `WARN` com ids e código e a um alerta `notifications.integration-failure` para `billing.shifts.review`, só com contagem por código. `ReceiptRecoveryJob` (`billing-receipt-recovery`, `zeny.billing.receipt-recovery.interval` PT15M, adiado nos testes). Testes: o job pela `ReceiptRecoveries` (recupera, ignora as recentes e as `PENDING`, recusa alertada uma vez só).
  - **Fatia 3 (docs):** `docs/modules/billing.md`, ARCHITECTURE §12.2 (D11) e §13 (tabela de jobs); sem mudança de contrato.
  - **Riscos:** corrida evento × busca (o pedido travado decide, `UNCHANGED` para o segundo); deadlock (mesma ordem de travas do `confirm`); alerta repetido (memória do processo; reinício alerta de novo, custo aceito).
- Commits: `49556345` (plano), `6ca9ecf4` (`ReceiptRequestService.settle`/`recover`, `ReceiptRecoveries`, `ReceiptRecoveryJob`, `ReceiptRequestStore.awaitingPayment`, docs), `b8a94bba` (correções da revisão).
- Revisão final (`dev:revisor`, uma rodada): **aprovado com notas**, 0 Crítico, 1 Importante (o teste gravava `succeeded_at` pelo `now()` do banco e o corte usa o `MutableClock` parado do contexto: instável conforme a idade do contexto) corrigido em `b8a94bba`; Menor 1 (a recusa alertada era esquecida quando o `recover` dela falhava numa rodada e alertava de novo) corrigido; Menor 2 virou dívida.
- Critérios verificados: (1) `ReceiptRequestRecoveryTest`: intenção paga sem evento registrada uma vez no turno guardado, com a trilha `billing.receipt-request.recover` e sem `confirm`; o evento atrasado e uma nova busca não duplicam; sem turno → `UNALLOCATED`; `PENDING`, paga há 1 min e já registrada pelo evento intocadas; valor diferente → `AMOUNT_MISMATCH` sem lançar; pagamento já existente → recusa sem lançar, alertada a `billing.shifts.review` uma vez só; `ReceiptRequestConfirmationTest` e os 111 testes `*Receipt*`/`*Capture*`/`*Deposit*` do `billing` sem edição. (2) Gate em `6ca9ecf4`: `./gradlew build` BUILD SUCCESSFUL in 29m 10s, 6566 testes, 0 falhas; `check-api-breaking.sh main`: sem `ERR`; `checa_testes.py --base 47ef9102`: limpo. Gate pós-correção em `b8a94bba`: BUILD SUCCESSFUL in 28m 10s, 6566 testes, 0 falhas; `check-api-breaking.sh main`: sem `ERR`; `checa_testes.py`: limpo.
- Dívida: (Menor 2 da revisão) a busca relê a cada 15 min todo `AWAITING_PAYMENT`, inclusive os mortos (intenção vencida ou recusada, que o E32 deixou sem mudar de situação) e consulta as intenções deles; sem erro funcional, custo que cresce com os anos. Saída futura: índice parcial ou corte por idade (migração aditiva). O alerta repete a cada reinício do processo (memória, sem tabela).
- Decisões para o usuário (opção recomendada, revisáveis): **busca por job no `billing`** (`billing-receipt-recovery`, 15 min, `min-age` 10 min), não no fechamento do dia nem por endpoint; **alerta a `billing.shifts.review`** (quem confere o turno), `notifications.integration-failure`, só com a contagem por código; **sem migração** (lembrança do alerta em memória); **recusas conferidas antes de escrever também no `confirm`**: o pagamento já existente e o cartão sem venda, que antes passavam no caminho "a alocar", agora falham também ali (mais estrito, documentado em `docs/modules/billing.md`); a recusa não tem saída automática (devolução pelo provedor ou acerto manual).
- Notas para a próxima etapa: sem migração nova; a maior da branch segue `payments/V2026_12_03_1400`. O gate de 25 a 55 min passa do teto de 10 min por chamada; rodou em segundo plano, com espera pela notificação de término (sem laço). E39 e E40 seguem `#pendente`.

---

## E39 — Divergências ainda sem registro — #concluida

**Objetivo:** gravar como divergência as situações que hoje passam sem rastro além do log ou de uma recusa, para a conciliação e a resolução da E31 as verem.

**Por que agora:** nasceu da divisão da E31 (H27).

**Dependências:** E31.

**Escopo:**

- `Failed` do provedor sobre intenção `SUCCEEDED` (hoje `Unchanged`, nota "E05" da E01).
- O aprovado TEF contraditório a uma recusa do mesmo NSU (hoje `409` sem rastro além da linha `DECLINED`, c2 da E03).
- A M-3 da E24: a intenção `EXPIRED` aprovada tarde e reembolsada no terminal antes de a verificação ver a aprovação (hoje `UNKNOWN_OUTCOME`, sem `CARD_APPROVED_AFTER_FINAL`).
- Conferir a deduplicação das divergências repetidas (nota "E05" da E01).

**Fora de escopo:** a resolução (E31); intenções seguras depois de finais (E40).

**Critérios de aceite:**

- [ ] Cada situação do escopo grava uma divergência uma única vez, listada e resolvível pela E31 (testes).
- [ ] Valor novo de enum no banco com o custo de rollback registrado (a `api` anterior não o lê) ou evitado.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da E31 e as notas "E05" dos handoffs da E01, E03 e E24.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Valor novo de enum gravado quebra o rollback da `api` (`valueOf`): migração aditiva e custo registrado, como nas etapas anteriores.

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-04):
  - **Migração** `payments/V2026_12_04_1000__record_unrecorded_discrepancies.sql` (só `CHECK` e índice; sem coluna): tipos novos `FAILED_AFTER_SUCCESS` e `CARD_APPROVED_AFTER_DECLINE` no `kind_ck`; `card_ck` com os dois tipos de cartão; `end_to_end_required_ck` sem exigir `endToEndId` nos dois novos; índice único parcial `(intent_id) WHERE kind = 'FAILED_AFTER_SUCCESS'` (uma por intenção, também sem `endToEndId`).
  - **Fatia 1 — `Failed` sobre `SUCCEEDED`** (`domain/ConfirmationDiscrepancy.kt`, `application/PaymentConfirmations.kt`, `PaymentsPersistence`): a recusa do provedor numa intenção confirmada grava `FAILED_AFTER_SUCCESS` com o valor e o `endToEndId` da intenção (nulo no cartão), devolve `Discrepancy`, a intenção não muda; a segunda vez não grava. `EXPIRED`/`FAILED` seguem `Unchanged`. Teste em `PaymentConfirmationsTest`.
  - **Fatia 2 — aprovado TEF contraditório a uma recusa** (`application/CardPayments.kt`): o par já gravado `DECLINED` na mesma intenção, reportado aprovado, grava `CARD_APPROVED_AFTER_DECLINE` ligada à transação recusada (valor do reporte) e devolve `200 DISCREPANCY` (desfazer se puder), não mais `409`; repetido, o mesmo `DISCREPANCY` sem outra linha. Aplica a H14 a (aprovado com a intenção já final vira divergência) ao custo c2. Testes em `CardDiscrepancyTest` e `CardReceiptRequestTest` (o `409` do caso c2 passa a `200 DISCREPANCY`).
  - **Fatia 3 — M-3 da E24** (`application/TerminalOperationChecks.kt`): na intenção `EXPIRED` ou `FAILED`, a order reembolsada com o pagamento aprovado que casa grava a venda `DISCREPANCY` e `CARD_APPROVED_AFTER_FINAL` pelo `recordProviderApproval` (uma vez, pelo id do pagamento), em vez de `UNKNOWN_OUTCOME`; a pendente segue sem confirmar. Teste em `TerminalOperationExpiryTest`/`TerminalRefundStateTest`.
  - **Lista e resolução da E31**: um teste em `RecordedDiscrepancyTest` lista e resolve os dois tipos novos; `@Schema` de `kind`, `api/openapi.yaml`, `docs/modules/payments.md`, ARCHITECTURE §12.2 (custo c2 e M-3).
  - **Deduplicação conferida**: cada situação vista duas vezes grava uma linha (testes acima).
  - **Riscos:** rollback (a `api` anterior lê `kind` como texto na lista da E31 e só faz `valueOf` nos tipos `HOLDING_PENDING`: conferir e registrar); mudança de `409` para `200 DISCREPANCY` num caso do contrato TEF (nenhum cliente integra TEF, D2); o `Failed` de uma captura Smart POS já confirmada (`captureCanceled`) também vira divergência.
- **Estado em 2026-12-04:** `#concluida` (sessão `/dev:etapa` não interativa, uma etapa).
- Commits: `de82369` (plano), `f944800` (`FAILED_AFTER_SUCCESS` e migração `payments/V2026_12_04_1000`), `1e3ddda` (`CARD_APPROVED_AFTER_DECLINE`, `200 DISCREPANCY` no lugar do `409` do c2), `f9e71a8` (M-3: `CARD_APPROVED_AFTER_FINAL` na order reembolsada da intenção vencida ou recusada), `7292259` (lista e resolução da E31, contrato, docs), `30e7cf2` (alcance na §12.2, da revisão).
- Revisão final (`dev:revisor`): aprovado com notas, 0 Crítico, 0 Importante, 3 Menores; o Menor de doc (a §12.2 prometia `FAILED_AFTER_SUCCESS` por caminhos que não chegam a `confirm`) foi corrigido; os outros dois ficam na Dívida (corrigi-los exigiria um terceiro gate).
- Critérios verificados: (1) uma divergência por situação, listada e resolvida pela E31: `PaymentConfirmationsTest` (`FAILED_AFTER_SUCCESS` uma vez; `EXPIRED`/`FAILED` seguem `Unchanged`), `CardDiscrepancyTest` e `CardReceiptRequestTest` (aprovado sobre a recusa, `DISCREPANCY` repetido sem outra linha; par de outra intenção segue `409`), `TerminalRefundStateTest` (M-3, uma vez, consultas encerradas), `RecordedDiscrepancyTest` (os dois tipos novos listados, ligados, resolvidos; `CHECK` e índice único); (2) rollback evitado: a `api` anterior lê `kind` como texto e só faz `valueOf` nos tipos `HOLDING_PENDING` (§12.2 "Divergências ainda sem registro (M7 E39)"); (3) gate `./gradlew build` no `7292259`: BUILD SUCCESSFUL in 28m 31s, 6571 testes, 0 falhas (o primeiro gate caiu sem falha de teste: o hook da verificação rápida rodou o `test` no mesmo `build/` em paralelo); `check-api-breaking.sh main` sem `ERR`; `checa_testes.py`: limpo. Asserção mudada de propósito: o `409` do c2 em `CardReceiptRequestTest` virou `200 DISCREPANCY`.
- Dívida: (M1) `TerminalOperationChecks.observed`: na intenção `EXPIRED`/`FAILED`, a order `canceled`/`declined` com reembolso e pagamento passa a encerrar as consultas sem divergência (antes, `UNKNOWN_OUTCOME` e `UNKNOWN_STATE`); restringir o `lateRefund` a `REFUNDED`/`APPROVED`. (M2) A consulta pós-confirmação do Smart POS que lê a order `canceled`/`declined` não chama `confirm`, então não grava `FAILED_AFTER_SUCCESS` (hoje só a corrida do `captureCanceled` chega lá). (M3) O teste da `CARD_APPROVED_AFTER_DECLINE` na lista da E31 insere a linha por SQL e liga pelo id do pagamento, não pelo NSU da recusa TEF. Boas candidatas para a E40 ou o gate E12.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis): **o aprovado TEF sobre a recusa do mesmo NSU responde `200 DISCREPANCY` (desfazer se puder), não mais `409 CARD_REPORT_CONFLICT` (não desfazer)**, porque a intenção já é final e a H14 a manda gravar a divergência; nenhum cliente integra TEF (D2). Alternativa: manter o `409` e gravar a divergência mesmo assim, o que exige escrita fora da transação que a exceção desfaz. **`FAILED_AFTER_SUCCESS` sem o código do provedor** (a tabela não tem coluna; nova coluna seria migração em tabela *append-only* sem uso). **M-3 também na intenção `FAILED`**, além da `EXPIRED`.
- Notas para a próxima etapa: **E40** move dinheiro com prova `PROVIDER` e aprovação, como a E29; as divergências novas aparecem na lista da E31 com `kind` `FAILED_AFTER_SUCCESS` e `CARD_APPROVED_AFTER_DECLINE`. Maior migração da branch: `payments/V2026_12_04_1000__record_unrecorded_discrepancies.sql`. Não edite arquivos (Edit/Write) enquanto o gate roda em segundo plano: o hook Stop roda `test` no mesmo `build/` e derruba o gate.

---

## E40 — Intenções seguras depois de finais — #concluida

**Objetivo:** dar resolução com motivo e trilha à intenção que segue segura depois de final e dar caminho, com aprovação, ao dinheiro que ela aponta.

**Por que agora:** nasceu da divisão da E31 (H27).

**Dependências:** E31.

**Escopo:**

- Intenções `SUCCEEDED`, `EXPIRED` ou `FAILED` com `held` (segundo pagamento na order, order `refunded` sem devolução nossa, E18 e E24; a `FAILED` encerrada pela E29 com dinheiro sem dono). A `MISMATCH` Smart POS `PENDING` com pagamento aprovado de outro valor (dívida da E29) foi para a E41 (H28).
- A lista "`FAILED` com `held`" exclui as intenções com resolução da E29 que já foram tratadas.

**Fora de escopo:** intenções seguras `PENDING` (E29); divergências gravadas (E31, E39).

**Critérios de aceite:**

- [x] A intenção segura depois de final tem resolução com motivo e trilha, e o dinheiro que ela aponta tem caminho (devolução ou registro) com aprovação (testes).
- [x] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia os handoffs da E29 (notas para a E31) e da E31, e as notas "E05" dos handoffs da E18 e da E24.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Devolver ou registrar dinheiro sem prova: só com a prova da conciliação e aprovação de superior, como a E29.

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-04; H28: a `MISMATCH` Smart POS `PENDING` foi para a E41):
  - **O que é "segura depois de final":** Pix `FAILED`/`EXPIRED`/`SUCCEEDED` com divergência que segura e sem resolução limpa da E29 (na prática, a `CLOSED` com o item do dinheiro sem dono); Smart POS de venda com `terminal_operation.held_reason` e a intenção não `PENDING`. Ambas sem *settlement*.
  - **Migração** `payments/V2026_12_04_1100__create_held_intent_settlements.sql`: `payments.held_intent_settlement` (*append-only*, `intent_id` único, `outcome` `CLEARED`/`RETURNED_OUTSIDE`, `hold_reason`, `intent_status`, `reconciliation_item_id` (o item do dinheiro sem dono do Pix), `reason`, `resolved_by`, `approved_by`, `resolved_at`; gatilho `refuse_change`, `REVOKE`); entra em `PaymentsAppendOnlyTablesConfiguration`.
  - **Fatia 1 — núcleo e Pix** (`application/HeldIntentSettlements.kt`, `infrastructure/HeldIntentSettlementPersistence.kt`, `web/FinalHeldIntentsController.kt`): `GET /api/v1/payments/final-held-intents` (cursor) e `POST …/{intentId}/settlement` (`{reason}`, `Idempotency-Key`, `X-Approval-Token`), permissões e aprovação da E29 (`payments.reconciliation.manage` + `payments.heldIntents.resolve` sensível, ação `payments.held-intent.settle`), trilha `payments.held-intent-settlement`. Pix: só `RETURNED_OUTSIDE` (devolvido por fora; o item da E29 vai à linha). O `held` derivado cai com a linha nas três SQL (`PixChargePersistence.heldOf`, `TerminalOperationPersistence.findAll`, `PaymentsPersistence.terminalOrder`).
  - **Fatia 2 — Smart POS** (consulta nova fora de transação, como a D10 da E29): `SUCCEEDED` com a order aprovada pelo nosso pagamento, ou reembolsada só pela nossa devolução → `CLEARED`; reembolsada fora → `RETURNED_OUTSIDE`, e o `refundSupport` segue `NOT_SUPPORTED` (o reembolso manual da conta registra a devolução, H14 c); `EXPIRED`/`FAILED` com toda order cancelada/recusada (ou nenhuma) → `CLEARED`; aprovada tardia reembolsada → `RETURNED_OUTSIDE`; aprovada e não devolvida → `422 HELD_INTENT_ORDER_NOT_FINAL` (o operador estorna no terminal e repete). Falha de transporte `502`.
  - **Testes:** `HeldIntentSettlementTest` (Pix: lista, `RETURNED_OUTSIDE` com aprovação, `held` cai, trilha, `403 APPROVAL_REQUIRED`, `409`, `422` na não segura/pendente, *append-only*); `HeldIntentSettlementSmartPosTest` (cada caso acima, `refundSupport`, `502`, nada gravado nas recusas).
  - **Docs:** ARCHITECTURE §12.2 "Intenção segura depois de final (M7 E40)", `docs/modules/payments.md`, `api/openapi.yaml`.
  - **Riscos:** migração (aditiva, acima da maior da `main`, `V2026_12_04_1000`; a `api` anterior ignora a tabela e volta a mostrar `held`); dinheiro sem prova (Pix: a prova da E29 mais a aprovação; Smart POS: a consulta ao adquirente); consulta fora de transação; corrida (índice único → `409`).
- **Estado em 2026-12-04:** `#concluida` (sessão `/dev:etapa` não interativa, uma etapa); a E40 original foi dividida (H28: E41 nova).
- Commits: `e5bac72` (plano e H28), `b2380d7` (migração `payments/V2026_12_04_1100`, `held_intent_settlement`, lista e resolução, Pix), `faac688` (Smart POS pela consulta, `IntentTerminalOrder.returnedOutside`, docs), `f15cc3b` (correções da revisão).
- Revisão final (`dev:revisor`): aprovado com notas, 0 Crítico, 2 Importantes corrigidos com teste em `f15cc3b` (a Smart POS encerrada pela E29 com o item do dinheiro sem dono virava `CLEARED` pela order cancelada; o Pix seguro sem a resolução da E29 com item gravava `RETURNED_OUTSIDE` sem prova) e 3 Menores corrigidos (estorno em processamento → `HELD_INTENT_ORDER_NOT_FINAL`; busca sem order gravada com várias orders finais sem pagamento → `CLEARED`; teste do estorno recusado confere o código); sem re-revisão (sem Crítico).
- Critérios verificados: (1) `HeldIntentSettlementTest` (5: lista, `RETURNED_OUTSIDE` com o item da E29, `held` cai, intenção e divergências intactas, trilha `payments.held-intent.settle`, `409`/`422`/`404`, aprovação por token com `approved_by`, `403 APPROVAL_REQUIRED`/`PERMISSION_DENIED`, *append-only*) e `HeldIntentSettlementSmartPosTest` (9: confirmada reembolsada fora → `RETURNED_OUTSIDE` com estorno integrado recusado `PAYMENT_REFUND_NOT_SUPPORTED`; aprovada pelo nosso pagamento → `CLEARED` e `SUPPORTED`; outro pagamento/aberta/em processamento → `422`; vencida cancelada → `CLEARED`, tardia reembolsada → `RETURNED_OUTSIDE`, tardia não devolvida → `422`; encerrada pela E29 com item → `RETURNED_OUTSIDE` sem consulta; nunca gravada com orders finais → `CLEARED`; `502` sem gravar e nenhuma consulta antes da aprovação); mutações do `held` derivado e do `returnedOutside` conferidas; (2) gate `./gradlew build` numa cópia limpa do `f15cc3b` (worktree temporário): BUILD SUCCESSFUL in 29m 56s, 6585 testes, 0 falhas; `check-api-breaking.sh main` sem `ERR`; `checa_testes.py`: limpo. O primeiro gate (`faac688`) caiu sem falha de teste (`in-progress-results-generic.bin` apagado por outro `test` no mesmo `build/`, como na E39).
- Dívida: a Pix segura por outro caminho que não a E29 (a `AMOUNT_MISMATCH` confirmada depois pelo valor certo, a `DUPLICATE_END_TO_END_ID` recusada) segue `held` sem caminho (sem prova de dinheiro sem dono); a Smart POS de prova incompleta (order que não casa) espera a E41 ou a conciliação manual; as dívidas M1 a M3 da E39 não foram tratadas.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis): **H28** (E41 com a `MISMATCH` Smart POS `PENDING`); **o desfecho é do servidor**, não do operador (Smart POS pela consulta; com o item da E29, sempre `RETURNED_OUTSIDE`); **devolução do Pix só por fora**, registrada com aprovação (alternativa: devolução integrada pelo `endToEndId` sem intenção confirmada, que exige mudar o gatilho das devoluções); **Smart POS provado pela consulta ao adquirente, sem execução da conciliação** (o adquirente mostra o presente; a conciliação só cobre até a véspera); **a venda devolvida fora fica sem estorno integrado** para o reembolso manual da conta registrá-la (H14 c); sem permissão nem código de erro novo.
- Notas para a próxima etapa: **E41** usa `held_intent_settlement` ou a resolução da E29; maior migração da branch: `payments/V2026_12_04_1100__create_held_intent_settlements.sql`. Gate em cópia limpa (`git worktree add --detach /tmp/<nome> HEAD`) evita a colisão com o `test` do hook no mesmo `build/`.

---

## E41 — Intenção Smart POS pendente com pagamento de outro valor — #concluida

**Objetivo:** dar caminho à intenção Smart POS `PENDING` segura por `MISMATCH` cuja order tem pagamento aprovado de outro valor (dívida da E29), com o dinheiro devolvido ou registrado, com aprovação.

**Por que agora:** nasceu da divisão da E40 (H28).

**Dependências:** E29, E40.

**Escopo:**

- A `MISMATCH` Smart POS `PENDING` com pagamento aprovado de outro valor: encerrar depois do estorno no terminal (a order reembolsada como prova, hoje recusada pela D10 da E29) ou adotar o pagamento de outro valor.

**Fora de escopo:** intenções seguras já finais (E40).

**Critérios de aceite:**

- [ ] A intenção tem resolução com motivo, trilha e aprovação, e o dinheiro que ela aponta tem caminho (testes).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Leia o handoff da E29 (dívida da `MISMATCH`) e o da E40 (`held_intent_settlement`).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Encerrar com a order reembolsada sem prova de que o reembolso é do pagamento todo: só com a consulta ao adquirente e aprovação.

**Evidências e handoff:**

- Plano (sessão `/dev:etapa`, 2026-12-04):
  - **Caminho escolhido: encerrar depois do estorno no terminal** (sem adotar o outro valor; ver decisões). Sem migração: `held_intent_resolution` (E29) e `held_intent_settlement` (E40) já aceitam `MISMATCH`, `CLOSED` e `RETURNED_OUTSIDE`; sem mudança de contrato.
  - **`HeldIntentResolutions.close` (E29), só `MISMATCH` Smart POS:** além de "toda order final sem pagamento" (D10), aceita como prova a consulta nova com exatamente uma order (a gravada, ou a única pela referência) da nossa referência, do nosso terminal, de venda automática, `REFUNDED`, com pagamento de **outro valor** que não está noutra venda (`card_transaction`) e o reembolso `REFUNDED` do valor **inteiro** do pagamento. Aprovada de outro valor e não devolvida segue `422 HELD_INTENT_ORDER_NOT_FINAL` (estorne no terminal e repita); reembolso parcial ou em processamento, também. A prova da execução da porta (D5) continua exigida.
  - **Efeito:** intenção `FAILED` (`HELD_INTENT_CLOSED`, `PaymentFailed`), resolução `CLOSED` (com o item do dinheiro de outro valor, se a execução o lista) e, na mesma transação, a linha `held_intent_settlement` `RETURNED_OUTSIDE` (`intent_status` `FAILED`, o mesmo item, motivo, `resolved_by`/`approved_by` da aprovação), com trilha `payments.held-intent-settlement`; o `held` cai e a intenção não aparece na lista da E40.
  - **Testes** (`HeldIntentMismatchRefundedTest`): encerra com o reembolso total (estado, evento, resolução, settlement `RETURNED_OUTSIDE`, `held` falso, fora das duas listas, trilha); recusas sem gravar: aprovada de outro valor (`ORDER_NOT_FINAL`), reembolso parcial, em processamento, pagamento já de outra venda, outro terminal, `UNKNOWN_STATE` com a mesma order (só `MISMATCH`), sem execução que cubra; aprovação por token grava `approved_by` nas duas linhas.
  - **Docs:** ARCHITECTURE §12.2 (E29/E40) e `docs/modules/payments.md`.
  - **Riscos:** reembolso que não cobre o pagamento todo (exigir igualdade e `REFUNDED`); consulta fora de transação (o caminho de `HeldIntentActions` já existe); duas linhas numa transação (a corrida perde no índice único de cada uma → `409`).
- **Estado em 2026-12-04:** `#concluida` (sessão `/dev:etapa` não interativa, uma etapa).
- Commits: `edb6d56` (plano), `9913026` (`HeldIntentResolutions.refundedOtherValue` e `recordReturnedOutside`, `HeldIntentMismatchRefundedTest`, ARCHITECTURE §12.2 "Intenção Smart POS pendente com pagamento de outro valor (M7 E41)", `docs/modules/payments.md`).
- Revisão final (`dev:revisor`): aprovado com notas, 0 Crítico, 0 Importante, 2 Menores registrados sem correção: (M1) as guardas `refund.amount == payment.amount` e `refund.state == REFUNDED` não são alcançáveis pelo `FAKE_PSP` (o `FakePspTerminalWire` já recusa `refunded` com reembolso parcial) e ficam sem teste próprio; o adaptador real (E10) deve repetir a recusa ou ganhar o teste; (M2) a guarda `capture == AUTOMATIC` sem caso na tabela de recusas.
- Critérios verificados: (1) `HeldIntentMismatchRefundedTest` (6): encerra com o reembolso total (`FAILED`, `PaymentFailed`, `CLOSED`, settlement `RETURNED_OUTSIDE` com o item, `held` falso, fora das duas listas, trilha com o motivo e sem o id do pagamento, `409` na repetição e na E40); sem o item na execução também registra; `approved_by` do token nas duas linhas; recusas sem gravar (aprovada de outro valor, reembolso parcial, em processamento, outro terminal, `UNKNOWN_STATE`, pagamento de outra venda, execução que não cobre); os testes `HeldIntent*` da E29/E40 seguem verdes (68). (2) Gate: 1ª execução sem falha de teste (o `test` do hook apagou o `in-progress-results-generic.bin` no mesmo `build/`, como na E39/E40); 2ª numa cópia limpa do `9913026`: 6591 testes, **1 falha**, a instável conhecida `FnrhIntegrationLogAttackTest` ("each outcome leaves exactly one table row…", `docs/platform/testes.md:105`, fora do diff), que passou isolada (8/8) na mesma cópia; `check-api-breaking.sh main`: sem `ERR` (sem mudança no contrato); `checa_testes.py`: limpo.
- Dívida: M1 e M2 da revisão; a instabilidade do `FnrhIntegrationLogAttackTest` (M8) seguiu aparecendo.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis): **encerrar depois do estorno, sem adotar o outro valor** (adotar mudaria o valor da intenção e do recebimento, RN-03; alternativa: confirmar pelo valor pago, escopo novo com evento de outro valor); **o encerramento grava junto a resolução da E40** (`RETURNED_OUTSIDE`, mesma aprovação), em vez de deixar a intenção para um segundo passo na lista da E40; **gate fechado com a falha instável conhecida** (a 2ª e última execução permitida), em vez de deixar a etapa parada.
- Notas para a próxima etapa: sem migração nova (maior da branch segue `payments/V2026_12_04_1100`); rode o gate numa cópia limpa (`git worktree add --detach /tmp/<nome> HEAD`) e evite Write/Edit durante ele, que disparam o `test` do hook no mesmo `build/`.

---

## E06 — Núcleo fiscal: perfis, documento e fila de emissão — #bloqueada

**Objetivo:** criar o módulo `fiscal` com perfis fiscais (RF-FIS-03), o agregado `FiscalDocument` com a máquina de estados da SPEC §8.4, a porta neutra `FiscalProvider` com adaptador falso testado por WireMock, a fila de emissão com reprocessamento (RF-FIS-08) e status por webhook ou polling.

**Por que agora:** NFS-e (E07) e NFC-e (E08) usam o mesmo núcleo; o contrato fiscal precisa ser revisado antes de se espalhar por contas, recepção e PDV.

**Dependências:** E02, que fixa o padrão de webhook e, com a E01, o de integração. Conflito possível só em `api/openapi.yaml` e na configuração de integrações.

**Escopo:**

- Módulo `fiscal/` (a criar, depende de `shared`, `hotel` e `files`; `notifications` para alertas), schema e migrações próprios.
- `FiscalProfile` (código de serviço municipal/NBS, NCM, CFOP, ISS, CST e cClassTrib de IBS/CBS, regime específico) com CRUD protegido por permissão; vínculo por código de lançamento e por produto de venda (referência por ID).
- `FiscalDocument`, `FiscalRecipient`, `FiscalDocumentItem`, `TaxAmount` (SPEC §8.2.8); estados pendente → processando → autorizado/rejeitado → cancelado; correção e reenvio de rejeitado; cancelamento sensível (step-up) e dentro do prazo legal configurável.
- Porta `FiscalProvider` (`submit`, `queryStatus`, `cancel`); adaptador falso com WireMock; webhook de status e job de polling com ShedLock; fila com retry e backoff quando o Emissor Nacional ou a SEFAZ estiverem indisponíveis.
- Eventos `FiscalDocumentAuthorized` e `FiscalDocumentRejected`; alerta de rejeição (RF-NOT-01) enviado por `fiscal`, chamando `notifications` diretamente (aresta já na tabela §3.1).
- API pública do módulo para solicitar emissão a partir de itens já calculados (sem conhecer `billing` nem `pos`).

**Fora de escopo:** montagem da NFS-e a partir da conta (E07); NFC-e e relatórios (E08); adaptadores reais (E11 e E35).

**Critérios de aceite:**

- [ ] Testes de domínio cobrem todas as transições da SPEC §8.4 e rejeitam as inválidas com `code` estável.
- [ ] Documento autorizado não pode ser alterado; correção só por cancelamento e nova emissão.
- [ ] Adaptador falso testado com WireMock: autorizado publica `FiscalDocumentAuthorized`; rejeitado publica `FiscalDocumentRejected` com motivo; indisponível fica na fila e é reprocessado com backoff até autorizar.
- [ ] Reenvio após timeout usa a mesma referência idempotente e não cria segundo documento no provedor (teste).
- [ ] Status chega por polling da consulta (os autorizadores escolhidos não têm webhook, ADR 0027); a porta admite webhook autenticado para um adaptador futuro que o ofereça, sem fluxo que dependa dele.
- [ ] Cancelamento sem aprovação → `403 APPROVAL_REQUIRED`; fora do prazo configurado → erro com `code` estável; cancelamento válido é auditado.
- [ ] CRUD de perfis fiscais exige permissão própria e audita alterações.
- [ ] `ApplicationModules.verify()` passa; `fiscal` depende só de `shared`, `hotel`, `files` e `notifications`, como na tabela da ARCHITECTURE §3.1.
- [ ] O desenho da porta consta numa matriz em `docs/`, que cruza cada operação com a API do Emissor Nacional de NFS-e e com os webservices da NFC-e (ADR 0027).
- [ ] Nota rejeitada gera notificação via `notifications` (RF-NOT-01).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** sim

**Notas para o plano:**

- H2, H3 e H7; leia o handoff de E01 e os da M5 E07 e E08 sobre o padrão de integração.
- Modele a porta `FiscalProvider` a partir dos dois destinos reais da ADR 0027 (API do Emissor Nacional de NFS-e e webservices da NFC-e da SEFAZ-MG): envio, consulta, cancelamento, contingência e inutilização; um middleware pago deve continuar cabendo como adaptador; os campos de IBS/CBS (CST, cClassTrib) seguem o que a NFS-e nacional exige desde 01/10/2026 (RF-FIS-04), no perfil fiscal, sem regra fixa em código.
- Módulo novo: a captura de atualização do brain desta etapa propõe a nota de tema nova `ZenyHotelManager - Módulo fiscal`; as arestas novas do `fiscal` entram na tabela da ARCHITECTURE §3.1 na mesma mudança.
- O `billing` já guarda em `TransactionCode` uma classificação fiscal em texto livre (`fiscal_classification`, H2 do M3), à espera do vínculo com `FiscalProfile` sem migração destrutiva.
- Migrações na pasta `fiscal` (a criar), com versão posterior à última da `main` (hoje `V2026_11_20_1002`). As métricas da fila fiscal seguem o padrão registrado pela E13.

**Bloqueios:**

- **Causa (2026-12-04, sessão `/dev:etapa` não interativa):** decisão de arquitetura pendente do usuário. A ADR 0004 e a H2 marcam a E06 como o ponto em que se decide extrair (ou não) para o `shared` a infraestrutura de integração (porta, registro *append-only* de chamadas, classificação de falhas com resultado incerto, saneador, retry com backoff, status e métricas), com três usos reais (`fnrh`, `payments`, `fiscal`). A ADR 0004 diz que "a etapa do `fiscal` revisita esta decisão"; sem usuário, a sessão não decide arquitetura (ADR 0002, regra 10 da skill).
- **Evidência:** as peças hoje são pequenas e presas ao módulo: `fnrh` (`FnrhIntegrationLog` 22 linhas, `JdbcFnrhIntegrationLog` 132, `FnrhMessageSanitizer` 91, `FnrhRetryPolicy` 25, `FnrhMetrics` 103) e `payments` (`PaymentIntegrationLog` 47, `JdbcPaymentIntegrationLog` 155, `ProviderFailures` 49, `PaymentProviderConnectionSource` 129, `PaymentRequestSender` 456); cada registro vive no schema do módulo (§11), tipado pelos enums de provedor e ambiente do próprio módulo, e as duas versões divergem (o `fnrh` ecoa a mensagem saneada; o `payments` não guarda texto do provedor). O `fnrh` está homologado e o `payments` em produção desde 2026-12-03.
- **Impacto:** a E06 (e, por dependência, E07, E08, E11, E35, E38 e o gate E12) não começa. Os adaptadores de pagamento E09 e E10 não dependem dela e seguem.
- **Ação de desbloqueio:** o usuário responde a entrevista abaixo; a decisão vira ADR novo (`Substitui: 0004`) na primeira sessão da E06, que então tira o `#bloqueada`.

  **Pergunta 1 — Extração da infraestrutura de integração para o `shared` (ADR 0004, H2)?**
  1. **(Recomendado) Não extrair; o padrão vira convenção documentada.** O `fiscal` replica o padrão do `payments` (o mais novo, sem texto do provedor no registro), com tabelas no próprio schema; ADR novo substitui a 0004 e fixa o padrão na ARCHITECTURE §12 como regra por módulo, com o `payments` como referência. Prós: não mexe no `fnrh` homologado nem no `payments` em produção; nenhum tipo do `shared` amarrado a enums de módulo; o que é comum soma poucas centenas de linhas. Contras: terceira cópia, correção de um defeito comum feita em três lugares.
  2. Extrair só as peças puras (classificação de falha, política de backoff, saneador) para `shared/integration`, usadas pelo `fiscal` desde o nascimento; `fnrh` e `payments` migram depois, em etapa própria. Prós: começa a convergir sem tocar produção. Contras: abstração com um usuário até a migração; quatro variantes no meio do caminho.
  3. Extrair tudo agora (peças puras, registro e métricas genéricos) e migrar `fnrh` e `payments` na E06. Prós: uma só implementação. Contras: etapa bem maior, mexe em módulo homologado e em código de pagamento em produção, e o registro genérico conflita com o schema por módulo (§11).

  **Pergunta 2 — Divisão da E06 (organização; a sessão que retomar decide sozinha se o usuário não responder):** recontada pelo escopo, a E06 soma cerca de cinco fatias (módulo, perfis fiscais com CRUD e permissão; agregado `FiscalDocument` com a máquina da SPEC §8.4; porta `FiscalProvider`, falso com WireMock e matriz da ADR 0027; fila com retry, polling, eventos e alerta; cancelamento com aprovação e prazo), acima do teto de 3.
  1. **(Recomendado)** E06 fica com o módulo, os perfis fiscais e o agregado com a máquina de estados (sem integração); etapa nova com a porta, o falso, a matriz, a fila, o polling, os eventos e o alerta; o cancelamento com aprovação entra na segunda ou numa terceira, conforme a recontagem. A revisão humana fica na primeira (contrato fiscal) e na da porta.
  2. E06 inteira numa sessão, com exceção ao teto.


**Riscos e mitigação:**

- Porta acoplada a um destino específico: modelar a partir dos dois destinos da ADR 0027, que já são bem diferentes (JSON com XML compactado × SOAP).
- Mudanças de IBS/CBS (ARCHITECTURE §18): campos no perfil fiscal, sem regra fixa em código.

**Evidências e handoff:**

- Plano: — (não iniciado; a etapa ficou `#bloqueada` antes do plano).
- Commits: só o deste bloqueio, no roadmap; nenhum código.
- Revisão final: —
- Critérios verificados: nenhum.
- Decisões para o usuário: as perguntas 1 (arquitetura, bloqueante) e 2 (divisão) em "Bloqueios".
- Notas para a próxima etapa: a próxima sessão do lote pega a E09 (Itaú), que não depende da E06. Ao retomar a E06, registrar a resposta num ADR que substitui a 0004 e conferir as notas do handoff da E02 sobre o webhook (o Emissor Nacional e a SEFAZ-MG não têm webhook; só polling, ADR 0027).

---

## E07 — NFS-e da hospedagem no check-out — #pendente

**Objetivo:** emitir NFS-e para hospedagem e demais serviços a partir de uma conta inteira ou de uma seleção de lançamentos (RF-FIS-01, RF-FIS-05), com separação de receitas e destaque de IBS/CBS (RF-FIS-04), guardar XML e PDF (RF-FIS-07) e vincular a nota à conta.

**Por que agora:** com o núcleo pronto (E06), é a emissão de maior volume e a que encerra a emissão manual no portal da prefeitura (SPEC §9, Fase 1).

**Dependências:** E06. Não rodar junto com E08 (mesmo código de emissão em `billing` e `fiscal`).

**Escopo:**

- `billing`: montagem dos itens da nota a partir dos lançamentos (perfil fiscal por código de lançamento), tomador pessoa física (CPF ou estrangeiro) ou empresa, separação por regime (hospedagem, A&B, eventos, outros); chamada à API pública de `fiscal`; consumo de `FiscalDocumentAuthorized`/`Rejected` para vincular a nota aos lançamentos.
- `frontdesk`: check-out oferece a emissão da NFS-e (padrão: emitir; configurável), sem bloquear o check-out se o autorizador estiver fora (a nota fica na fila).
- `fiscal`: guarda de XML e PDF no armazenamento de arquivos (H5), com download por URL assinada e reimpressão.
- Café incluso na NFS-e da hospedagem (H6).

**Fora de escopo:** NFC-e (E08); contas a receber e faturas (M10).

**Critérios de aceite:**

- [ ] Emissão por conta inteira e por seleção de lançamentos, com tomador CPF, estrangeiro ou CNPJ (testes).
- [ ] Itens separados por regime (hospedagem, A&B, eventos, outros), cada um com o perfil fiscal do código de lançamento e `TaxAmount` de ISS e IBS/CBS.
- [ ] Um lançamento já vinculado a nota autorizada ou em processamento não entra em nova nota → erro com `code` estável.
- [ ] Check-out com o autorizador indisponível conclui; a nota fica pendente na fila e é emitida quando ele volta (teste com WireMock).
- [ ] `FiscalDocumentAuthorized` vincula a nota aos lançamentos na conta; `FiscalDocumentRejected` gera alerta.
- [ ] XML e PDF ficam no armazenamento de arquivos e são baixados só por URL assinada; o acesso é auditado.
- [ ] Totais calculados só com a função de arredondamento de `Money`.
- [ ] `ApplicationModules.verify()` passa; a ARCHITECTURE §3.1 reflete qualquer aresta nova.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- H5 e H6; leia RF-FIS-01, RF-FIS-04, RF-FIS-05 e RF-FIS-07 (SPEC §5.12) e os handoffs do M3 (lançamentos, roteamento, transferências e taxa de serviço), do M5 (check-out) e do M1 (`files`, URL assinada).
- Tomador pessoa física: o número do documento do hóspede é cifrado no `guests`, e a `GuestsApi` só decifra os dados da FNRH (`fnrhData`, exclusiva do `fnrh`, RN-19); obter o CPF do tomador exige uma leitura nova e auditada na `GuestsApi`, decisão de privacidade a registrar (até o M7, a Recepcionista revela o CPF à mão, M3).
- XML e PDF da nota (H5): o servidor os grava pela `FilesApi.store` (M6 E23) numa finalidade `serverOnly`, como a `reporting.day-report`. O XML traz o documento do tomador, então a finalidade sensível (cifrada no bucket, servida só pelo servidor com trilha) é o ponto de partida; decida no plano e registre. Cada finalidade fica no máximo em `zeny.files.max-upload-size` (20 MB).
- Armadilhas do `billing`: um lançamento pode ter sido roteado, transferido (pares `TRANSFER_OUT`/`TRANSFER_IN`), dividido, ajustado ou estornado; a taxa de serviço é um lançamento separado do grupo `SERVICE_CHARGE`, repasse aos empregados e não receita do hotel (`RevenueGroup.passThrough`) — decidir como ela entra (ou não) na nota.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Regra fiscal da hotelaria ainda em transição (LC 214/2025): perfis configuráveis e revisão com o contador em E11.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E08 — NFC-e de A&B, relatórios e exportação de XMLs — #pendente

**Objetivo:** disponibilizar a emissão de NFC-e (modelo 65) para A&B — consumidor final sem identificação para o PDV (M8) e NFC-e agrupada no check-out para o consumo lançado no quarto (H6) — e entregar os relatórios fiscais e a exportação de XMLs para a contabilidade (RF-FIS-09).

**Por que agora:** o PDV de M8 depende deste serviço; os relatórios fecham o ciclo fiscal do marco.

**Dependências:** E07.

**Escopo:**

- `fiscal`: API pública de NFC-e a partir de itens com perfil fiscal de produto (NCM, CFOP), consumidor identificado ou não; reutiliza fila, porta e eventos de E06.
- `billing`: no check-out, NFC-e agrupada para lançamentos de A&B lançados no quarto (H6), configurável para emitir no consumo.
- Relatórios fiscais: notas por período, tipo, status e regime; totais de ISS e IBS/CBS; rejeitadas pendentes.
- Exportação de XMLs por período em arquivo compactado, com download por URL assinada e auditoria.

**Fora de escopo:** comandas e chamada de NFC-e no fechamento de comanda (M8); exportação contábil completa (M10).

**Critérios de aceite:**

- [ ] NFC-e para consumidor final sem identificação emitida pela API pública de `fiscal` (teste com adaptador falso).
- [ ] No check-out, o consumo de A&B lançado no quarto gera uma NFC-e agrupada; com a configuração "emitir no consumo", a emissão acontece no lançamento.
- [ ] Nenhum lançamento entra em NFS-e e NFC-e ao mesmo tempo (teste).
- [ ] Relatório fiscal por período, tipo, status e regime com totais de ISS e IBS/CBS.
- [ ] Notas rejeitadas pendentes aparecem em `GET /api/v1/reports/end-of-day-pending` e em `ReportingApi.endOfDayPendingItems()` como um tipo novo de `EndOfDayPendingKind`, lidas pelo `reporting` numa view `fiscal.report_*`, e a etapa `end-of-day-pending` (950) as registra como `EndOfDayIssue` sem mudança no `endofday` (RF-FEC-04; teste com o fechamento real em `@EndOfDayIntegrationTest`).
- [ ] Exportação de XMLs por período gera arquivo compactado, baixado por URL assinada, com acesso auditado.
- [ ] A API de NFC-e que o PDV deve chamar está descrita no handoff.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- H6 e Q-04 (a configuração "emitir no consumo" cobre a alternativa); o núcleo está nos handoffs de E06 e E07.
- Relatórios fiscais seguem a convenção das views de relatório (`fiscal.report_*`, só `SELECT` para o papel da aplicação, sem dado pessoal de hóspede nem texto livre; nota `ZenyHotelManager - Schemas, migrações e views de relatório`).
- A exportação compactada de XMLs vai ao `files`, pela `FilesApi.store` numa finalidade `serverOnly` (como os XMLs da E07): o tamanho máximo de uma finalidade não passa de `zeny.files.max-upload-size` (20 MB) e os limites do multipart acompanham; um período longo pode passar disso.
- **Pendências do fechamento (M6 E13, H24 a do M6):** o caminho já existe e não se amplia. O `reporting` lê só views (`ReportingViewsOnlyTest` e ArchUnit), então o `fiscal` publica a view e o `reporting` acrescenta o tipo e a leitura em `endOfDayPendingItems()` e no relatório da E09 do M6; a aresta `endofday → reporting` continua com as três operações, e o `reporting` não ganha dependência de módulo em `fiscal` (views são da §11). O `detail` segue a regra do `EndOfDayPendingItem`: só número, código e status, sem nome do tomador nem a mensagem da rejeição. Os testes do fechamento que afirmam a lista exata de pendências já filtram pela etapa ou pelas próprias referências (handoff da M6 E13).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Q-04 decidida diferente do padrão: a configuração "emitir no consumo" já cobre a alternativa.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E09 — Adaptador do PSP Pix Itaú — #concluida

**Objetivo:** implementar o adaptador do PSP Pix escolhido (D1: **Itaú**, API Pix padrão BCB) atrás da porta `PaymentProvider`, com cobrança, consulta, webhook, devolução e a fonte de transações da conciliação, coberto por testes de contrato com WireMock gravados a partir da documentação oficial. A homologação com credenciais reais é a E36 (H25).

**Por que agora:** é a primeira integração real de pagamento; o código não depende das credenciais, só a homologação.

**Dependências:** E02. Independente de E10, E11 e E35; conflito de edição na configuração de integrações.

**Escopo:** adaptador do Itaú (a criar em `payments/infrastructure/`) para `PixChargeProvider`, `RefundProvider` e `TransactionSource`; autenticação OAuth2 (client credentials) com certificado de cliente mTLS; autenticador próprio do webhook conforme o que o Itaú envia (H3: o corpo segue só como aviso, e a confirmação vem da consulta); mapeamento de erros; configuração por variáveis de ambiente e Docker secret; ambiente (sandbox ou produção) escolhido na configuração; mapeamento do extrato do Itaú para a conciliação por CSV (E05), se a fonte pela porta não bastar.

**Fora de escopo:** a homologação com credenciais reais (E36); cobrança com vencimento (`cobv`), fora da v1 (H11 b, decidida pelo usuário em 2026-12-03); troca de PSP no futuro (a porta já permite).

**Critérios de aceite:**

- [ ] Testes de contrato com WireMock, a partir da documentação oficial do Itaú, cobrem cobrança, consulta, webhook, devolução, listagem de Pix recebidos e os erros documentados.
- [ ] Todo erro do PSP vira falha ou retry, nunca sucesso; resposta fora do esperado falha fechado (`UNKNOWN_OUTCOME`), como na matriz `docs/payments/provider-port-matrix.md`.
- [ ] O webhook real é recusado sem a credencial ou a prova de origem que o adaptador define, e nunca confirma pagamento pelo corpo (H3).
- [ ] Credenciais, certificado e chave só por variável de ambiente ou secret; nada no repositório; documentado em `docs/platform/ambiente-e-build.md` e em `docs/operacao/implantacao.md`.
- [ ] A matriz `docs/payments/provider-port-matrix.md` ganha a coluna do Itaú.
- [ ] Build e testes oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:**

- D1 decidida pelo usuário em 2026-12-03 (Itaú). Leia o portal de desenvolvedores do Itaú (API Pix) antes do plano: escopos, formato do certificado, webhook (cabeçalho, mTLS ou outro esquema) e limites de consulta. Se o webhook do Itaú exigir mTLS no nosso endpoint, a terminação TLS é do Caddy (D20): decida no plano entre validar o certificado do Itaú no proxy só nessa rota ou desligar o webhook e confirmar só por polling, que já funciona (RNF-02); é decisão de arquitetura, para o usuário.
- O certificado mTLS vai como Docker secret, documentado no `README.md` e no procedimento de implantação.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Documentação do PSP divergente do comportamento real: os testes de contrato partem da documentação, e a E36 confere em homologação e corrige o adaptador.

**Evidências e handoff:**

- Plano (2026-12-04, sessão `/dev:etapa`; decisões do usuário na abertura: **webhook do Itaú desligado, confirmação só por polling**, e **contrato pelo padrão do BCB** porque o portal do Itaú não abriu daqui, com os pontos a conferir anotados para a E36):
  - Fonte: `bacen/pix-api` `openapi.yaml` 2.11.0-rc1 (o callback `{webhookUrl}/pix` é "protegido por uma camada de autenticação mTLS"; erros RFC 7807 com `type` `…/error/CobNaoEncontrado`, `PixDevolucaoNaoEncontrada`), e o que é público do Itaú: token `https://sts.itau.com.br/api/oauth/token` por `client_credentials` com mTLS, API em `…/pix_recebimentos/v2`.
  - **Fatia 1 — Itaú só por polling** (`payments`): `IntegratedPaymentProvider.acceptsWebhook` (padrão `true`); `POST …/settings/webhook-secret` de provedor sem webhook = `422 PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED`; o boot recusa `pix-provider` sem webhook com `zeny.payments.pix.polling-enabled=false`; o piso da cadência Pix (hoje 30 s fixos em `PixChargeChecks` e `PaymentPixCharges`) vira `zeny.payments.pix.checks.min-delay` (5 s a 5 min, padrão 30 s). Testes: settings API (422), boot (`PaymentProviders`), cadência com o piso configurado.
  - **Fatia 2 — fio BCB comum**: mover de `fake/FakePspWire.kt` para `infrastructure/wire/` o que é da API Pix do BCB e do registro (corpos, `chargeOf`, `refundOf`, `pixPageOf`, `requestUri`, `failureOf`, `CallRecorder`), sem mudar comportamento; os testes do `FAKE_PSP` seguem verdes.
  - **Fatia 3 — adaptador `ITAU`** (`infrastructure/itau/`): `ItauPixProvider` (`PixChargeProvider`, `RefundProvider`, `TransactionSource`, `allowsProduction`, `acceptsWebhook = false`); `ItauTokens` (OAuth2 `client_credentials` por formulário, cache até `expires_in` menos margem, descartado no `401`); mTLS pelo SSL bundle do Spring (`zeny.payments.itau.ssl-bundle`, PEM ou PKCS12 de Docker secret; sem o bundle, `NOT_CONFIGURED` sem chamar nada); `java.net.http` com prazo por chamada, para token + chamada caberem em `connect-timeout + read-timeout` (§12.2); `NOT_FOUND` só com o `type` do BCB (`404` sem ele = `SERVER_ERROR`); URLs de token por ambiente e `https` exigido em `PRODUCTION` no boot; uma linha do registro por chamada, inclusive `token`.
  - Testes de contrato `ItauPix*WireTest` com WireMock em HTTPS exigindo certificado de cliente (keystores gerados no teste pelo `keytool` do JDK): token e cache, `PUT`/`GET /cob`, `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, `GET /pix` paginado, os erros (`400`, `401` com descarte do token, `403`, `404` com e sem prova, `429`, `5xx`, timeout de escrita = `UNKNOWN_OUTCOME`, resposta que não casa ou acima de 1 MiB), sem certificado = `UNAVAILABLE` e sem bundle = `NOT_CONFIGURED`. Webhook: `ITAU` sem segredo = `401`, e o `422` da fatia 1.
  - Docs: coluna do Itaú na matriz, `payments.md` (como acrescentar provedor, mTLS), ARCHITECTURE §12, `ambiente-e-build.md`, `implantacao.md` (secret do certificado), `application.yaml`; ADR 0028 (certificado de cliente por SSL bundle; webhook com mTLS fica fora até a E36 mostrar que o polling não basta).
  - Riscos: o Itaú divergir do BCB (escopos, `x-itau-apikey`, URL da sandbox, formato dos erros, expurgo de cobrança): ficam anotados no adaptador e na matriz para a E36. Extrato CSV do Itaú: não entra, a porta `GET /pix` basta.
- Commits: `cb1541cd` (plano), `b6742019` (piso `pix.min-check-delay`), `f1ed88df` (fio BCB comum em `infrastructure/wire/`), `c78a8a2d` (adaptador `ITAU`, recusas sem webhook, docs, ADR 0028). Gate verde no HEAD (`build` na 2ª rodada; a 1ª caiu por ambiente: o hook `Stop` do plugin `dev` rodou a verificação rápida no mesmo worktree durante o gate e apagou `build/test-results`; `check-api-breaking` sem `ERR`); `checa_testes` limpo.
- Revisão final (`dev:revisor`): aprovado com notas, 0 Crítico/Importante, 6 Menores registrados: laço de `transactions` sem teste das travas `MAX_PAGES` e `read-deadline`; trava "sem webhook exige polling" só olha o `pix-provider` atual (ITAU com pendentes depois de trocar de PSP e desligar o polling); token sem coalescência (rajada no STS quando vence); `x-itau-apikey`/`x-itau-correlationID` não enviados (E36); `https` só exigido na URL de token de produção; o KDoc de `IntegratedPaymentProvider` diz "sempre `401`" no webhook do ITAU, mas o segredo de outro provedor dá `403` (sem efeito; `payments.md` já corrigido).
- Critérios verificados: contrato WireMock com mTLS e token para cobrança, consulta, devolução, Pix recebidos e erros (`ItauPixWireTest`, 15); falha nunca vira sucesso e resposta inesperada é `UNKNOWN_OUTCOME` (tabela de status, prazos); webhook do ITAU recusado e nunca confirma (`PixWebhookSecretApiTest`, `PaymentProvidersSelectionTest`); certificado só por SSL bundle/Docker secret, documentado em `ambiente-e-build.md`, `implantacao.md` e `README.md`; coluna `ITAU` na matriz; build e testes oficiais verdes.
- Dívida: as 4 primeiras notas do revisor, para a E36 ou a etapa que levar o Pix à produção; liberar `ZENY_PAYMENTS_*` no `preflight.sh` nessa etapa.
- Decisões para o usuário (tomadas na abertura, 2026-12-04, ADR 0028): webhook do Itaú desligado, confirmação só por polling (10 s); contrato pelo padrão BCB, conferência na E36. Sugestão: o hook `Stop` do plugin `dev` deveria pular quando há gate em andamento no worktree.
- Notas para a próxima etapa: E36 confere escopos, cabeçalhos `x-itau-*`, URLs da sandbox, `type` do `404`, idempotência do 2º `PUT /cob`, `endToEndId`/`rtrId`, expurgo e limite de consultas (matriz, "O Itaú"). Novo provedor com mTLS segue o SSL bundle; sem webhook, `acceptsWebhook = false`.

---

## E10 — Adaptador do Smart POS Mercado Pago Point — #pendente

**Objetivo:** implementar o adaptador do adquirente escolhido (D2: **Mercado Pago Point**, modo **Smart POS**, API Orders em nuvem) atrás da porta `TerminalProvider`, com venda, pré-autorização com captura manual, captura, liberação, cancelamento, estorno, busca por referência e a fonte de transações da conciliação, coberto por testes de contrato com WireMock. A homologação com o terminal real é a E37 (H25).

**Por que agora:** caução e PDV dependem dele em produção; o código não depende das credenciais, só a homologação.

**Dependências:** E03, E18 e E19 (H13), E22 (H17), E23 e E24 (H18), E25 (H19), E26 (H20). Independente de E09, E11 e E35; conflito de edição na configuração de integrações.

**Escopo:** adaptador da API Orders do Mercado Pago (a criar em `payments/infrastructure/`) para todas as operações de `TerminalProvider` e para `TransactionSource` (`/v1/payments/search`); webhook do terminal com o autenticador próprio do adaptador (H3); `X-Idempotency-Key` em toda escrita; pré-autorização com `processing_mode=manual` e captura por `POST /v1/orders/{id}/capture` (total ou uma única parcial); validade real da pré-autorização para a renovação (E04, E28); configuração por variáveis de ambiente.

**Fora de escopo:** a homologação com terminal e credenciais reais (E37); TEF (o reporte do cliente continua disponível, mas nenhum cliente vai integrar biblioteca TEF: Q-13); tokenização para garantia pelo Mercado Pago, se a API do Point não a oferecer (registre no handoff e decida com o usuário).

**Critérios de aceite:**

- [ ] Testes de contrato cobrem as operações e os erros documentados da API Orders do Point, inclusive `409` de idempotência repetida, cancelamento fora de `created`/`at_terminal` e captura acima do autorizado.
- [ ] A segunda captura parcial na mesma order é recusada antes de ir ao adquirente, com `code` estável (a API não aceita mais de uma).
- [ ] Antecedência de renovação da pré-autorização configurada conforme o prazo documentado do adquirente e dentro de `CardPreAuthorization.MAX_VALIDITY`.
- [ ] Nenhum dado de cartão além de token, bandeira e 4 últimos chega ao servidor; nenhum segredo no repositório.
- [ ] A matriz `docs/payments/provider-port-matrix.md` sai de "a E10 confere" para o comportamento documentado do Point em cada linha.
- [ ] Build e testes oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:**

- D2 decidida pelo usuário em 2026-12-03. Conferido em 2026-12-03: a referência do Point documenta `POST /v1/orders/{order_id}/capture`, com captura parcial única e valor até o autorizado; o modo de captura manual precisa ser **ativado pela equipe comercial do Mercado Pago** e vale só para terminais em modo PDV, e a expiração da order nesse modo fica entre `PT30S` e `PT3M` (tempo no terminal, não da retenção no cartão: confira o prazo da retenção). A Checkout API online diz que só captura o valor integral: confirme com o comercial qual regra vale para a conta do hotel.
- A caução manual do M3 limita a validade a 90 dias (`CardPreAuthorization.MAX_VALIDITY`): o prazo real precisa caber nela e na antecedência de renovação da E04.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Captura manual não ativada na conta: a caução por cartão fica sem caminho real; a caução Pix (E27) e a manual seguem como alternativa, e o usuário pede a ativação antes da E37.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E11 — Adaptador da NFS-e no Emissor Nacional — #pendente

**Objetivo:** implementar o adaptador da NFS-e atrás da porta `FiscalProvider`, emitindo direto na API do Emissor Nacional (Sefin Nacional/ADN), sem middleware (D3, ADR 0027): DPS em XML assinada com o certificado A1 do hotel, envio, consulta, cancelamento e obtenção da DANFSe, coberto por testes de contrato com WireMock. A homologação (produção restrita) é a E38 (H25).

**Por que agora:** a NFS-e da hospedagem é o grosso do faturamento; o código não depende do certificado, só a homologação.

**Dependências:** E08. Independente de E09, E10 e E35; conflito de edição na configuração de integrações.

**Escopo:** adaptador (a criar em `fiscal/infrastructure/`) com a montagem da DPS a partir do `FiscalDocument` e dos perfis fiscais (IBS/CBS conforme RF-FIS-04), assinatura XML com o A1, compactação GZip e base64, envio em JSON, consulta, cancelamento (evento) e DANFSe; mapeamento das rejeições para o fluxo de correção e reenvio da E06; certificado A1 e senha fora do repositório (cifrados em campo ou Docker secret); ambiente (produção restrita ou produção) na configuração.

**Fora de escopo:** a homologação (E38); a NFC-e (E35); perfis fiscais iniciais do hotel, que dependem do regime (Q-02, em aberto com o contador) e são configurados na E38.

**Critérios de aceite:**

- [ ] Testes de contrato com WireMock, a partir dos manuais oficiais do Emissor Nacional, cobrem envio, consulta, cancelamento, DANFSe e as rejeições documentadas.
- [ ] A DPS gerada valida contra o XSD oficial na versão vigente, e a assinatura confere com um certificado de teste.
- [ ] Reenvio depois de timeout não gera segunda NFS-e (consulta pela identificação da DPS antes de repetir).
- [ ] Nenhum certificado, senha ou chave no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:**

- ADR 0027 e H7. Município: Governador Valadares/MG (Q-03), com adoção anunciada do Emissor Nacional: confirme na tabela oficial de municípios conveniados do `gov.br/nfse` antes do plano; se não aderiu, pare e leve ao usuário.
- Biblioteca de assinatura XML (se precisar de uma além do JDK) entra pelo catálogo, com lockfiles regravados e sem High ou Critical novo no scanner.
- A regra única de arredondamento é `Money.round` (`Money.ROUNDING_MODE`, hoje `HALF_EVEN`): se as regras de validação do Emissor Nacional (RN-02) exigirem mudá-la, a mudança é transversal e vale como decisão do usuário.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Mudanças de layout da reforma tributária (IBS/CBS): sem middleware, ficam com este adaptador (ADR 0027); XSD versionado no repositório e revisão anual com o contador.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E35 — Adaptador da NFC-e na SEFAZ-MG — #pendente

**Objetivo:** implementar o adaptador da NFC-e (modelo 65, layout 4.00) atrás da porta `FiscalProvider`, emitindo direto nos webservices da SEFAZ-MG, sem middleware (D3, ADR 0027), com QR Code pelo CSC, contingência offline, consulta, cancelamento e DANFE NFC-e, coberto por testes de contrato com WireMock. A homologação é a E38 (H25).

**Por que agora:** o PDV (M8) e a NFC-e agrupada no check-out (E08, Q-04) dependem dele em produção.

**Dependências:** E08. Independente de E09, E10 e E11; conflito de edição na configuração de integrações.

**Escopo:** adaptador (a criar em `fiscal/infrastructure/`) sobre uma biblioteca Java de código aberto (Java-NFe ou equivalente, escolhida no plano pela licença, pela manutenção e pelo suporte à SEFAZ-MG e ao IBS/CBS); autorização, consulta, cancelamento e inutilização de numeração; QR Code com o CSC; contingência offline (emissão em contingência e transmissão no prazo legal pela fila da E06); DANFE NFC-e entregue ao `printing` (ESC/POS) e guardado em `files`; certificado A1, senha e CSC fora do repositório.

**Fora de escopo:** a homologação (E38); o credenciamento do hotel como emissor no SIARE e a geração do CSC (responsabilidade do hotel).

**Critérios de aceite:**

- [ ] Testes de contrato com WireMock cobrem autorização, consulta, cancelamento, inutilização e as rejeições documentadas da SEFAZ-MG.
- [ ] O XML gerado valida contra o XSD do layout vigente, e o QR Code segue a versão exigida pela SEFAZ-MG.
- [ ] Com a SEFAZ indisponível, a NFC-e sai em contingência e é transmitida quando ela volta, sem duplicar numeração (teste).
- [ ] A biblioteca entra pelo catálogo, com lockfiles regravados e sem High ou Critical novo no scanner.
- [ ] Nenhum certificado, senha, CSC ou chave no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:**

- ADR 0027 e H7. A etapa pode passar de 3 fatias (biblioteca e montagem; contingência; impressão e cancelamento): reconte no plano e divida se precisar, como na H9 à H24.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Biblioteca de código aberto parada ou sem suporte a uma nota técnica nova: encapsulada no adaptador, trocável sem mudar o domínio; um middleware pago continua possível como mais um adaptador (ADR 0027).

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E36 — Homologação do Pix no Itaú — #bloqueada

**Objetivo:** executar o roteiro de homologação do adaptador da E09 com as credenciais de sandbox do Itaú e corrigir o que divergir da documentação.

**Por que agora:** fecha o critério de Pix da definição global de pronto.

**Dependências:** E09.

**Escopo:** configuração das credenciais e do certificado no ambiente de homologação; roteiro: cobrança criada, pagamento confirmado por webhook e por polling e refletido na conta, devolução concluída, conciliação do período sem divergência; correções no adaptador.

**Fora de escopo:** funcionalidade nova.

**Critérios de aceite:**

- [ ] Roteiro de homologação executado, com evidências no handoff (IDs de transação de homologação, sem dados pessoais).
- [ ] Testes de contrato atualizados com o que a homologação mostrou de diferente da documentação.
- [ ] Credenciais e certificados só por variável de ambiente ou secret; nada no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- Roteiro de homologação → evidências registradas.
- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:** H25.

**Bloqueios:**

- **Causa:** não há credenciais de sandbox do Itaú (client id, secret e certificado).
- **Evidência:** entrevista de decisões de 2026-12-03: o PSP foi escolhido (D1), mas as credenciais não foram entregues.
- **Impacto:** impede o critério de Pix da definição global de pronto e, por consequência, o gate E12.
- **Ação de desbloqueio:** o usuário habilita a API Pix na conta PJ do Itaú, obtém as credenciais de sandbox e as entrega fora do repositório; trocar a tag desta etapa para `#pendente` (índice e título).

**Riscos e mitigação:**

- Sandbox indisponível ou divergente da produção: registrar as tentativas e repetir em outro horário.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E37 — Homologação do Smart POS no Mercado Pago — #bloqueada

**Objetivo:** executar o roteiro de homologação do adaptador da E10 com as credenciais de teste do Mercado Pago e um terminal Point em modo PDV, e corrigir o que divergir da documentação.

**Por que agora:** fecha os critérios de cartão e de caução da definição global de pronto.

**Dependências:** E10.

**Escopo:** credenciais e terminal no ambiente de teste; roteiro: venda, pré-autorização, captura parcial com a sobra liberada, liberação sem captura, cancelamento, estorno, extrato do adquirente importado na conciliação sem divergência; validade real da pré-autorização registrada para a renovação (E28); correções no adaptador.

**Fora de escopo:** funcionalidade nova.

**Critérios de aceite:**

- [ ] Roteiro de homologação executado, com evidências no handoff.
- [ ] Extrato do adquirente importado na conciliação da E05 sem divergência para as transações de homologação.
- [ ] Antecedência de renovação ajustada à validade real observada.
- [ ] Nenhum dado de cartão além de token, bandeira e 4 últimos nos logs; build e testes oficiais passam.

**Validação obrigatória:**

- Roteiro de homologação → evidências registradas.
- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:** H25.

**Bloqueios:**

- **Causa:** não há credenciais de teste do Mercado Pago nem terminal Point em modo PDV com a captura manual ativada.
- **Evidência:** entrevista de decisões de 2026-12-03: o adquirente e o modo foram escolhidos (D2), mas nada foi entregue; a captura manual depende de ativação comercial (nota da E10).
- **Impacto:** impede os critérios de cartão e de caução da definição global de pronto e, por consequência, o gate E12.
- **Ação de desbloqueio:** o usuário obtém as credenciais de teste, um terminal Point em modo PDV e a ativação comercial da captura manual, entregues fora do repositório; trocar a tag desta etapa para `#pendente` (índice e título).

**Riscos e mitigação:**

- Captura manual negada pelo adquirente: levar ao usuário a escolha entre outro adquirente Smart POS e a caução só por Pix ou manual.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E38 — Homologação fiscal: NFS-e Nacional e NFC-e SEFAZ-MG — #bloqueada

**Objetivo:** homologar a NFS-e (E11) na produção restrita do Emissor Nacional e a NFC-e (E35) na homologação da SEFAZ-MG, com os perfis fiscais iniciais do hotel, e validar o arredondamento (RN-02).

**Por que agora:** fecha o critério fiscal da definição global de pronto.

**Dependências:** E11 e E35.

**Escopo:** certificado A1 e CSC de homologação configurados; perfis fiscais iniciais conforme o regime (Q-02) e o município (Q-03); roteiro: NFS-e da hospedagem autorizada, NFC-e de A&B autorizada, uma rejeição corrigida e reenviada até autorizar, um cancelamento de cada, uma NFC-e em contingência transmitida depois; totais do servidor conferidos com os da validação oficial; correções nos adaptadores.

**Fora de escopo:** funcionalidade nova; certificados e cadastros na prefeitura e na SEFAZ (responsabilidade do hotel).

**Critérios de aceite:**

- [ ] Roteiro de homologação executado, com evidências no handoff (números e chaves de homologação).
- [ ] Os totais calculados pelo servidor batem com as regras de validação oficiais nas notas de homologação; a regra de arredondamento está registrada.
- [ ] Perfis fiscais iniciais do hotel configurados conforme o regime confirmado pelo contador, e a Q-04 validada com ele.
- [ ] Nenhuma credencial ou certificado no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- Roteiro de homologação → evidências registradas.
- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** sim

**Notas para o plano:** H25, H7 e ADR 0027.

**Bloqueios:**

- **Causa:** faltam o certificado A1 do hotel, o credenciamento como emissor de NFC-e no SIARE (com o CSC de homologação), a confirmação do regime tributário pelo contador (Q-02) e a confirmação da adesão de Governador Valadares ao Emissor Nacional (Q-03).
- **Evidência:** entrevista de decisões de 2026-12-03: emissão direta escolhida (D3, ADR 0027); regime "a confirmar com o contador".
- **Impacto:** impede o critério fiscal da definição global de pronto e, por consequência, o gate E12.
- **Ação de desbloqueio:** o hotel adquire o certificado A1, faz o credenciamento no SIARE e gera o CSC, e o usuário confirma o regime e o ISS com o contador; registrar em D3 e trocar a tag desta etapa para `#pendente` (índice e título).

**Riscos e mitigação:**

- Regras de IBS/CBS mudando em 2027 para o Simples (RF-FIS-04): perfis configuráveis e revisão anual com o contador.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E12 — Gate do marco M7 — #pendente

**Objetivo:** confirmar, a partir de uma cópia limpa do repositório, que toda a definição global de pronto do M7 é atendida, incluindo os roteiros de homologação com os fornecedores reais.

**Por que agora:** é o critério de conclusão do marco; o gate final de M8 (inauguração) exige este gate concluído.

**Dependências:** E04, E05, E13, E20 (H14 d), E29 (H22), E30, E31, E32 e E33 (H23), E34 (H24), E39 e E40 (H27), E41 (H28), E36, E37 e E38 (H25; cobrem E09, E10, E11 e E35; as demais cobrem transitivamente o resto).

**Escopo:**

- Rodar build, testes, verificação de módulos e do contrato numa cópia limpa.
- Cenário ponta a ponta em homologação: reserva com sinal por Pix, check-in com caução por cartão, consumo lançado no quarto, check-out com captura parcial, NFS-e e NFC-e autorizadas, conciliação sem divergências.
- Conferir cada item da definição global de pronto com evidência.
- Atualizar `docs/roadmaps/README.md` registrando a conclusão do M7 no histórico de revisões.

**Fora de escopo:** funcionalidade nova. Problemas voltam para a etapa de origem (reabrir com `#em-andamento` e registrar no handoff dela), salvo ajustes triviais de documentação.

**Critérios de aceite:**

- [ ] Todos os itens da "Definição global de pronto" estão marcados, cada um com evidência numa cópia limpa ou em homologação.
- [ ] O cenário ponta a ponta foi executado com os adaptadores reais, sem divergências na conciliação.
- [ ] Logs da homologação não contêm dado de cartão nem dados pessoais em claro.
- [ ] `docs/roadmaps/README.md` registra a conclusão do M7 no histórico de revisões.

**Validação obrigatória:**

- Comandos oficiais de build, teste e verificação do contrato numa cópia limpa → sucesso.
- Cenário ponta a ponta em homologação → evidências registradas.

**Revisão humana:** sim

**Notas para o plano:**

- Os gates do M3 e do M4 conferiram tudo numa cópia limpa (`git archive`, Gradle baixado do zero, `--no-daemon --no-build-cache`), com um roteiro `curl` num `docker compose` isolado e o cenário do marco também como teste de integração na raiz do pacote de testes (`MilestoneM3EndToEndTest`, `MilestoneM4EndToEndTest`); siga o mesmo padrão, além do cenário real em homologação.
- **Do gate do M6 (handoff da M6 E12):** o roteiro do compose é um `docker/gate/m7-roteiro.sh` sobre a `lib-roteiro.sh`, com a sua lista `WARN_ALLOWED` e o `run-gate.sh … m7` (o `run-gate.sh` hoje só aceita `m5` e `m6`); o teste do marco segue o `MilestoneM6EndToEndTest` (raiz do pacote de testes, `@EndOfDayIntegrationTest` se o cenário roda o fechamento com a renovação, operadores pelos modelos de role, provedores falsos em WireMock e relógio devolvido no `finally`). Os roteiros do M5 e do M6 rodam de novo, porque compartilham a biblioteca. Os gates nesta máquina levam até 54 min: `timeout 3600` e o resolvedor ajustado (ver "Base técnica herdada do M6").
- A captura de atualização do brain do gate registra o M7 concluído em `ZenyHotelManager - Estado por marco`.

**Bloqueios:** Nenhum bloqueio conhecido. Esta etapa só fica disponível depois que as homologações E36, E37 e E38 forem desbloqueadas e concluídas.

**Riscos e mitigação:**

- Indisponibilidade dos ambientes de homologação dos fornecedores: repetir o cenário em outro horário e registrar as tentativas.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## Histórico de revisões

- 2026-10-13 — roadmap criado.
- 2026-10-13 — aplicadas as decisões da entrevista SPEC × ARCHITECTURE (regra por camadas na ARCHITECTURE §3.1): H5 (`fiscal` → `files`) passa a fato; alertas de rejeição fiscal e falha de integração (RF-NOT-01) saem do módulo que detecta o problema via `notifications`; E06, E07 e E04 ajustados (escopo, prompt e critérios).
- 2026-10-22 — migrado para o formato da skill development-roadmap com superpowers (branch `roadmap/m7-pagamentos-fiscal`, protocolo e prompt de execução únicos, etapas sem prompt e estratégia) e para o Second Brain (notas de tema no lugar das seções do CLAUDE.md, captura de atualização por etapa); decisão do usuário.
- 2026-10-27 — protocolo de execução migrado para as souls do Second Brain: a sessão roda como `orquestrador-etapa` (`claude --agent orquestrador-etapa`), e as tarefas passam por `desenvolvedor` → `testador` → verificação mecânica dos testes → `revisor-seguranca`; a captura do brain é publicada pelo `brain-escriba`. Sem fallback para os prompts padrão do superpowers nem para `executing-plans`. Nenhuma etapa, tag, evidência ou handoff mudou.
- 2026-10-29 — protocolo de execução alinhado ao template atual da skill `development-roadmap`: o orquestrador passou de `orquestrador-etapa` para `orquestrador` (`claude --agent orquestrador`), entrou o papel "Revisor de plano" (`revisor-arquitetura`, pré-condição das souls e passo 1 do prompt) e o passo "Plano" diz que o plano passa pela revisão de arquitetura do orquestrador antes de executar. Só "Como usar", "Protocolo de execução" e "Prompt de execução" mudaram; etapas, handoffs e entradas anteriores do histórico seguem como estavam.
- 2026-11-06 — revisão de arquitetura (`docs/superpowers/specs/2026-11-06-revisao-arquitetura-roadmaps-design.md`). Protocolo e prompt alinhados ao template de 2026-11-05. H2 e H3 reescritas pelo que o M5 provou: não existe mecanismo genérico de falha, e o alerta é chamada direta a `notifications`; a saúde é status e métricas, sem `HealthIndicator`; webhook não tem padrão pronto. Novas restrições: resultado incerto, credenciais, registro de integração, saúde e contrato. A tensão sobre `payments` → `notifications` foi resolvida pela tabela §3.1. E01 e E06 ganharam a matriz da porta como critério; E02 e o gate E12 passaram a ter revisão humana. Depois da revisão do `revisor-arquitetura`: E06 depende da E02, e notas rejeitadas entram nas pendências do fechamento (E08). Nenhuma etapa nova, renumerada ou com tag alterada.
- 2026-11-21 — sincronizado com o código depois do gate do M6 (`main` em `8450920`) pelo `arquiteto` (skill `development-roadmap`, modo atualização; regra 2 de `docs/roadmaps/README.md`). Pré-requisito marcado como atendido. "Contexto confirmado" ganhou a "Base técnica herdada do M6", conferida no código: as 11 etapas do fechamento, com a `card-pre-authorizations` (600) `NOT_APPLICABLE` à espera da renovação e a exceção da 950 no KDoc do contrato de etapa; a `ReportingApi` com as três operações; `FilesApi.store` e `FilePurpose.serverOnly`; a trava da data operacional (RF-FEC-05); a entrada estrita e o `409 CONCURRENT_UPDATE`; o gate em `docker/gate/` (`lib-roteiro.sh`, `run-gate.sh … [m5|m6]`, `WARN_ALLOWED` por roteiro, `MilestoneM6EndToEndTest`); a última migração `V2026_11_20_1002`; e as arestas da §3.1 que o M7 usa e o código ainda não tem. Caminhos do `payments` corrigidos para os reais. H1 e H2 reconfirmadas. **H8 decidida pelo usuário** (entrevista desta sincronização, pelas opções recomendadas): etapa nova **E13** (métricas do fechamento no primeiro boot e Menores dos roteiros do gate), no bloco novo "Manutenção herdada do M6", antes da E01, e os advisories do `osv-scanner` anteriores ao M7 na M8 E17. A definição global de pronto ganhou o item da E13, e o gate E12 passou a depender dela. Notas novas em E01 e E06 (padrão das métricas da E13), E02 (trava da data e confirmação durante o fechamento), E04 (etapa 600 existente, `@EndOfDayIntegrationTest`, arestas `endofday → payments` e `frontdesk → payments`), E07 (`FilesApi.store` e finalidade `serverOnly` para XML e PDF), E08 (critério das notas rejeitadas reescrito pelo caminho da `ReportingApi.endOfDayPendingItems` e da etapa 950, sem ampliar a aresta) e E12 (padrão do gate do M6). O M7 passa a ter 13 etapas. Nenhuma etapa renumerada nem removida; tags existentes inalteradas.
- 2026-11-21 — **H9 decidida pelo usuário** (entrevista do orquestrador no primeiro lote do M7): a E01 foi dividida e o envio de pedidos ao provedor virou a etapa nova **E14** (entre a E01 e a E02; a E02 e a E03 passam a depender dela). Os critérios de retry, backoff, alerta e conciliação antes de repetir saíram da E01 para a E14, e a E02 ganhou no escopo os endpoints de `retry`/`dismiss`. Confirmado também o `FAKE_PSP` na imagem de produção com trava. O M7 passa a ter 14 etapas. Feito pelo orquestrador a pedido do usuário; nenhuma tag de etapa não executada mudou.
- 2026-11-23 (orquestrador, segundo lote): E01 e E14 `#concluida`; H10 decidida por delegação do usuário: a E02 foi dividida e a E15 criada (recebimento Pix na conta, turno H4, devolução com aprovação); a E04 passa a depender da E15; H4 passa a afetar a E15.
- 2026-11-23 (orquestrador, segundo lote): E02 `#concluida`, com a revisão humana delegada pelo usuário ao orquestrador (padrão do webhook registrado como decisão revisável); fim do lote E01, E14 e E02.
- 2026-11-24 (orquestrador, terceiro lote): H11 decidida por delegação do usuário: a E15 foi dividida e a E16 criada (devolução Pix integrada); a E04 passa a depender da E16; a `cobv` do sinal foi adiada para a E09 (nota no plano dela). O M7 passa a ter 16 etapas. Nenhuma tag de etapa não executada mudou.
- 2026-11-24 (orquestrador, terceiro lote): E15 `#concluida` (recebimento Pix na conta pelo pedido de recebimento neutro, turno da H4, "a alocar" e pendência do fechamento).
- 2026-11-24 (orquestrador, terceiro lote): H12 decidida por delegação do usuário: a E16 foi dividida (fica com a devolução no `payments`) e a E17 criada (reembolso integrado na conta, no `billing`); a E04 passa a depender da E17. O M7 passa a ter 17 etapas. Nenhuma tag de etapa não executada mudou.
- 2026-11-26 (orquestrador, terceiro lote): lote encerrado a pedido do usuário com a E16 `#em-andamento` (plano aprovado, Task 1 construída e não revisada, só na branch); merge local na `main` até a E15.
- 2026-11-26 (orquestrador, quarto lote): E16 e E17 `#concluida`; H13 decidida por delegação do usuário: a E03 foi dividida (fica com TEF, guarda de PAN e tokenização) e as etapas novas E18 (Smart POS) e E19 (pré-autorização, captura e cancelamento) criadas; a E04 passa a depender da E18 e da E19, a E05 da E18 e a E10 da E18 e da E19. O M7 passa a ter 19 etapas. Nenhuma tag de etapa não executada mudou.
- 2026-11-26 (orquestrador, quarto lote): **H14 decidida pelo usuário** (contrato TEF de duas fases com divergência; provedor `TEF` próprio com o adquirente gravado; reembolso manual de recebimento integrado só quando o provedor não devolve, regra que entra na E03); a tokenização saiu da E03 para a etapa nova E20 (H14 d), e o gate E12 passa a depender dela. O M7 passa a ter 20 etapas. Nenhuma tag de etapa não executada mudou.
- 2026-11-26 (orquestrador, quarto lote): H15 decidida por delegação do usuário: a guarda de PAN saiu da E03 para a etapa nova E21, antes dela; a E03 volta a `#pendente` até a E21 fechar. O M7 passa a ter 21 etapas. Nenhuma tag de etapa não executada mudou.
- 2026-11-27 (orquestrador, quarto lote): E21 `#concluida` (guarda de PAN nos DTOs e no log).
- 2026-11-27 (orquestrador, quarto lote): E03 `#concluida` (cartão TEF); fim do lote com E16, E17, E21 e E03 concluídas (limite de 4).
- 2026-11-28 — **preparação para a cadeia automática de lotes** (decisão do usuário; skill `development-roadmap`, modo atualização, nesta branch, com a E20 `#em-andamento`). Armadilha de migração no cabeçalho e nas notas da E20: a `main` já tem a `V2026_11_27_1800__create_fnrh_report_integration_status.sql` (M8 E19), que vai à produção em 03/12, e as migrações da E20 (`V2026_11_27_1600__create_card_tokens.sql` e `V2026_11_27_1700__require_no_end_actor_on_active_card_tokens.sql`) precisam ser renumeradas acima dela antes do merge, com a conferência no fechamento do lote. Restrição de produção desde 2026-12-03 (migração só aditiva ou em duas fases). Sincronização da regra 2 restrita à etapa em execução ("Como usar" e passo "Conferência"). Nenhuma etapa renumerada; tags, evidências e handoffs inalterados.
- 2026-11-29 (orquestrador, sexto lote, cadeia automática): E20 `#bloqueada` só pelo gate final, que caiu duas vezes por ambiente (token de cartão para garantia; construída e revisada, fora da `main`), retomada do ledger; migrações renumeradas para `V2026_11_29_1000`/`_1100` depois de integrar a `main` na branch; nenhuma tag de etapa não executada mudou.
- 2026-11-29 (orquestrador, sétimo lote, cadeia automática): E20 `#concluida` pela ação de desbloqueio (gate de novo no `ed112b7`, código igual ao `70a73de`, com o Docker Desktop iniciado: BUILD SUCCESSFUL, 5857 testes, 0 falhas); integrada na `main` no fim do lote. Próxima elegível: E19.
- 2026-11-29 (orquestrador, oitavo lote, cadeia automática): H18 decidida por delegação do usuário: a E19 foi dividida (fica com a pré-autorização e a captura no TEF, no `payments`) e as etapas novas E24 (cancelamento e estorno de cartão com aprovação) e E23 (pré-autorização e captura no Smart POS) foram criadas; a E04 e a E10 passam a depender delas. O M7 passa a ter 24 etapas. E19 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-11-29 (orquestrador, oitavo lote, cadeia automática): E19 `#concluida` (pré-autorização e captura de cartão no TEF, no `payments`); heap dos testes em 3g.
- 2026-11-30 (orquestrador, nono lote, cadeia automática): H19 decidida por delegação do usuário: a E24 foi dividida por modo (fica com o Smart POS) e a etapa nova E25 (estorno de cartão TEF com aprovação) criada; a E04 e a E10 passam a depender dela. O M7 passa a ter 25 etapas. E24 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-11-30 (orquestrador, nono lote, cadeia automática): E24 `#concluida` (cancelamento da order vencida e estorno de cartão Smart POS com aprovação).
- 2026-12-01 (orquestrador, décimo lote, cadeia automática): a E24, concluída no nono lote, integrada na `main` (`64ed501`) depois do gate do fechamento interrompido; E25 `#concluida` (estorno de cartão TEF com aprovação, reportado pelo cliente em duas fases). Nenhuma tag de etapa não executada mudou.
- 2026-12-01 (orquestrador, décimo primeiro lote, cadeia automática): H20 decidida por delegação do usuário: a E23 foi dividida (fica com a pré-autorização no Smart POS) e a etapa nova E26 (captura e liberação da pré-autorização no Smart POS) criada; a E04 e a E10 passam a depender dela. O M7 passa a ter 26 etapas. E23 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-12-01 (orquestrador, décimo primeiro lote, cadeia automática): E23 `#concluida` (pré-autorização no Smart POS, no `payments`).
- 2026-12-01 (orquestrador, décimo segundo lote, cadeia automática): E26 `#concluida` (captura e liberação da pré-autorização no Smart POS, no `payments`, e os pedidos com dono pré-autorização na API). Nenhuma tag de etapa não executada mudou.
- 2026-12-01 (orquestrador, décimo terceiro lote, cadeia automática): H21 decidida por delegação do usuário: a E04 foi dividida (fica com a caução por cartão integrada na conta) e as etapas novas E27 (caução no check-in e no check-out, e caução Pix) e E28 (renovação da caução no fechamento do dia) criadas; o gate E12 passa a depender delas. O M7 passa a ter 28 etapas. E04 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-12-01 (orquestrador, décimo terceiro lote, cadeia automática): E04 `#concluida` (caução por cartão integrada na conta, no `billing`). Nenhuma tag de etapa não executada mudou.
- 2026-12-02 (orquestrador, décimo quarto lote, cadeia automática): E27 `#concluida` (caução no check-in e no walk-in, acerto da caução antes do check-out e caução Pix com sugestão de devolução do excedente). Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (orquestrador, décimo quinto lote, cadeia automática): E28 `#concluida` com dívida (etapa 600 do fechamento aponta e avisa as cauções a vencer, sem renovar; critérios 1 e 2 ajustados). Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (orquestrador, décimo sexto lote, cadeia automática): H22 decidida por delegação do usuário: a E05 foi dividida (fica com o núcleo da conciliação) e a etapa nova E29 (resolução das intenções seguras e das divergências herdadas) criada `#pendente`; o gate E12 passa a depender dela. O M7 passa a ter 29 etapas. E05 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (orquestrador, décimo sexto lote, cadeia automática): E05 `#concluida` com dívida (núcleo da conciliação de pagamentos). Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (orquestrador, décimo sétimo lote, cadeia automática): H23 decidida por delegação do usuário: a E29 foi dividida (fica com as intenções seguras de venda `PENDING`) e as etapas novas E30 (pré-autorizações seguras e intenção confirmada sem pagamento na conta), E31 (divergências gravadas), E32 (pedidos parados) e E33 (corridas, `hold` e N+1) criadas `#pendente`; o gate E12 passa a depender delas. O M7 passa a ter 33 etapas. E29 `#em-andamento`. Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (orquestrador, décimo sétimo lote, cadeia automática): E29 `#concluida` com dívida (intenções seguras de venda Pix e Smart POS confirmadas com a prova da conciliação ou encerradas, com aprovação de superior). Nenhuma tag de etapa não executada mudou.
- 2026-12-03 (entrevista de decisões do usuário, fora de lote): D1 (Itaú), D2 (Smart POS Mercado Pago Point) e D3 (emissão fiscal direta, sem middleware, ADR 0027; município Governador Valadares/MG; regime a confirmar com o contador) decididas; H7 atualizada; H11 b confirmada (sem `cobv`); H25: E09, E10 e E11 passam de `#bloqueada` a `#pendente` como adaptadores com testes de contrato, e as etapas novas E35 (NFC-e na SEFAZ-MG, `#pendente`), E36, E37 e E38 (homologações, `#bloqueada` até as credenciais) criadas; o gate E12 passa a depender de E36 a E38. H26: decisões delegadas ratificadas em bloco. E06 ajustada aos destinos da ADR 0027 (porta pela API do Emissor Nacional e pela NFC-e; status por polling). O M7 passa a ter 38 etapas.
