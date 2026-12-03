# Roadmap — M8 Restaurante, distribuição e inauguração

> Arquivo: `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md` · branch de execução: `roadmap/m8-restaurante-distribuicao` · criado em 2026-10-13 · última revisão 2026-12-03
>
> Marco 8 de 11 · mapa dos marcos em [`docs/roadmaps/README.md`](README.md) · anterior: [M7 — Pagamentos integrados e fiscal](roadmap-m7-pagamentos-fiscal.md) · próximo: [M9 — Suprimentos](roadmap-m9-suprimentos.md)
>
> **Pré-requisito:** o gate do marco M7 (E12 de `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`) está `#concluida`. Exceção controlada: se o gate de M7 ainda estiver pendente **apenas** porque os adaptadores reais de fornecedores (M7 E09, E10, E11) esperam a SPEC Q-05, as etapas E01–E08, E10, E12 e E14–E20 deste marco podem começar com M7 E01–E08 `#concluida`, usando os adaptadores falsos (a E20 entrou em 2026-11-28, pelo mesmo motivo das E14–E19). O gate E13 deste marco exige o gate de M7 concluído e a homologação da FNRH (M5 E09). Para a inauguração de 03/12/2026 vale a exceção da seção "Recorte de inauguração (03/12/2026)", logo abaixo.

## Recorte de inauguração (03/12/2026)

Decisão de prazo do usuário em 2026-11-27: um hotel real começa a usar o sistema em **2026-12-03 (quinta)**. Este marco chega a essa data só com o necessário para a hospedagem operar em produção; as demais etapas continuam no roadmap, com as tags inalteradas, para depois da inauguração.

- **Ordem do recorte:** E10 (backup e restauração), E11 (ambiente de produção na VPS) e E19 (pendências da FNRH agrupadas), esta como terceira, se couber. As três ficaram `#concluida` na madrugada de 28/11.
- **Segunda leva antes de 03/12 (extensão de 2026-11-28):** como a primeira leva acabou antes do previsto, o recorte segue, nesta ordem, até a linha de corte:
  1. **E20 (correções da verificação de 28/11):** a verificação independente de 2026-11-28, sobre a `main` em `ab32050`, achou passos do procedimento de implantação que constroem a imagem a partir da árvore errada, a falta da seção de limpeza do banco depois do ensaio geral e uma etapa do fechamento do dia que falharia em toda nova tentativa com dado real (`idle_in_transaction_session_timeout`). Entra antes da E18 para que a E18 e a E14 partam do procedimento corrigido. Não tem dependência.
  2. **E18 (coleta e entrega de alertas):** com a produção na VPS, uma falha do backup ou do fechamento precisa chegar a uma pessoa, e hoje nenhum alerta é entregue (só há o monitor externo do host, a cargo do usuário). É elegível: depende só da E10 e da M6 E10, ambas `#concluida`. No recorte, a etapa também leva o destino de entrega ao override de produção (por variável do host) e atualiza o procedimento da E11 (`docs/operacao/implantacao.md`) e o `docs/operacao/checklist-inauguracao-minima.md`; o destino real continua sendo configurado pelo usuário na VPS.
  3. **E17 (cadeia de dependências pronta para produção):** a decisão M5 E14 (a) aceitou o `opentelemetry-api` com a GHSA-ccrj-gw8r-854m, alcançável sem autenticação, só até a operação real, que começa em 03/12.
  4. **E14 (migrações fora da `api`):** a `api`, exposta à rede, deixa de ter as credenciais do dono dos schemas. Conflita com o procedimento de implantação da E11, que supõe as migrações aplicadas pela `api` (`docs/operacao/implantacao.md`, `docker/compose.prod.yaml` e o pré-voo e o teste TLS em `docker/prod/` exigem `ZENY_DB_MIGRATION_*`); por isso a E14 atualiza esse procedimento e o checklist mínimo (ver a etapa). Entra antes da implantação, quando ainda não há dado real a preservar. Desde 2026-11-28 tem "Revisão humana: não" (as cadeias de lotes rodam sem o usuário): o procedimento de migração é revisado por ele antes de implantar (lista "Revisões antes de implantar" do `docs/roadmaps/README.md`).
  5. **E16 (expurgo dos dados sensíveis da FNRH):** fica por último, porque é irreversível. Desde 2026-11-28 tem "Revisão humana: não" (as cadeias de lotes rodam sem o usuário): o job nasce em modo simulação ou desligado em produção até o usuário ligá-lo, e ele revisa a simulação antes da primeira execução real (lista "Revisões antes de implantar" do `docs/roadmaps/README.md`). O prazo-limite de 2026-12-20 continua valendo (nota da decisão revisável na etapa).

  O que da segunda leva não estiver `#concluida` até a linha de corte fica para depois da inauguração, como o resto.

  **Estado em 2026-11-29:** a segunda leva está toda `#concluida` (E20, E18, E17, E14 e, por último, E16), e o recorte terminou. A tag `inauguracao-2026-12-03` foi criada no merge do lote da E16 na `main` (handoff da E16).

  **Tag movida em 2026-12-01** (orquestrador, lote sem etapa, cadeia automática; regra "Tag de inauguração móvel" do `docs/roadmaps/README.md`): de `1772346` para `db424c5` (merge da E19 do M7), o merge mais recente da `main` que cumpre as quatro condições. Passaram a entrar, do M7, a E20 (token de cartão para garantia, merge `1ee60bd`) e a E19 (pré-autorização e captura de cartão no TEF, merge `db424c5`). Conferido: (1) gate verde no código deste merge, idêntico ao `5d4e407` (`git diff 5d4e407 db424c5` só no roadmap do M7): `./gradlew build` BUILD SUCCESSFUL, 5924 testes, 0 falhas (handoff da M7 E19); (2) nenhuma etapa `#bloqueada` com código no que o merge leva (M7 E09–E11 bloqueadas sem código); (3) o procedimento da E11 continua valendo: as quatro migrações novas (`payments/V2026_11_29_1000` a `_1300`) só criam ou alteram tabelas e recebem DML pelo `ALTER DEFAULT PRIVILEGES` do schema, aplicadas pelo container de migração da E14, e as chaves novas do `application.yaml` (`tef.pre-authorization-validity`, `card-tokens.*`) têm padrão, sem variável nova de implantação; (4) os pagamentos integrados seguem desligados na VPS (`tef.enabled: false`, sem provedor, e o pré-voo recusa qualquer `ZENY_PAYMENTS_*`). Nenhum item novo em "Revisões antes de implantar". A base `inauguracao-2026-12-03-base` (`1772346`) não mudou.

  **Tag movida de novo em 2026-12-01** (orquestrador, segundo lote sem etapa do dia, cadeia automática; não havia etapa elegível: M7 E04–E08 seguem `#pendente`): de `db424c5` para `2f1b8bf` (merge da E23 do M7), o merge mais recente da `main` que cumpre as quatro condições. Passaram a entrar, do M7, a E24 (cancelamento e estorno de cartão Smart POS, merge `64ed501`), a E25 (estorno de cartão TEF, merge `f63bf43`) e a E23 (pré-autorização no Smart POS, merge `2f1b8bf`). Conferido: (1) gate verde no código deste merge: `git diff 9e9839e 2f1b8bf` só no roadmap do M7, e o `9e9839e` (que já contém o merge da E25) teve `./gradlew build` BUILD SUCCESSFUL, 6141 testes, 0 falhas, 0 ignorados (handoff da M7 E23); (2) nenhuma etapa `#bloqueada` com código no que o merge leva (E24, E25 e E23 `#concluida`, sem bloqueio; M7 E09–E11 bloqueadas sem código); (3) o procedimento da E11 continua valendo: as oito migrações novas do `payments` (`V2026_11_30_1000` a `V2026_12_01_1400`) só criam tabelas, colunas, índices e gatilhos, alargam `CHECK`s, relaxam um `NOT NULL`, trocam a função de gatilho do `provider_request` e fecham as tabelas novas a `UPDATE`/`DELETE` (append-only), sem apagar dado, aplicadas pelo container de migração da E14; a única chave nova do `application.yaml` (`smart-pos.pre-authorization-validity`, padrão `P7D`) tem padrão, e `docker/` e `docs/operacao/` não mudaram; (4) os pagamentos integrados seguem desligados na VPS (sem terminal Smart POS configurado, `tef.enabled: false`, e o pré-voo recusa qualquer `ZENY_PAYMENTS_*`). Nenhum item novo em "Revisões antes de implantar". A base `inauguracao-2026-12-03-base` (`1772346`) não mudou.
  **Lote sem etapa em 2026-12-03** (orquestrador, cadeia automática, depois da linha de corte): não há etapa elegível neste roadmap, porque o recorte terminou e a exceção do cabeçalho pede M7 E01–E08 `#concluida`, mas M7 E06, E07 e E08 seguem `#pendente` (E15, E01–E08 e E12 ficam esperando; E09 segue `#bloqueada` pela Q-05). Pela regra "Tag de inauguração móvel" do `docs/roadmaps/README.md`, a tag não anda depois da linha de corte (noite de 02/12): `inauguracao-2026-12-03` fica em `2f1b8bf`, e a base `inauguracao-2026-12-03-base` (`1772346`) não mudou. Os merges do M7 feitos antes da linha de corte e depois do `2f1b8bf` (E26 `e611b1c` e E04 `d0ca6ed` em 01/12, E27 `28e69a9` em 02/12) não levaram a tag, e os handoffs deles não dizem por quê; levá-los à build é decisão do usuário (por `hotfix/inauguracao` ou numa atualização posterior pelo procedimento da E11). O lote só atualizou a branch com a `main` (`1be4461`, merge da M7 E29, cujo código tem o gate verde em `9603b1e`: `./gradlew build` BUILD SUCCESSFUL, 6511 testes, 0 falhas) e integrou este registro.
- **Calendário:** de sáb 28/11 a qua 02/12, execução das etapas do recorte, uma por sessão, em paralelo com o front desktop; qui 03/12 até as 12:00, entrega da build (ver abaixo), sem etapa nova do recorte; a partir das 12:00 de qui 03/12, o usuário implanta na VPS, cadastra os dados reais pelas telas, valida no Windows com o roteiro de inauguração do front e faz o ensaio geral. O ritmo medido é de cerca de 3 h por etapa, e os lotes param por cota: o recorte é conservador de propósito.
- **Linha de corte:** o que não estiver `#concluida` até a noite de qua 02/12 sai do recorte e fica para depois da inauguração. O que dele for configuração vira carga pela etapa de carga inicial do front (M7 E17 do `ZenyHotelManager-DesktopFront`).
- **Entrega da build (qui 03/12, até as 12:00):** a tag `inauguracao-2026-12-03` (item seguinte), com o gate do projeto verde no commit dela, a imagem da `api` gerada a partir desse commit e o override de produção e o procedimento da E11 (com as atualizações das etapas da segunda leva concluídas), com a tag e o commit registrados no handoff da última etapa do recorte. Nenhuma etapa do recorte começa depois da linha de corte; as de fora dele podem seguir na cadeia de lotes, e as integradas antes da linha de corte entram na build pela tag móvel (item seguinte). Na manhã de 03/12, só se fecha e integra o lote do recorte em andamento, se houver, e se cria a tag, se ainda não existir.
- **Tag de inauguração (decisão do usuário em 2026-11-28):** a build de 03/12 sai da tag anotada local `inauguracao-2026-12-03`, não da `main`.
  - O orquestrador que fechar a última etapa do recorte (segunda leva incluída) cria a tag anotada no commit de merge dela na `main` (`git tag -a inauguracao-2026-12-03` com o hash do merge), sem push, e registra a tag e o commit no handoff da etapa. Se a linha de corte chegar antes, o recorte termina na última etapa dele integrada até ali, e o primeiro orquestrador deste roadmap que abrir sessão depois da linha de corte cria a tag no merge dela, antes de escolher etapa.
  - **Desde 2026-11-30 (decisão do usuário), a tag é móvel:** até a linha de corte, ela acompanha a `main` verde, pelas condições do `docs/roadmaps/README.md` ("Tag de inauguração móvel"), e a build de 29/11 fica na tag `inauguracao-2026-12-03-base` (`1772346`), como plano B. O que entrar na `main` depois da linha de corte (o resto deste marco, o M7 e os marcos seguintes) vai à VPS numa atualização posterior, pelo procedimento da E11 (`docs/operacao/implantacao.md`, "Atualização").
  - Correção para a build depois da linha de corte vai numa branch `hotfix/inauguracao` criada da tag: a correção é integrada nela com merge, a tag é movida para esse merge (`git tag -fa`), e a branch volta à `main` por merge. Sem push: push, nova build e deploy ficam com o usuário.
- **Exceção ao pré-requisito do cabeçalho:** o M7 parou com E04 a E08 (e a E19 do M7) pendentes e a E20 estacionada `#em-andamento` na branch `roadmap/m7-pagamentos-fiscal`, sem merge, por decisão de prazo. As etapas do recorte podem começar mesmo assim, porque não dependem de pagamento integrado nem do fiscal: em 03/12 o pagamento é só manual e a NFS-e é emitida no portal da prefeitura (E11). A exceção vale só para E10, E11 e E19 e, desde 2026-11-28, para as etapas da segunda leva (E20, E18, E17, E14 e E16), pelo mesmo motivo: nenhuma depende de pagamento integrado nem do fiscal (E18 depende só da E10 e da M6 E10; E20, E17, E14 e E16 não têm dependência dentro deste roadmap; a E20 só mexe na documentação de operação, na configuração do `prod` e nas transações do fechamento, e a E16 só consulta as submissões do `fnrh`, do M5). As demais etapas seguem o pré-requisito do cabeçalho.
- **Escolha:** enquanto o recorte tiver etapa não concluída, o passo "Escolha" do protocolo pega a primeira etapa elegível na ordem do recorte, não na do documento. Concluído o recorte (ou encerrado pela linha de corte), a "Escolha" volta à ordem do documento, e as demais etapas seguem o pré-requisito do cabeçalho, com a exceção dele mantida: E01–E08, E10, E12 e E14–E20 ficam elegíveis com M7 E01–E08 `#concluida`. Antes disso, não há etapa elegível neste roadmap, e o lote termina sem etapa.
- **Sincronização com o código (regra 2 do `docs/roadmaps/README.md`), em todo o marco:** fica restrita à etapa em execução e é feita na conferência dela: o planejador ajusta a etapa ao código e registra o ajuste no handoff, sem parar. Até 2026-11-28 valia só no recorte, e o resto do roadmap seria sincronizado depois da inauguração; desde então (decisão do usuário, cadeia automática de lotes), vale para todas as etapas deste marco, dentro e fora do recorte, sem sincronização do roadmap inteiro.
- **Produção antes do gate:** a partir de 03/12 há dado real. Toda etapa, deste e dos próximos marcos, passa a seguir a restrição de produção do README (migração só aditiva ou em duas fases, backup e procedimento de implantação antes de cada versão).
- **Fica para depois da inauguração:** restaurante E01 a E06; distribuição E07 a E09 (as reservas entram à mão na recepção, decisão do usuário: captação manual até o fornecedor de channel manager da Q-05); E12; o gate E13 completo; E15; e as etapas da segunda leva (E20, E18, E17, E14 e E16) que não estiverem `#concluida` até a linha de corte (a E16 com o prazo-limite de 2026-12-20, ver a etapa).

## Como usar

Inicie uma sessão limpa do Claude Code na raiz do repositório com `claude --agent orquestrador` e cole o "Prompt de execução". Ele executa 1 etapa (2, se você for ficar longe) na branch `roadmap/m8-restaurante-distribuicao`, cada uma planejada pelo plugin superpowers e executada pelas souls (subagentes do Second Brain), e para para revisão. No fim do lote, o orquestrador integra a branch na `main` com merge local e deixa pronto o `git push origin main`, que fica com você. Para não parar em cada pedido de permissão, libere antes os comandos de build/teste do projeto nas permissões do Claude Code (os comandos oficiais estão na tabela do `CLAUDE.md`; o Docker é necessário para os testes de integração).

**Este roadmap foi escrito antes do código existir.** A sincronização com o código (regra 2 de `docs/roadmaps/README.md`) fica restrita à etapa em execução, em todo o marco (decisão do usuário em 2026-11-28, seção do recorte): na conferência de cada etapa, o planejador confere caminhos, nomes de módulos, comandos e convenções registrados nos handoffs de M0–M7 e nas notas de tema do brain, ajusta a etapa ao código e registra o ajuste no handoff, sem parar.

Este marco tem quatro trilhas independentes: restaurante (E01–E06), distribuição (E07–E09), prontidão para operação real (E10, E14–E20) e implantação (E11). Num lote, as etapas rodam em sequência na mesma branch; a independência entre trilhas é só informativa.

## Objetivo

Deixar o hotel **pronto para inaugurar** (fim da Fase 2 da SPEC §9): restaurante e bar abertos ao público operando no PDV (cardápio, comandas, produção, fechamento com pagamento integrado e NFC-e, lançamento no quarto, café da manhã, taxa de serviço), distribuição pelo channel manager (ARI incremental e recebimento de reservas) e o ambiente de produção com backup testado, TLS e desempenho medido. O marco fecha com um gate ponta a ponta das Fases 0, 1 e 2.

## Contexto confirmado

- Revisão de arquitetura dos roadmaps: `docs/superpowers/specs/2026-11-06-revisao-arquitetura-roadmaps-design.md`.
- Requisitos do PDV: SPEC §5.19 (RF-PDV-01 a 06, 08 a 11; RF-PDV-07, ficha técnica, é do M9), RF-CTA-09 e RF-CTA-14 (§5.10, caixa e taxa de serviço), RN-10 (taxa de serviço), RN-12 (ações sensíveis).
- Requisitos de distribuição: SPEC §5.21 (RF-DIS-01 a 06).
- Requisitos não funcionais: RNF-01, RNF-02, RNF-04 (≤ 2 s em tempo real), RNF-06 (p95 < 300 ms com ~30 usuários), RNF-07 (backup, RPO ≤ 1h, RTO ≤ 4h, restauração testada), RNF-08 (TLS) — SPEC §7.
- Modelo de domínio: SPEC §8.2.15 (`Outlet`, `ProductionStation`, `MenuCategory`, `MenuItem`, `Modifier`, `DiningTable`, `Tab`, `TabItem`, `ProductionTicket`, `BreakfastAttendance`) e §8.2.17 (`ChannelConnection`, `Channel`, `RoomTypeMapping`, `RatePlanMapping`, `AriUpdate`, `InboundBookingMessage`, `ChannelManagerProvider`). Eventos `TabClosed`, `AvailabilityChanged`, `RatesChanged`, `RestrictionsChanged`: SPEC §8.3.
- Arquitetura: `pos` depende de `shared`, `hotel`, `staff`, `billing`, `payments`, `fiscal`, `inventory`, `reservations`, `printing`; `distribution` depende de `shared`, `rooms`, `rates`, `reservations` (ARCHITECTURE §3.1). Tempo real com tópicos `tabs` e `production` (§10). Integrações e modo pull (§12). Jobs (§13). Impressão (§14). Implantação, nuvem × local e backup (§15.1–15.3). Observabilidade (§16). Riscos Q-05/Q-06 (§18). Regra por camadas da §3.1: qualquer módulo pode chamar os serviços de plataforma (`files`, `notifications`, `printing`, `hotel`) e depender de camadas inferiores sem aprovação (ex.: `pos` → `rates`), desde que o grafo siga acíclico e a aresta nova seja acrescentada à tabela §3.1 na mesma mudança.
- Convenções herdadas (ler nos handoffs e nas notas de tema do brain): M0 (API, erros, `Money`, idempotência, outbox, ShedLock, Docker/compose com o serviço `backup` só em comentário, CI), M1 (autorização, limites, step-up, auditoria, `hotel`, `staff`), M2 (SSE, notificações), M3 (`billing`: contas, lançamentos, turnos de caixa, pontos de caixa), M4 (`rates`, `reservations`, disponibilidade), M5 (`printing`, padrão de integração da FNRH), M6 (relatórios operacionais), M7 (`payments` Pix e cartão, API de NFC-e em `fiscal`).
- Caminhos previstos (a criar, sob o pacote base `com.zeny.hotel`, hipótese herdada de M0): `pos/` e `distribution/` com `domain/`, `application/`, `infrastructure/`, `web/`; migrações nas pastas `pos` e `distribution` de `src/main/resources/db/migration/`; `docker/compose.yaml` e `docker/` para backup e proxy.
- Comandos de build, teste e lint: os oficiais da tabela do `CLAUDE.md` (definidos em M0 E01).
- Conhecimento do projeto no Second Brain: hub `ZenyHotelManager` e as notas de tema `ZenyHotelManager - Arquitetura e estrutura de módulos` (estrutura de módulo, `ModularityTest`, regra por camadas), `ZenyHotelManager - Schemas, migrações e views de relatório` (migrações, privilégios, *append-only*, views `report_*`), `ZenyHotelManager - Tipos do kernel` (`Money`, `Percent`, ids, cifragem), `ZenyHotelManager - Convenções de API` (controllers, erros, cursor, `ETag`, `Idempotency-Key`, contrato), `ZenyHotelManager - Segurança, autenticação e autorização` (permissões, `OWN`, limites, step-up, endpoints públicos), `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Tempo real (SSE)` (tópicos `tabs` e `production`), `ZenyHotelManager - Sincronização offline`, `ZenyHotelManager - Eventos e jobs` (outbox, listeners, ShedLock), `ZenyHotelManager - Testes de integração`, `ZenyHotelManager - Docker, observabilidade e CI` (compose, proxy, métricas e alertas), `ZenyHotelManager - Ambiente, banco, chaves e build` (papéis do banco, chaves e rotação, segredos), `ZenyHotelManager - Módulos hotel e staff`, `ZenyHotelManager - Módulo notifications`, `ZenyHotelManager - Módulo guests`, `ZenyHotelManager - Módulo billing (contas, roteamento e taxa de serviço)`, `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (inclui o `payments`), `ZenyHotelManager - Módulo rates`, `ZenyHotelManager - Módulo reservations (inventário, disponibilidade e reservas)`, `ZenyHotelManager - Módulo reservations (ciclo de vida, alocação, grupos e busca)`, `ZenyHotelManager - Hospedagem e recepção` e `ZenyHotelManager - Estado por marco`. Os módulos dos marcos M5 a M7 que ainda não têm nota de tema (`printing`, `fnrh`, `housekeeping`, `reporting`, `fiscal`, o `payments` integrado) são lidos nos handoffs desses marcos e nas capturas pendentes do projeto.

## Escopo

**Incluído:** pontos de venda, mesas, setores de produção e cardápio; comandas; produção com impressão e tela via SSE; fechamento com pagamento, divisão, taxa de serviço, desconto e NFC-e; consumo interno e cortesia; lançamento no quarto; café da manhã; relatórios do PDV e da taxa de serviço; distribuição com porta neutra, ARI incremental, ressincronização, recebimento de reservas e painel de saúde; adaptador real do channel manager (bloqueado até Q-05); backup e restauração; migrações fora da `api`; re-cifragem de todos os valores cifrados; expurgo dos dados sensíveis da FNRH; cadeia de dependências pronta para produção; pendências da FNRH agrupadas no fechamento enquanto a integração estiver desligada; configuração de implantação na nuvem (VPS, D2); teste de desempenho; gate de inauguração.

**Fora de escopo:**

- Ficha técnica, baixa automática de estoque e CMV (RF-PDV-07) e baixa de estoque do consumo interno: M9. Os pontos de venda guardam a referência ao local de estoque só quando `inventory` existir.
- Eventos e locação de espaços: M10.
- Motor de reservas próprio e interface do hóspede: fora da v1 (SPEC §2.2).
- Publicação da imagem em registry público e orquestração além de `docker compose`.

## Restrições e invariantes

- **Grafo de módulos (ARCHITECTURE §3.1):** `pos` não é chamado por `billing`, `payments` nem `fiscal`; quem reage à comanda escuta `TabClosed`. A NFC-e é solicitada por um listener do próprio `pos` sobre `TabClosed`, chamando a API pública de `fiscal`; em M9 o mesmo listener chamará `inventory` para a baixa por ficha técnica. Essa decisão está registrada na ARCHITECTURE §3.1 e na SPEC §8.3 (`fiscal` e `inventory` não escutam `TabClosed`). `distribution` cria e altera reservas pela API pública de `reservations`; `reservations` não conhece `distribution`. Alertas de falha (RF-NOT-01) saem do módulo que detecta o problema (ex.: `distribution`), que chama `notifications` diretamente, com o tipo `notifications.integration-failure`; `notifications` nunca escuta eventos de negócio.
- **Idempotência:** fechamento de comanda, lançamento no quarto e pagamento exigem `Idempotency-Key`; mensagens do channel manager são idempotentes pelo ID externo (RF-DIS-04).
- **Overbooking proibido (Q-09):** reservas vindas do channel manager passam pelos mesmos contadores com `SELECT … FOR UPDATE` de M4 (ARCHITECTURE §11).
- **Ações sensíveis (RF-ACS-08):** cancelar item enviado à produção e desconto acima do limite exigem permissão ou step-up.
- **Taxa de serviço (RN-10):** opcional, removível com registro, separada na conta, não é receita do hotel.
- **Segredos:** credenciais do channel manager, do backup e certificados ficam fora do repositório (variáveis de ambiente ou Docker secrets). A credencial do channel manager fica cifrada, nunca na trilha, e é removível por uma ação com trilha, como a M5 E16.
- **Padrão de integração (ARCHITECTURE §12):** resultado incerto nunca é repetido às cegas; registro de integração *append-only* sem texto livre do provedor; status e métricas, sem `HealthIndicator` novo.
- **Contrato:** enum de resposta que cresce sai como `x-extensible-enum`; `pattern` válido em ECMA-262; sem `DELETE`. Biblioteca nova entra pelo catálogo, com os lockfiles regravados e sem High ou Critical novo no scanner.
- **Minimização (RN-13):** tela de produção e impressões de produção não mostram dados pessoais do hóspede além do número da UH.
- **Documentação:** a referência técnica nunca volta ao `CLAUDE.md`. Cada etapa que muda algo descrito no brain fecha com a captura `ZenyHotelManager - atualização m8-restaurante-distribuicao Eyy` (em `00 Inbox/` do vault), com o texto novo ou alterado das notas de tema afetadas; os módulos novos propõem as notas `ZenyHotelManager - Módulo pos` e `ZenyHotelManager - Módulo distribution`, e a implantação (E10, E11) altera `ZenyHotelManager - Docker, observabilidade e CI` e `ZenyHotelManager - Ambiente, banco, chaves e build`. O `README.md` continua sendo atualizado no repositório.

## Hipóteses e decisões em aberto

| # | Hipótese ou decisão | Impacto se errada / sem decisão | Etapa afetada |
|---|---|---|---|
| H1 | M7 E08 registrou no handoff a API de NFC-e e M7 E02/E03 a de cobrança Pix e cartão. | Se divergir, E04 adapta a chamada e registra no handoff. | E04 |
| H2 | M2 entregou o broadcaster SSE com tópicos registráveis por módulo e filtro por permissão; `tabs` e `production` ainda não existem. | E03 cria os tópicos no padrão de M2. | E03 |
| H3 | M5 entregou `printing` com impressoras, fila de jobs e templates ESC/POS reutilizáveis por outros módulos. | Se o template for específico da recepção, E03 generaliza dentro de `printing`. | E03 |
| H4 | `reservations` (M4) guarda canal de origem, comissão e quem cobra na reserva, ou aceita esses campos pela API pública. | Se não aceitar, E08 acrescenta os campos em `reservations` (dependência permitida). | E08 |
| H5 | `reservations`, dona da estadia, expõe por data se ela inclui café da manhã (pelo plano ou pacote). `pos` → `rates` é permitido pela regra por camadas, mas não é necessário se `reservations` já responder. | Se não expuser, E05 acrescenta a consulta em `reservations`; se só faltar o dado do plano, `pos` pode consultar `rates` e acrescentar a aresta à tabela §3.1. | E05 |
| H6 | Q-08 segue o padrão da SPEC §10: taxa de serviço só em A&B, retenção para encargos configurável. **Confirmada pelo usuário em 2026-12-03**; a retenção é definida quando o contador confirmar o regime (Q-02). | Mudar depois é configuração, sem código. | E04, E06 |
| H7 | Backup com pgBackRest ou WAL-G e cópia externa em storage compatível com S3; em desenvolvimento, um segundo MinIO simula o destino externo. | A ferramenta é trocável; o destino real depende de credenciais do usuário. | E10 |
| H8 | Teste de desempenho com k6 ou Gatling, rodando contra o compose local com dados sintéticos. | Ferramenta trocável; números de produção são confirmados no ambiente final (E11). | E12 |
| D1 | Q-05: qual channel manager (HotelRunner, Omnibees ou outro) e se ele oferece pull. **Decidida pelo usuário em 2026-12-03 (opção recomendada): HotelRunner** (API REST aberta com pull e push, token gerado na extranet, sandbox de PMS, sem conector certificado). Descartados: Omnibees (conector certificado com prazo) e operar sem channel manager na v1. Credenciais de sandbox pendentes. | Sem o fornecedor não há credenciais nem documentação para o adaptador real. | E09 (bloqueada) |
| D2 | Q-06: servidor na nuvem (VPS) ou no hotel. **Decidida em 2026-11-27 pelo usuário: servidor na nuvem (VPS) com HTTPS (Caddy com Let's Encrypt).** | Define TLS (Let's Encrypt), modo das integrações (webhook possível), destino do backup (storage S3 da nuvem, com credencial do usuário) e procedimento de implantação na VPS; o caminho do servidor no hotel (ARCHITECTURE §15.2) fica sem uso. | E10, E11 (desbloqueada em 2026-11-27) |

**Notas herdadas do M2** (sincronização do roadmap do M2 com o código do M1, 2026-10-15; conferir de novo na sincronização deste marco):

- **Implantação com TLS:** o SSE (`GET /api/v1/stream`, M2 E04) passa pelo proxy público: conferir `flush_interval` sem buffer e o tempo limite de conexões longas no Caddy com TLS (e em qualquer balanceador da nuvem), com o heartbeat do M2.
- **Log de acesso sem query string** (herdado do M3 E01, decisão do usuário em 2026-10-16): a busca de hóspedes leva nome e e-mail na query string (`GET /api/v1/guests?name=…&email=…`) e o cursor leva o nome normalizado; ao configurar o Caddy com TLS e a observabilidade de produção (E11), não ligar log de acesso com a query string, nem no proxy nem na aplicação (o número de documento já vai no corpo, `POST /api/v1/guests/search-by-document`).
- **Re-cifragem na rotação de chaves** (herdado do M3 E01; resolvido na E15): o `GuestDocumentRekeyJob` re-cifra e reindexa os documentos de hóspede; os outros valores cifrados ainda não têm job, então uma chave só sai do anel depois de re-cifrá-los (procedimento em "Chaves de cifragem" na nota de tema `ZenyHotelManager - Ambiente, banco, chaves e build`).
- **Taxa de serviço padrão do hotel** (herdado do M3 E11, decisão do usuário em 2026-10-20): o hotel nasce com a taxa de serviço padrão em 0% (`HotelApi.taxSettings().serviceChargeRate`), e o código `AB` não tem percentual próprio, então sem configurar nada nenhum consumo de A&B leva a taxa. Na implantação, o administrador define o percentual em `PUT /api/v1/hotel/tax-settings` (`serviceChargeRate`, com `If-Match`; `hotel.settings.manage`), e o `pos` (E04) informa o do ponto de venda quando diferente; o passo entra no checklist de inauguração da E13.
- **Segredos de implantação:** as `ZENY_FCM_*` (credencial da conta de serviço do FCM, M2 E09) entram com as demais credenciais da implantação, fora do repositório; vazias, o push fica desligado.

## Definição global de pronto

- [ ] Restaurante, bar, room service e café da manhã operam no PDV: comanda aberta, itens enviados à produção (impressora e tela), fechada com Pix, cartão ou dinheiro, com NFC-e autorizada e taxa de serviço tratada conforme RN-10.
- [ ] Consumo lançado no quarto aparece detalhado na conta do hóspede hospedado.
- [ ] ARI chega ao channel manager real a cada alteração; reservas novas, alteradas e canceladas entram sem duplicidade nem overbooking.
- [ ] Backup contínuo com cópia externa e restauração testada dentro do RTO de 4h.
- [ ] Ambiente de produção no modelo decidido (Q-06), com TLS, e desempenho dentro de RNF-04 e RNF-06.
- [ ] Gate de M7 concluído e cenário ponta a ponta das Fases 0–2 executado com sucesso.
- [ ] Homologação real da FNRH (M5 E09) concluída.
- [ ] Dados sensíveis da FNRH expurgados no prazo; a `api` sem as credenciais do dono dos schemas; toda chave retirável do anel depois da re-cifragem; `opentelemetry-api`, `commons-lang3` do buildscript e `logback-core` do `ktlint` fora das versões vulneráveis (ou com risco aceito); alertas de backup e de fechamento entregues a uma pessoa.
- [ ] O relatório de pendências do fechamento (RF-FEC-04) inclui notas rejeitadas e ARI não sincronizado.
- [ ] Com a FNRH sem integração configurada, o fechamento registra as submissões acumuladas agrupadas, e não uma pendência por submissão (E19).
- [ ] Toda venda do PDV entra no turno de caixa e no snapshot diário de A&B.
- [ ] Build, testes, verificação de módulos e do contrato passam; `api/openapi.yaml` sem *breaking change*.

## Protocolo de execução

Vale para toda execução deste roadmap. O planejamento e a execução de cada etapa são feitos pelo plugin superpowers; este protocolo diz como encadear as etapas e manter o roadmap em dia.

**Papéis**

| Papel | Soul | Usa |
|---|---|---|
| Orquestrador | `orquestrador` (a sessão principal, iniciada com `claude --agent orquestrador`) | este protocolo; atualiza tags e handoffs; roda a verificação mecânica dos testes |
| Planejador | `orquestrador` | `superpowers:writing-plans` |
| Implementador | `desenvolvedor` (sonnet medium; opus high com risco crítico), um subagente por fatia do plano, em série | `superpowers:subagent-driven-development`, prompt implementer |
| Testador | `testador` (sonnet medium; opus high com risco crítico), uma vez por etapa, no fim, só quando o plano lista `Riscos:` | testes, sem tocar em código de produção |
| Revisor de plano | `revisor-arquitetura` (opus), uma rodada, só nas etapas que criam ou contrariam ADR, quebram contrato público, fazem migração destrutiva, mudam fronteira de módulo ou trazem peça nova de runtime | revisão do plano antes da execução |
| Revisor final | `revisor-seguranca` (opus), uma vez por etapa | revisão final da `subagent-driven-development` |
| Captura no brain | `brain-escriba` (sonnet) | publica a captura de atualização em `00 Inbox/` |

Souls: este protocolo exige `orquestrador`, `desenvolvedor`, `testador`, `revisor-seguranca` e `revisor-arquitetura`. Não há fallback: se a sessão não roda como `orquestrador` ou alguma dessas souls não está instalada, pare e diga ao usuário para configurar a máquina (skill `configurar-maquina`) ou iniciar com `claude --agent orquestrador`. O caminho inline (`superpowers:executing-plans`) não vale aqui.

**Branch**

- Toda execução acontece no worktree/branch `roadmap/m8-restaurante-distribuicao`, criado ou retomado com `superpowers:using-git-worktrees`. Nunca execute na branch principal (`main`).
- Se a branch já existir com trabalho não integrado, continue nela. Se o lote anterior já foi integrado, crie a branch de novo a partir da `main` atualizada.
- Este roadmap é atualizado dentro da branch: tags e handoffs viajam com o código.

**Por etapa**

1. **Escolha:** a primeira etapa, na ordem do documento, marcada `#pendente` e com todas as dependências `#concluida`. Etapas `#bloqueada` e as que dependem delas ficam para trás. Enquanto o recorte de inauguração tiver etapa não concluída, vale a ordem do recorte (seção "Recorte de inauguração (03/12/2026)"), não a do documento; concluído o recorte, volta a ordem do documento.
2. **Conferência:** leia a seção da etapa, os handoffs das dependências e o código que eles citam. Se o código divergiu do que a etapa supõe, o planejador ajusta a etapa ao código e registra o ajuste no handoff, sem parar (sincronização restrita à etapa em execução, em todo o marco; ver o recorte). Só para e relata a divergência que deixe a etapa sem caminho viável ou exija decisão de arquitetura.
3. **Início:** troque a tag para `#em-andamento` (índice e título).
4. **Plano:** use `superpowers:writing-plans`. A spec é a seção desta etapa mais os documentos citados em "Contexto confirmado"; as "Restrições e invariantes" entram como Global Constraints. Salve em `docs/superpowers/plans/AAAA-MM-DD-m8-restaurante-distribuicao-eNN.md` (AAAA-MM-DD = a data do dia). O plano é o contrato da etapa, em fatias, e passa pela revisão de arquitetura (`revisor-arquitetura`, uma rodada) só quando a etapa cria ou contraria ADR, quebra contrato público, faz migração destrutiva, muda fronteira de módulo ou traz peça nova de runtime; as regras (forma do contrato, veredito, seção no plano) vivem só no `orquestrador`. A execução já está definida (abaixo): não pergunte ao usuário o método, apenas siga.
5. **Execução:** use `superpowers:subagent-driven-development` com esse plano, executado pelas souls conforme o ciclo da etapa (fatias em série, sem revisão por fatia, testador de etapa só quando o plano lista `Riscos:`, uma rodada de correção no fim), a verificação mecânica dos testes e a revisão final da etapa definidos no `orquestrador` (as regras de encaixe vivem só nele). Não invoque `superpowers:finishing-a-development-branch` ao fim da etapa: ele roda uma vez, no fim do lote.
6. **Fechamento:** publique a captura de atualização do brain (bloco "Second Brain"). Marque `#concluida` (índice e título) só com a revisão final limpa e cada critério de aceite verificado com evidência. Diante de impedimento real, marque `#bloqueada` e preencha "Bloqueios" com causa, evidência, impacto e ação de desbloqueio. Preencha "Evidências e handoff". Rulings do ledger que mudam contrato, escopo, segurança, dados ou algo caro de desfazer vão para "Decisões para o usuário".

**Second Brain**

Vale se o `CLAUDE.md` tiver a seção "Conhecimento do projeto no Second Brain"; senão, ignore este bloco.

- O contexto da sessão precisa trazer a linha `BRAIN: carregado (ZenyHotelManager)`, injetada pelo hook. Sem ela, pare e relate.
- Na conferência de cada etapa, leia as notas de tema do brain ligadas a ela (pelo hub `ZenyHotelManager`) e as capturas pendentes do projeto que tratem do assunto: são a referência técnica do projeto. Num handoff antigo, "seção X do `CLAUDE.md`" é a nota de tema correspondente.
- No fechamento de cada etapa que mudou algo descrito no brain (inclusive o estado do roadmap), o orquestrador manda o `brain-escriba` publicar em `00 Inbox/` do vault a captura `ZenyHotelManager - atualização m8-restaurante-distribuicao Eyy`, com o texto novo ou alterado de cada nota afetada e qual nota ele substitui ou complementa; o contrato de agente externo do vault fica com o `brain-escriba`. Nunca edite notas do brain nem registre referência técnica no `CLAUDE.md`.

**Paradas**

Qualquer outra necessidade de intervenção é decidida pelo orquestrador pela opção recomendada, depois de avaliar prós e contras, com a ruling registrada; só decisão de arquitetura ou system design espera o usuário (regras em "Decisões" do `orquestrador`). O lote para ao concluir uma etapa com **Revisão humana: sim**, diante de decisão de arquitetura sem a qual nada mais anda, nas paradas que ficam com o usuário (push, deploy, publicação, instalação na máquina, apagar trabalho fora da etapa, segredo exposto), quando não resta etapa elegível e ao atingir o limite de etapas do prompt. Etapa que fica `#bloqueada` não para o lote: o orquestrador segue para a próxima elegível que não depende dela.

**Fim do lote**

1. Use `superpowers:finishing-a-development-branch` com a integração já decidida: merge local na `main`, conforme o passo de fechamento do `orquestrador` (branch atualizada e com gate verde, `merge --no-ff`, repositório limpo e pronto para o próximo orquestrador). Push e deploy ficam com o usuário: o relatório termina com o comando `git push origin main` pronto.
2. Liste as "Decisões para o usuário" acumuladas, que já foram tomadas pela opção recomendada, com prós e contras, para revisão. As de arquitetura que esperam o usuário vão como entrevista: perguntas de múltipla escolha, cada uma com uma opção recomendada e justificada (no Claude Code, `AskUserQuestion` com a recomendada em primeiro lugar e o rótulo "(Recomendado)"). Registre as respostas no handoff das etapas e em "Hipóteses e decisões em aberto".

## Prompt de execução

```text
Execute o roadmap docs/roadmaps/roadmap-m8-restaurante-distribuicao.md deste repositório seguindo a seção "Protocolo de execução" dele, com o plugin superpowers.

Limite desta execução: no máximo 1 etapa concluída (suba para 2 só quando for ficar longe; cada etapa a mais na mesma sessão custa bem mais tokens).

1. Confira a pré-condição do protocolo: esta sessão roda como orquestrador e as souls desenvolvedor, testador, revisor-seguranca e revisor-arquitetura estão disponíveis; se não, pare e diga como resolver. Leia CLAUDE.md (e AGENTS.md, se existir) e, no roadmap, o cabeçalho inteiro, o protocolo e o índice. Se o CLAUDE.md exigir o Second Brain, confira a linha BRAIN: carregado no contexto e leia o hub. Rode git status e git branch -a.
2. Se alguma etapa estiver #em-andamento, retome-a a partir do ledger do superpowers e do handoff; não recomece tarefas já commitadas.
3. Crie ou retome o worktree/branch roadmap/m8-restaurante-distribuicao com superpowers:using-git-worktrees. Não trabalhe na branch principal.
4. Repita, uma etapa por vez: escolha a próxima etapa elegível, marque #em-andamento, planeje com superpowers:writing-plans (spec = seção da etapa + documentos citados), execute com superpowers:subagent-driven-development, feche a etapa (com a captura de atualização do brain) e preencha o handoff conforme o protocolo.
5. Pare nas paradas do protocolo ou ao atingir o limite.
6. No fim, rode superpowers:finishing-a-development-branch com merge local na main, conforme o fechamento do orquestrador: tudo commitado, pronto para git push origin main e o repositório pronto para o próximo orquestrador. Depois, liste as decisões tomadas e apresente como entrevista com opção recomendada só as de arquitetura que esperam por mim.

Qualquer necessidade de intervenção: escolha a opção recomendada depois de uma avaliação crítica dos prós e contras e registre a ruling; intervenção humana só para decisão de arquitetura ou system design. Nunca faça push ou deploy. Não altere tags de etapas que não executou.

Ao parar, responda com: etapas concluídas e o resultado da revisão final de cada uma, a etapa atual e seu estado, o motivo da parada, as etapas #bloqueada com a ação de desbloqueio, a branch e os commits do lote, as capturas do brain publicadas e o próximo passo sugerido.
```

## Índice de etapas

**Restaurante e bar**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E01 | Pontos de venda e cardápio | #pendente | — | Módulo `pos` com pontos de venda, mesas, setores de produção, categorias, produtos e modificadores |
| E02 | Comandas | #pendente | E01 | Abrir, lançar, transferir, juntar, dividir e cancelar itens, com step-up após o envio |
| E03 | Produção: impressão e tela em tempo real | #pendente | E02 | Envio à produção, ticket impresso no setor, tela via SSE e estados do item |
| E04 | Fechamento de comanda, taxa de serviço e NFC-e | #pendente | E03 | Pagamento integrado ou manual, divisão, desconto, taxa de serviço, NFC-e, consumo interno |
| E05 | Lançamento no quarto e café da manhã | #pendente | E04 | Consumo detalhado na conta do hóspede, lista e presença do café, cobrança de quem não tem incluso |
| E06 | Relatórios do PDV e da taxa de serviço | #pendente | E05 | Vendas por produto, categoria, garçom e período; ticket médio; arrecadação e rateio da taxa |

**Distribuição**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E07 | Porta do channel manager e envio de ARI | #pendente | — | `ChannelManagerProvider`, mapeamentos, ARI incremental com fila e ressincronização, provedor falso |
| E08 | Recebimento de reservas e painel de saúde | #pendente | E07 | Pull e webhook idempotentes, reservas criadas/alteradas/canceladas, canal e comissão, painel de saúde |
| E09 | Adaptador real do channel manager | #bloqueada | E08 | Adaptador do fornecedor escolhido homologado |

**Prontidão para operação real**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E10 | Backup contínuo e restauração testada | #concluida | — | Serviço `backup` no compose, WAL contínuo com cópia externa, espelhamento do bucket, restauração documentada |
| E14 | Migrações fora da `api` | #concluida | — | Migração em container de uso único e `api` sem as credenciais do dono dos schemas |
| E15 | Re-cifragem de todos os valores cifrados | #pendente | — | Job para cada valor cifrado, com toda chave antiga retirável do anel |
| E16 | Expurgo dos dados sensíveis da FNRH | #concluida | — | Job de expurgo no prazo da Q-07, com simulação, auditoria e guarda de submissão pendente |
| E17 | Cadeia de dependências pronta para produção | #concluida | — | `opentelemetry-api` corrigido, decisões de checksums e de scanner no CI aplicadas |
| E18 | Coleta e entrega de alertas | #concluida | E10 | Prometheus e Alertmanager no compose, com alerta entregue a uma pessoa |
| E19 | Pendências da FNRH agrupadas com a integração desligada | #concluida | — | Uma pendência por tipo no fechamento, em vez de uma por submissão, enquanto a FNRH não estiver configurada |
| E20 | Correções da verificação de 28/11 | #concluida | — | Procedimentos de implantação e de backup corrigidos, teto próprio de transação ociosa (30 min) nas etapas do fechamento e cabeçalhos do proxy aceitos no `prod` |

**Implantação e inauguração**

| ID | Etapa | Estado | Dependências | Entrega principal |
|---|---|---|---|---|
| E11 | Ambiente de produção na nuvem (VPS) | #concluida | E10 | Override de produção com TLS Let's Encrypt, integrações não homologadas desligadas, backup no destino real, procedimento, smoke test e checklist mínimo de inauguração |
| E12 | Teste de desempenho e tempo real | #pendente | E06, E08 | Medição de p95 < 300 ms com ~30 usuários e eventos em até 2 s |
| E13 | Gate de inauguração (Fases 0–2) | #pendente | E09, E11, E12, E16, E17, E19, E20 | Definição global de pronto, homologação da FNRH e cenário ponta a ponta das Fases 0–2 |

---

## E01 — Pontos de venda e cardápio — #pendente

**Objetivo:** criar o módulo `pos` com os cadastros de pontos de venda (RF-PDV-01), mesas, setores de produção e cardápio (RF-PDV-02): categorias, produtos com preço por ponto de venda, disponibilidade, modificadores, perfil fiscal e setor de produção.

**Por que agora:** comandas, produção e fechamento dependem desses cadastros.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho (gate de M7 ou a exceção controlada). Independente de E07 e E10; conflito possível só em `api/openapi.yaml`.

**Escopo:**

- Módulo `pos/` (a criar), schema e migrações próprios.
- `Outlet` (tipo: restaurante, bar, room service, café da manhã; horários; ponto de caixa de `billing`; impressoras de produção de `printing`; taxa de serviço própria), `DiningTable`, `ProductionStation` (cozinha, bar, com impressora opcional).
- `MenuCategory`, `MenuItem` (preço por ponto de venda, ativo/disponível, perfil fiscal de `fiscal` por ID, setor de produção), `Modifier` com variação de preço.
- Permissões novas no catálogo (padrão de M1) e auditoria das alterações.
- Endpoints CRUD em `/api/v1` com paginação por cursor e `ETag`.

**Fora de escopo:** ficha técnica e local de estoque (M9); comandas (E02).

**Critérios de aceite:**

- [ ] Endpoints CRUD de pontos de venda, mesas, setores de produção, categorias, produtos e modificadores estão no contrato e cobertos por testes de API.
- [ ] Produto tem preço por ponto de venda em `Money`; produto indisponível não aparece na consulta de cardápio do ponto de venda.
- [ ] Referência a perfil fiscal, ponto de caixa, impressora ou setor inexistente → erro com `code` estável.
- [ ] Escrita sem a permissão do catálogo → `403`; alterações auditadas.
- [ ] `ApplicationModules.verify()` passa com `pos` usando só módulos listados na sua coluna da tabela da ARCHITECTURE §3.1 (aresta nova permitida pela regra por camadas é acrescentada à tabela).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste (tabela do `CLAUDE.md`) → sucesso.
- Verificação do contrato `api/openapi.yaml` → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Confirme o pré-requisito antes de planejar: gate E12 do M7 `#concluida` ou, pela exceção do cabeçalho, M7 E01 a E08 `#concluida`; senão, pare e relate.
- Ponto de caixa (`billing`), impressoras (`printing`, M5) e perfil fiscal (`fiscal`, M7) são referenciados só por ID e conferidos pela API pública de cada módulo, nunca pelas tabelas; `printing` e `fiscal` ainda não têm nota de tema no brain, então a forma de consulta vem dos handoffs de M5 e M7 (e das capturas pendentes). O ponto de caixa e a taxa de serviço do `billing` estão nas notas `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` e `ZenyHotelManager - Módulo billing (contas, roteamento e taxa de serviço)`.
- Pontos de atenção da revisão: `pos` acessando tabelas de outros módulos, preço em ponto flutuante e escrita sem permissão.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Preço por ponto de venda complica o cardápio: um preço padrão no produto com sobreposição por ponto de venda.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E02 — Comandas — #pendente

**Objetivo:** implementar o ciclo de vida da comanda (RF-PDV-03): abrir por mesa, balcão ou UH, lançar itens com modificadores e observações, transferir itens entre comandas, juntar e dividir comandas e cancelar itens — livremente antes do envio à produção e como ação sensível depois.

**Por que agora:** é o agregado central do PDV; produção e fechamento operam sobre ele.

**Dependências:** E01. Mesmo agregado `Tab` de E03–E06 (não paralelizável com elas).

**Escopo:**

- `Tab` (número legível por sequência, status `OPEN`, `CLOSED`, `CHARGED_TO_ROOM`, `CANCELLED`), `TabItem` (quantidade, preço unitário congelado no lançamento, modificadores, observações, status).
- Garçom vinculado por colaborador de `staff`; escopo `OWN` para o garçom ver só as próprias comandas (padrão de M1).
- Comanda por UH valida, via `reservations`, que há hóspede hospedado na UH.
- Transferência, junção e divisão de comandas preservando o histórico.
- Cancelamento de item enviado à produção com step-up (RF-ACS-08) e motivo.
- Concorrência com `ETag`/`If-Match`; publicação de eventos de alteração para o tópico `tabs` (consumido em E03).

**Fora de escopo:** envio à produção (E03); fechamento e pagamento (E04).

**Critérios de aceite:**

- [ ] Abrir comanda por mesa, balcão e UH; lançar, transferir, juntar e dividir cobertos por testes de API.
- [ ] Comanda por UH sem hóspede hospedado → erro com `code` estável.
- [ ] Divisão e junção preservam a soma dos itens e o histórico (teste).
- [ ] Preço do item fica congelado no lançamento; alterar o cardápio depois não muda comandas abertas.
- [ ] Item ainda não enviado é cancelado sem aprovação; item enviado sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado com motivo.
- [ ] Garçom com escopo `OWN` não lista nem altera comandas de outro garçom (teste).
- [ ] Alteração concorrente com `If-Match` desatualizado → `412`.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Escopo `OWN`, step-up (`requireOrApproval` com `X-Approval-Token`) e a repetição com outra `Idempotency-Key` seguem a nota `ZenyHotelManager - Segurança, autenticação e autorização`; o vínculo garçom ↔ usuário vem da `StaffApi.employeeOfUser` (nota `ZenyHotelManager - Módulos hotel e staff`).
- O hóspede hospedado na UH vem da `ReservationsApi` (reserva `IN_HOUSE` com a alocação ativa; notas `ZenyHotelManager - Hospedagem e recepção` e `ZenyHotelManager - Módulo reservations (ciclo de vida, alocação, grupos e busca)`), nunca das tabelas de `reservations`.
- Pontos de atenção da revisão: cancelamento após o envio sem aprovação, garçom vendo comanda alheia sem `ALL`, divisão que perde ou duplica itens, preço retroativo.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Divisão por pessoa versus por item: suportar os dois e registrar a escolha de modelo no handoff.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E03 — Produção: impressão e tela em tempo real — #pendente

**Objetivo:** enviar os itens da comanda à produção (RF-PDV-04): gerar um ticket por setor, imprimi-lo na impressora do setor pelo agente de impressão e exibi-lo na tela de produção via SSE, com os estados do item pedido → em preparo → pronto → entregue.

**Por que agora:** sem produção o restaurante não opera; depende das comandas (E02).

**Dependências:** E02. Mesmo agregado `Tab` de E04 (não paralelizável com ela).

**Escopo:**

- `ProductionTicket` por setor de produção ao enviar a comanda; itens enviados ficam marcados (afeta o cancelamento de E02).
- Impressão ESC/POS pelo `printing` de M5 (H3), com template de produção sem dados pessoais (RN-13).
- Tópicos SSE `tabs` e `production` no padrão de M2 (H2), filtrados por permissão; payload mínimo.
- Endpoints para a tela de produção listar tickets do setor e mudar o estado do item.
- Reimpressão de ticket.

**Fora de escopo:** fechamento (E04); baixa de estoque por ficha técnica (M9).

**Critérios de aceite:**

- [ ] Enviar uma comanda com itens de cozinha e bar gera dois tickets, um por setor, e um job de impressão para cada impressora configurada.
- [ ] Reenviar a mesma comanda sem itens novos não gera novo ticket nem nova impressão; reimpressão explícita gera job marcado como reimpressão.
- [ ] Evento do tópico `production` chega a usuário com permissão de produção e não chega a usuário sem ela (teste SSE).
- [ ] Ticket e evento não contêm nome, documento nem contato do hóspede, só número da UH quando houver.
- [ ] Transições de estado do item seguem pedido → em preparo → pronto → entregue; transição inválida → erro com `code` estável.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Hipóteses H2 e H3: o registro de tópicos (`RealtimeTopic` com a permissão de leitura), a publicação dentro da transação de escrita e o payload só com `type`, `id` e `version` seguem a nota `ZenyHotelManager - Tempo real (SSE)`; os testes SSE usam contexto `RANDOM_PORT` e o `SseTestClient` (mesma nota). O `printing` é do M5 e ainda não tem nota de tema: jobs e templates vêm do handoff do M5 e das capturas pendentes.
- Pontos de atenção da revisão: ticket impresso duas vezes num reenvio, nome do hóspede no ticket ou no evento, usuário sem permissão recebendo o tópico `production`.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Impressora fora do ar: o job fica pendente no `printing` e a tela de produção continua funcionando.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E04 — Fechamento de comanda, taxa de serviço e NFC-e — #pendente

**Objetivo:** fechar comandas (RF-PDV-05): pagamento em dinheiro, Pix ou cartão (integrado ou manual) dentro de um turno de caixa do ponto de venda (RF-PDV-09), divisão entre pessoas, taxa de serviço removível com registro (RN-10), desconto dentro do limite ou com aprovação, emissão de NFC-e e consumo interno ou cortesia com motivo (RF-PDV-10).

**Por que agora:** é a etapa que movimenta dinheiro e emite nota no restaurante; depende de comandas e produção.

**Dependências:** E03. Mesmo agregado `Tab` de E05 (não paralelizável com ela).

**Escopo:**

- **Conta por comanda** (decisão do usuário, ARCHITECTURE D18): a comanda paga no ponto de venda abre uma conta com dono `WALK_IN` no `billing`, com os itens em lançamentos e os recebimentos pelos pagamentos existentes; o `pos` não cria livro financeiro próprio.
- Fechamento com um ou mais pagamentos pelo fluxo do `billing` (Pix e cartão de M7; registro manual de M3), `Idempotency-Key`, troco em dinheiro; comanda só fecha com saldo zero.
- Turno de caixa de `billing` aberto para o usuário e o ponto de caixa do ponto de venda (RF-CTA-10).
- Divisão do pagamento entre pessoas por valor ou por itens.
- Taxa de serviço conforme a configuração do ponto de venda e de `hotel` (H6), separada do total, removível a pedido com registro de quem removeu.
- Desconto por item ou total, validado contra o limite do usuário; acima do limite → step-up.
- Evento `TabClosed` publicado no fechamento; listener do próprio `pos` solicita a NFC-e pela API pública de `fiscal` (H1) e guarda a referência do documento (decisão da ARCHITECTURE §3.1 e SPEC §8.3).
- Consumo interno e cortesia: fecham sem pagamento e sem faturar, com motivo e permissão; a baixa de estoque fica para M9.

**Fora de escopo:** lançamento no quarto (E05); baixa de estoque (M9).

**Critérios de aceite:**

- [ ] Fechamento com dinheiro (com troco) e cartão na mesma comanda registra dois pagamentos e status `CLOSED` (teste de módulo).
- [ ] Fechamento sem turno de caixa aberto do usuário no ponto de caixa do ponto de venda → erro com `code` estável.
- [ ] Comanda com saldo diferente de zero não fecha → erro com `code` estável.
- [ ] Divisão entre pessoas por valor e por itens soma exatamente o total.
- [ ] A comanda paga gera conta `WALK_IN` encerrada com saldo zero, e o fechamento do turno de caixa confere os pagamentos do PDV com o restante (teste).
- [ ] Taxa de serviço aparece separada, não entra como receita do hotel e, ao ser removida, registra quem removeu e quando.
- [ ] Desconto acima do limite do usuário sem aprovação → `403 APPROVAL_REQUIRED`; com aprovação, auditado.
- [ ] `TabClosed` publicado no fechamento; o listener do `pos` solicita a NFC-e e guarda a referência; reprocessar o evento não gera segunda NFC-e (teste).
- [ ] Consumo interno e cortesia fecham sem pagamento e sem faturar, exigem motivo e permissão.
- [ ] `ApplicationModules.verify()` passa; toda dependência nova segue a regra por camadas e está na tabela da ARCHITECTURE §3.1; `fiscal` e `payments` não dependem de `pos`.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** sim

**Notas para o plano:**

- Hipóteses H1 e H6. Leia RF-PDV-05, RF-PDV-09, RF-PDV-10, RF-CTA-14 e RN-10 em `docs/SPEC.md` e os handoffs de M7 E02/E03 (Pix e cartão) e M7 E08 (NFC-e); `payments` e `fiscal` integrados ainda não têm nota de tema além da do M3.
- A taxa de serviço já existe no `billing` desde o M3 E06 (lançamento separado no `TX-SERVICO`, percentual informado pelo módulo de origem em `NewPosting.serviceChargeRate`, grupo `SERVICE_CHARGE` como repasse, remoção a pedido com motivo fixo): reuse essa regra em vez de criar outra (nota `ZenyHotelManager - Módulo billing (contas, roteamento e taxa de serviço)`). A taxa padrão do hotel nasce em 0% (nota herdada no cabeçalho).
- O turno de caixa se exige com `BillingApi.requireOpenShift(user)`, que trava o turno na transação de quem chama (trave o turno antes da conta), e os recebimentos manuais seguem o fluxo da M3 E08 (nota `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`). O limite de desconto é lido por `authorization.limit` e a ação sensível por `requireOrApproval` (nota `ZenyHotelManager - Segurança, autenticação e autorização`).
- O listener de `TabClosed` é `@ApplicationModuleListener` e precisa ser idempotente: o outbox reentrega (nota `ZenyHotelManager - Eventos e jobs`).
- Pontos de atenção da revisão: saldo diferente de zero, taxa de serviço como receita, NFC-e duplicada no reprocessamento, desconto sem aprovação, `fiscal` ou `payments` passando a depender de `pos`.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- NFC-e rejeitada após o cliente sair: a comanda continua fechada, a nota fica na fila de `fiscal` e a rejeição gera alerta (M7 E06).

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E05 — Lançamento no quarto e café da manhã — #pendente

**Objetivo:** lançar a comanda na conta do quarto (RF-PDV-06), validando hóspede hospedado e crédito da conta e lançando o consumo detalhado, e operar o café da manhã (RF-PDV-08): lista diária de hóspedes com direito, marcação de presença e cobrança de quem não tem o café incluso.

**Por que agora:** completa o fluxo de A&B dos hóspedes e alimenta a NFC-e agrupada no check-out de M7 E08.

**Dependências:** E04. Os relatórios de E06 dependem destes dados (não paralelizável com ela).

**Escopo:**

- `Tab.chargeToRoom`: consulta a reserva hospedada via `reservations`; valida o limite de crédito da conta via `billing`; lança cada item como lançamento com código de A&B, origem PDV e taxa de serviço separada; status `CHARGED_TO_ROOM`; `Idempotency-Key`.
- O consumo lançado no quarto fica marcado para a NFC-e agrupada no check-out (M7 E08), sem NFC-e no fechamento da comanda (H6).
- `BreakfastAttendance`: lista do dia a partir das estadias com café incluso (H5), marcação de presença e número de pessoas; quem não tem incluso gera comanda no ponto de venda de café da manhã.

**Fora de escopo:** relatórios (E06).

**Critérios de aceite:**

- [ ] Lançamento no quarto com hóspede hospedado cria um lançamento por item na conta, com origem PDV e taxa de serviço separada; comanda fica `CHARGED_TO_ROOM`.
- [ ] Sem hóspede hospedado, com reserva encerrada ou acima do limite de crédito → erro com `code` estável.
- [ ] Repetição com a mesma `Idempotency-Key` não duplica lançamentos.
- [ ] Comanda lançada no quarto não emite NFC-e no fechamento; o consumo aparece para a NFC-e agrupada do check-out (teste integrando com M7 E08).
- [ ] Lista do café do dia mostra só estadias com café incluso; presença registrada; hóspede sem café incluso gera cobrança.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Confirme a H5 antes de planejar: se a `ReservationsApi` não expuser por data se a estadia inclui café (pelo plano ou pacote), acrescente essa consulta à API pública de `reservations` (dependência permitida); a regra de café incluso fica em `reservations`/`rates`, e o `pos` só consulta. As noites congeladas já trazem os pacotes da noite com o código de lançamento (nota `ZenyHotelManager - Módulo rates`, "Preço e vendabilidade de uma estadia"), e o regime de alimentação é do plano (`MealPlan`). Pendência do M4 E11: a tarifa do grupo não aplica os pacotes do plano, então uma reserva de pick-up num plano com café incluso não tem o pacote nas noites.
- Armadilha: no `billing`, o limite de crédito da conta **não bloqueia** lançamento (a conta só sinaliza `creditLimitExceeded`; nota `ZenyHotelManager - Módulo billing (contas, roteamento e taxa de serviço)`); o critério "acima do limite de crédito → erro" precisa da conferência no `pos` antes de lançar, ou de uma decisão registrada.
- O lançamento usa `BillingApi.post` com a origem `POS` e o percentual de taxa do ponto de venda em `NewPosting.serviceChargeRate`; a conta pode ter regra de roteamento que desvia o item (mesma nota). Leia o handoff do M7 E08 sobre a NFC-e agrupada do check-out.
- Pontos de atenção da revisão: lançamento duplicado, lançamento em reserva já encerrada, NFC-e no fechamento e de novo no check-out, nome do hóspede exposto a perfis sem permissão.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Café incluso calculado em dois lugares (`rates` e `pos`): a regra fica em `reservations`/`rates`, e `pos` só consulta.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E06 — Relatórios do PDV e da taxa de serviço — #pendente

**Objetivo:** entregar os relatórios do PDV (RF-PDV-11) — vendas por produto, categoria, garçom e período, ticket médio — e o relatório de arrecadação da taxa de serviço por colaborador com a retenção para encargos (RF-CTA-14, RN-10, Q-08).

**Por que agora:** fecha a trilha do restaurante e é necessário para o rateio da taxa aos colaboradores desde a inauguração.

**Dependências:** E05. Independente de E07–E11; conflito possível só em `api/openapi.yaml`.

**Escopo:**

- Views SQL de leitura `pos.report_*` publicadas como API do módulo (ARCHITECTURE §11), consumidas pelo `reporting` (M6) ou expostas por endpoints do `pos`, no padrão estabelecido em M6.
- Relatórios com filtros de período e ponto de venda; exportação CSV/XLSX conforme RF-REL-07 e o padrão de M6.
- Taxa de serviço: arrecadado por período, por colaborador e por ponto de venda, retenção configurável e valor a ratear; remoções registradas.

**Fora de escopo:** CMV e custo teórico (M9); KPIs gerenciais (M10).

**Critérios de aceite:**

- [ ] Relatório de vendas por produto, categoria, garçom e período e ticket médio batem com os totais esperados de um conjunto de dados de teste.
- [ ] Cortesias e consumo interno aparecem separados e não somam como venda.
- [ ] O `foodBeverageRevenue` do snapshot diário (M6 E13) soma a comanda paga e a lançada no quarto, sem contar duas vezes (teste).
- [ ] Taxa de serviço removida não é contada como arrecadada; o relatório mostra arrecadado, retenção configurada e valor a ratear por colaborador.
- [ ] Vendas são agrupadas pela data operacional, inclusive as feitas após a meia-noite antes do fechamento do dia (teste).
- [ ] `reporting` (ou o endpoint) só consulta as views `pos.report_*`.
- [ ] Exportação CSV/XLSX gera arquivo com os mesmos totais.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Hipótese H6 (Q-08). O padrão de `reporting`, endpoints e exportação vem do handoff do M6 (o `reporting` ainda não tem nota de tema); nome, forma, contrato no comentário, privilégios só `SELECT` e a prova com um papel que só lê as views seguem a nota `ZenyHotelManager - Schemas, migrações e views de relatório`.
- A taxa de serviço lançada na conta (inclusive a do quarto, E05) e as remoções já aparecem em `billing.report_postings` (`pass_through`, vínculos da taxa; nota `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`): decida e registre qual view é a fonte de cada parte do relatório para não contar a mesma taxa duas vezes.
- Pontos de atenção da revisão: `reporting` lendo tabelas internas do `pos`, cortesia somada como venda, taxa removida contada como arrecadada, data de negócio errada após a meia-noite.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Q-08 decidida diferente (taxa sobre diária, outro percentual de retenção): já é configuração; revisar o relatório se a base mudar.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E07 — Porta do channel manager e envio de ARI — #pendente

**Objetivo:** criar o módulo `distribution` com a porta neutra `ChannelManagerProvider` (RF-DIS-01), mapeamento de tipos de UH e planos para códigos externos (RF-DIS-02) e envio incremental de ARI — disponibilidade, tarifas e restrições — a cada alteração, com fila, reenvio e ressincronização completa sob demanda (RF-DIS-03), usando um provedor falso testado por WireMock.

**Por que agora:** a porta e o envio de ARI podem ser construídos sem o fornecedor; com a escolha (D1), só falta o adaptador.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho. Independente de E01–E06 e E10; conflito possível só em `api/openapi.yaml`.

**Escopo:**

- Módulo `distribution/` (a criar; depende de `shared`, `rooms`, `rates`, `reservations` e, para alertas, `notifications`), schema e migrações próprios.
- `ChannelConnection` (provedor, status, credenciais cifradas, última sincronização), `RoomTypeMapping`, `RatePlanMapping`.
- Listeners de `AvailabilityChanged` (de `reservations`) e `RatesChanged`/`RestrictionsChanged` (de `rates`) gerando `AriUpdate` coalescidos por tipo e período; job de envio com ShedLock (ARCHITECTURE §13), retry com backoff e log redigido (padrão de M5).
- Ressincronização completa sob demanda e após reconexão.
- Provedor falso com WireMock; endpoints de configuração e mapeamento protegidos por permissão.

**Fora de escopo:** recebimento de reservas (E08); adaptador real (E09).

**Critérios de aceite:**

- [ ] Alterar disponibilidade, tarifa ou restrição gera `AriUpdate` coalescido por tipo e período e o envia ao provedor falso (teste com WireMock).
- [ ] Várias alterações do mesmo tipo e data antes do envio resultam num único envio com o valor mais recente.
- [ ] Com o provedor falhando, as atualizações ficam pendentes e são reenviadas com backoff, sem perda e sem um valor antigo sobrescrever um novo (teste).
- [ ] Ressincronização completa envia todo o horizonte configurado.
- [ ] Tipo de UH ou plano sem mapeamento não é enviado e gera notificação de falha de integração via `notifications` (RF-NOT-01).
- [ ] Credenciais cifradas; log de integração redigido.
- [ ] `ApplicationModules.verify()` passa; `reservations` e `rates` não dependem de `distribution`.
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Confirme o pré-requisito (gate do M7 ou a exceção do cabeçalho). Leia SPEC §5.21 e §8.2.17, ARCHITECTURE §12 e o handoff do M5 sobre o padrão de integração (FNRH: outbox, retry, log redigido, painel de saúde). A porta precisa servir a HotelRunner e a Omnibees (D1 em aberto): confira como as APIs públicas dos dois modelam ARI.
- Os três eventos não levam valores: `AvailabilityChanged` só traz tipo e período (o consumidor relê os contadores pela `ReservationsApi.inventory`), `RatesChanged` traz os planos derivados afetados (os derivados são calculados na leitura e não têm linhas próprias; preços efetivos pela `RatesApi.rateCalendar`) e `RestrictionsChanged` os campos mudados (notas `ZenyHotelManager - Módulo reservations (inventário, disponibilidade e reservas)` e `ZenyHotelManager - Módulo rates`). Até aqui não têm consumidor de produção, então o outbox só passa a gravar as publicações quando os listeners desta etapa existirem.
- Semântica das restrições para o channel manager, decidida pelo usuário em 2026-10-20 (nota `ZenyHotelManager - Módulo rates`, "Restrições de venda"): `closed` fecha qualquer noite da estadia; CTA e CTD só na data exata (o CTD é o da data de saída); estadia mínima e máxima "on arrival" (um channel manager que use "through" recebe a da chegada); a restrição do tipo de UH substitui a geral campo a campo; as restrições são de cada plano (o derivado não herda as do base).
- Credenciais com o `FieldCipher`/`EncryptedStringConverter` (nota `ZenyHotelManager - Tipos do kernel`); listeners idempotentes e job com `@SchedulerLock` e uma constante de adiamento no `@IntegrationTest` (notas `ZenyHotelManager - Eventos e jobs` e `ZenyHotelManager - Testes de integração`); o alerta usa o tipo `notifications.integration-failure`, sem dado de hóspede (nota `ZenyHotelManager - Módulo notifications`). A aresta `distribution` → `notifications` já está na tabela da ARCHITECTURE §3.1.
- Pontos de atenção da revisão: ARI fora de ordem sobrescrevendo valor mais novo, envio perdido quando o provedor falha, `reservations` ou `rates` passando a depender de `distribution`, credencial em claro.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Limites de taxa de chamadas do provedor: coalescência e lote por envio, configuráveis.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E08 — Recebimento de reservas e painel de saúde — #pendente

**Objetivo:** receber reservas novas, alteradas e canceladas do channel manager por pull periódico (padrão para servidor local) ou webhook (RF-DIS-04), com confirmação idempotente pelo ID externo, criar ou alterar a reserva pela API de `reservations` com canal de origem, comissão e quem cobra (RF-DIS-05), e entregar log de sincronização, alertas e painel de saúde (RF-DIS-06).

**Por que agora:** completa a trilha de distribuição com o provedor falso; o adaptador real (E09) só troca a ponta.

**Dependências:** E07. Não paralelizável com E09.

**Escopo:**

- `InboundBookingMessage` (ID externo, tipo, payload, recebido em, status, erro) com processamento idempotente.
- Job de pull com ShedLock e endpoint de webhook autenticado, selecionados por configuração (RNF-02).
- Criação, alteração e cancelamento de reservas pela API pública de `reservations`, passando pelos contadores de disponibilidade (overbooking proibido, Q-09); conflito gera alerta e mensagem em erro, não reserva parcial.
- Canal de origem, comissão e quem cobra (H4); cartão virtual da OTA registrado como forma de garantia sem PAN.
- Painel de saúde: últimas sincronizações, pendências, erros e reprocessamento manual de mensagem com falha.

**Fora de escopo:** adaptador real (E09).

**Critérios de aceite:**

- [ ] Reserva nova, alteração e cancelamento chegam por pull e, em outro teste, por webhook, e refletem em `reservations` com canal, comissão e quem cobra.
- [ ] A mesma mensagem recebida duas vezes, ou pelos dois modos, gera uma única reserva e uma única confirmação ao provedor (teste).
- [ ] Reserva que excede a disponibilidade não é criada; a mensagem fica em erro e gera alerta.
- [ ] Webhook sem autenticação → `401` ou `403`, sem efeito.
- [ ] Cartão virtual da OTA registrado só como token/referência, sem número de cartão.
- [ ] Painel de saúde mostra última sincronização, pendências e erros; reprocessamento manual de mensagem com falha funciona e é auditado.
- [ ] ARI não sincronizado aparece no relatório de pendências do fechamento, por `distribution.report_*` (RF-FEC-04).
- [ ] Build, testes e verificação do contrato oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Verificação do contrato → sem diff pendente e sem *breaking change*.

**Revisão humana:** não

**Notas para o plano:**

- Confirme a H4 antes de planejar: a reserva agrupadora já guarda a origem (`OTA` vende no canal `OTA`) e o número externo (`externalId`), mas comissão e quem cobra não aparecem nas notas de tema; se faltarem, acrescente-os à API pública de `reservations` (dependência permitida).
- A `ReservationsApi` tem os caminhos sem permissão feitos para o channel manager: `createBooking` (sem step-up do desconto; o channel manager grava a diária da OTA como diária editada), `cancelReservation` e `confirmReservation(id, method)` (garantia `CARD` só informada, sem dado do cartão até o M7). A alteração da reserva **não** está na API pública (só `PUT /api/v1/reservations/{id}` com `If-Match`): a alteração vinda da OTA precisa de um caminho novo na `ReservationsApi`. A tomada do inventário recusa com `409 ROOM_TYPE_UNAVAILABLE` sem gravar nada (notas `ZenyHotelManager - Módulo reservations (inventário, disponibilidade e reservas)` e `ZenyHotelManager - Módulo reservations (ciclo de vida, alocação, grupos e busca)`).
- O titular e os hóspedes precisam existir no `guests` antes da reserva (`createBooking` recebe ids): a criação do perfil a partir da mensagem da OTA e a busca de duplicado são parte do plano (nota `ZenyHotelManager - Módulo guests`). A aresta `distribution` → `guests` segue a regra por camadas e entra na tabela §3.1 nesta etapa.
- O padrão do webhook vem da M7 E02 (handoff). O webhook é chamado pelo provedor, sem access token de usuário: um endpoint público exige mudar `SecurityConfiguration.PUBLIC_API_ENDPOINTS` e o `ApiSecurityTest`, e o `@Idempotent` (por usuário) não serve: a idempotência é pelo ID externo (nota `ZenyHotelManager - Segurança, autenticação e autorização` e `ZenyHotelManager - Convenções de API`). O painel de saúde e o reprocessamento seguem o padrão de integração do M5 (handoff); o actuator não expõe indicadores novos (nota `ZenyHotelManager - Docker, observabilidade e CI`).
- Pontos de atenção da revisão: reserva duplicada por mensagem repetida ou por pull e webhook ao mesmo tempo, overbooking por reserva de OTA, mensagem com erro descartada sem alerta, dado de cartão da OTA gravado.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Alteração de reserva que muda o tipo de UH sem disponibilidade: mesma regra da reserva nova (erro e alerta), sem alterar parcialmente.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E09 — Adaptador real do channel manager — #bloqueada

**Objetivo:** implementar e homologar o adaptador do channel manager escolhido atrás da porta `ChannelManagerProvider`, com envio de ARI, recebimento de reservas (pull, se o provedor suportar) e confirmação.

**Por que agora:** é a primeira integração real com o channel manager; o hotel abre com OTAs (SPEC §9).

**Dependências:** E08. Independente de E10–E12; conflito de edição possível na configuração de integrações.

**Escopo:** adaptador (a criar em `distribution/infrastructure/`), autenticação, mapeamento de erros, testes de contrato com WireMock a partir da documentação, mapeamentos iniciais de tipos de UH e planos, roteiro de homologação com reserva de teste de ponta a ponta.

**Fora de escopo:** certificação comercial com o fornecedor (prazo externo; registrar no handoff se aplicável).

**Critérios de aceite:**

- [ ] Testes de contrato com WireMock cobrem envio de ARI, recebimento de reservas, confirmação e os erros documentados.
- [ ] Em homologação: ARI enviado aparece no provedor; reserva de teste recebida, alterada e cancelada reflete no sistema sem duplicidade — evidências no handoff.
- [ ] Credenciais só por variável de ambiente ou secret; nada no repositório.
- [ ] Build e testes oficiais passam.

**Validação obrigatória:**

- Comandos oficiais de build e teste → sucesso.
- Roteiro de homologação → evidências registradas (IDs de reserva de teste, sem dados pessoais).

**Revisão humana:** sim

**Notas para o plano:**

- Só planeje com a D1 registrada e as credenciais de homologação disponíveis. O roteiro de homologação (ARI visível no extranet do provedor, reserva de teste recebida, alterada e cancelada) é executado com credenciais fora do repositório e conta como critério, não como passo opcional.
- Leia os handoffs de E07 e E08: o adaptador entra atrás da porta delas e os testes de contrato partem do mesmo WireMock. Sendo a Omnibees, a certificação do conector tem prazo externo (ARCHITECTURE §18).
- Pontos de atenção da revisão: segredo no repositório, erro do provedor tratado como sucesso, mapeamento que envia a disponibilidade de um tipo para outro.

**Bloqueios:**

- **Causa:** o channel manager foi escolhido em 2026-12-03 (D1: HotelRunner), mas não há credenciais de sandbox de PMS; a etapa também depende da E08, ainda `#pendente`.
- **Evidência:** entrevista de decisões de 2026-12-03 (SPEC §10 Q-05); nenhuma credencial entregue.
- **Impacto:** impede o adaptador real e a homologação da distribuição e, por consequência, o gate de inauguração E13.
- **Ação de desbloqueio:** o usuário obtém a conta de sandbox de PMS do HotelRunner (token e `hr_id`) e a entrega fora do repositório; trocar a tag desta etapa para `#pendente` (índice e título). Se a espera atrasar o gate, avalie dividir a etapa em adaptador e homologação, como a H25 do M7.

**Riscos e mitigação:**

- Documentação da API do HotelRunner incompleta em público (`developers.hotelrunner.com`): confirmar caminhos, paginação e confirmação de reservas na sandbox antes do plano.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E10 — Backup contínuo e restauração testada — #concluida

**Objetivo:** cumprir a RNF-07 e a ARCHITECTURE §15.3: backup completo diário e arquivamento contínuo de WAL do PostgreSQL para armazenamento externo, espelhamento do bucket de arquivos e um procedimento de restauração documentado e testado.

**Por que agora:** o hotel não pode abrir sem backup testado, seja na nuvem ou no hotel; o procedimento é o mesmo nos dois casos.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho ou a exceção do recorte de inauguração. Independente de E01–E09; conflito possível em `docker/compose.yaml`.

**Escopo:**

- Serviço `backup` em `docker/compose.yaml` (a criar: hoje só há um comentário no arquivo) com pgBackRest ou WAL-G (H7), configurado por variáveis de ambiente.
- Arquivamento contínuo de WAL e base completa diária para storage externo compatível com S3; em desenvolvimento, um segundo MinIO simula o destino externo.
- Espelhamento do bucket do `storage` para o destino externo.
- Documento `docs/operacao/backup-e-restauracao.md` (a criar) com o procedimento de restauração (ponto no tempo), verificação e periodicidade do teste.
- Script de teste de restauração que sobe um ambiente separado a partir do backup e confere integridade (contagem de registros, migrações aplicadas, readiness `UP`).

**Fora de escopo:** destino externo de produção e credenciais reais (storage S3 da nuvem, pela D2, com credencial do usuário; configurados em E11); métrica e alerta de backup atrasado (ARCHITECTURE §16), que saíram desta etapa no recorte de inauguração e vão para a E18, depois da inauguração.

**Critérios de aceite:**

- [x] `docker compose -f docker/compose.yaml up -d` sobe o serviço `backup`, que faz base completa e arquiva WAL continuamente no destino externo simulado.
- [x] A configuração de arquivamento garante RPO ≤ 1h (intervalo máximo de troca de WAL documentado e testado).
- [x] O bucket de arquivos é espelhado no destino externo.
- [x] O script de restauração recupera, num ambiente separado e sem o volume original, os dados até um ponto no tempo escolhido; readiness `UP` e contagens conferidas; tempo medido abaixo de 4h.
- [x] `docs/operacao/backup-e-restauracao.md` descreve backup, restauração, verificação e periodicidade do teste.
- [x] No ambiente restaurado, um valor cifrado é lido, e um anexo comum e um sensível são baixados a partir do espelho do bucket (teste do script).
- [x] O documento diz onde ficam as chaves `ZENY_ENCRYPTION_KEYS` e JWT fora do servidor, sem as quais a restauração não serve, e que o expurgo da E16 é reaplicado depois de restaurar.
- [x] Nenhum segredo no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- Script de teste de restauração → sucesso, com tempo registrado no handoff.
- Comandos oficiais de build e teste → sucesso.
- `docker compose -f docker/compose.yaml down` ao final.

**Revisão humana:** não (recorte de inauguração, 2026-11-27: o teste de restauração é a evidência, e a etapa não para o lote)

**Notas para o plano:**

- Recorte de inauguração: primeira etapa do recorte. Com a D2 (2026-11-27, VPS na nuvem), o destino de produção é um storage S3 da nuvem, com credencial do usuário, configurada na E11; aqui o destino segue simulado pelo segundo MinIO. A métrica e o alerta de backup atrasado foram para a E18.
- Confirme o pré-requisito (gate do M7, a exceção do cabeçalho ou a do recorte de inauguração) e leia o handoff do M0 E06 sobre o compose. Hipótese H7: registre no handoff a ferramenta escolhida (pgBackRest ou WAL-G).
- O compose, o MinIO (imagem `pgsty/minio`, preparado por `docker/storage/init-storage.sh`), as variáveis sem padrão (`${VAR:?…}`) do `docker/.env`, os dois papéis do banco e as regras de alerta em `docker/prometheus/alerts.yaml` estão nas notas `ZenyHotelManager - Docker, observabilidade e CI` e `ZenyHotelManager - Ambiente, banco, chaves e build`.
- Armadilha: os anexos sensíveis estão cifrados no bucket e várias colunas do banco estão cifradas com o anel `ZENY_ENCRYPTION_KEYS`; uma restauração só é útil com as mesmas chaves (e as JWT), então o procedimento precisa dizer onde elas ficam guardadas fora do servidor.
- Pontos de atenção da revisão: restauração que só funciona com o volume original, segredo do storage no repositório, RPO acima de 1h por configuração de arquivamento, bucket de arquivos fora do backup.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Servidor no hotel sem link estável para cópia externa: alerta de backup atrasado e retenção local até a cópia concluir (sem uso desde a D2, servidor na VPS).
- Sem alerta de backup atrasado até a E18: o procedimento de implantação da E11 manda conferir a idade da última cópia no bucket na verificação diária, e o monitor externo do host fica a cargo do usuário.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e10.md` (3 fatias). Revisão de arquitetura obrigatória (serviços novos de runtime e imagem própria do `db`): **aprovado com notas**, rodada 0, `revisor-arquitetura` em opus, sem Crítico; os 10 Importantes e 2 Menores aplicados no plano sem re-revisão.
- Commits: `8771fcf`, `504d093` (plano e revisão); Task 1 `7fdc125`, `75852f7`, `1a47d0f`; Task 2 `41a1c37`, `86b1cee`; Task 3 `926d8ac`, `4268fb8`; testador `2642381`; correção da revisão final `8330e58`.
- Revisão final (`revisor-seguranca`, opus, `82046a6..4268fb8`): **aprovado com ressalvas**, 0 Crítico, 3 Importantes e 5 Menores, corrigidos numa rodada (`8330e58`, conferida no diff pelo orquestrador; sem re-revisão, porque não houve Crítico): o documento descrevia a E16 como já existente; a seção destrutiva do roteiro não tinha guarda própria (agora `docker/backup/roteiro-guard.sh`); o risco do repositório apagável pela credencial única ficou documentado, com nota para a E11. Testador de etapa: 102 casos sem Docker (`docker/backup/test/run-backup-selftest.sh`), 0 vermelhos.
- Critérios verificados:
  - gate `./gradlew build` no `4268fb8`: BUILD SUCCESSFUL in 36m 22s, 5679 testes, 0 falhas; o gate final roda no commit de fechamento desta etapa e o resultado vai na mensagem do merge na `main`; `api/`, `src/` e lockfiles sem mudança desde `82046a6` (contrato intacto);
  - `docker/backup/run-backup-test.sh` (ponta a ponta, projeto Compose próprio): 188 conferências, 0 falhas, em 6m25s (no `8330e58`) e 7m13s (no `4268fb8`). Base completa no destino simulado, repositório cifrado (`aes-256-cbc`). RPO: segmento arquivado em ~306 s com `archive_timeout=300`, sem `pg_switch_wal()`. O `db` e o `backup` recusam `ZENY_BACKUP_ARCHIVE_TIMEOUT` 0, 3601, 7200 e `abc`. Espelho versionado com expiração em 30 dias, usuário de leitura sem escrita, recusa do `--remove` com origem vazia. **Restauração em ponto no tempo em 34 s** (47 s no `4268fb8`; limite 14400 s), num segundo projeto, sem os volumes originais (apagados e conferidos), `db` restaurado com `archive_mode=off`, marcador posterior a `T` ausente, contagens e `flyway_schema_history` iguais, CPF cifrado lido, anexos comum e sensível baixados com o mesmo sha256, varredura de segredos limpa nos dois projetos. Autotestes: `lib-selftest` 33/0, `lib-edge-selftest` 27/0, `run-gate-selftest` 43/0, `roteiro-guard-selftest` 7/0;
  - `check_test_integrity.py --base 82046a6`: sem apontamento. `osv-scanner` 2.7.1 (`-L` nos dois lockfiles): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, iguais ao M7. A imagem do `db` tem os mesmos totais da `postgres:18` (a camada do pgBackRest não acrescenta vulnerabilidade conhecida);
  - `docker compose … down` ao final: os scripts derrubam os projetos por `trap` (0 contêineres, volumes e redes nos dois).
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis):
  - H7: **pgBackRest** 2.60.1 do repositório PGDG (assinado, já presente na `postgres:18`), e não WAL-G (binário do GitHub). O `db` passa a usar a imagem própria `zeny-postgres` (`docker/postgres/Dockerfile`).
  - Topologia: o `backup` é *sidecar* do `db` (volume de dados somente leitura e socket compartilhados), sem servidor TLS do pgBackRest.
  - Destino simulado (`backup-target`, `backup-target-certs`, `backup-target-init`) no profile Compose `backup-target-local`, ligado por `COMPOSE_PROFILES` no `docker/.env`. Em produção (E11), basta não ligar o profile e apontar `ZENY_BACKUP_S3_*` para o S3 da nuvem.
  - Espelho com `mc mirror --watch --remove` e versionamento, com expiração das versões não correntes em 30 dias (`ZENY_BACKUP_FILES_NONCURRENT_DAYS`). O dado expurgado fica até 7 bases no backup e 30 dias no espelho (documento, seção do expurgo).
  - Políticas S3 ampliadas para o `mc mirror --watch`: `s3:ListenBucketNotification` no usuário de leitura da origem; `s3:GetBucketVersioning` e `s3:ListBucketVersions` no usuário do destino.
  - Uma credencial só do destino, com `DeleteObject`, para o pgBackRest e o espelho: risco documentado; a decisão de imutabilidade fica para a E11.
- Notas para a próxima etapa:
  - **E11 (produção na VPS):** apontar `ZENY_BACKUP_S3_ENDPOINT`/`_PORT`/`_BUCKET`/`_REGION`/`_ACCESS_KEY`/`_SECRET_KEY` para o S3 da nuvem e deixar `COMPOSE_PROFILES` sem `backup-target-local`. `ZENY_BACKUP_S3_CA_FILE` cai no bundle do sistema (`/etc/ssl/certs/ca-certificates.crt`). O estilo de URI está fixo em `path` (`compose.yaml`) e pode precisar virar variável no S3 da nuvem. Ligar Object Lock ou versionamento com retenção no bucket do repositório e separar as credenciais do pgBackRest e do espelho. Configurar o versionamento e a expiração do bucket do espelho no S3 da nuvem. Guardar `ZENY_ENCRYPTION_KEYS`, `ZENY_JWT_KEYS`, `ZENY_BACKUP_CIPHER_PASS` e a credencial do destino fora do servidor (documento, "Chaves fora do servidor"). Rodar `docker/backup/run-backup-test.sh` na VPS antes de abrir.
  - **E16:** atualizar o trecho "Expurgo" de `docs/operacao/backup-e-restauracao.md` quando o job entrar (hoje a reaplicação depois de restaurar é manual, pelos fluxos de `guests` e `files`).
  - **E18:** alerta de idade da última base e do último WAL; o healthcheck do `backup` só diz que a primeira base existe.
  - Um `docker/.env` antigo precisa das variáveis novas (`ZENY_BACKUP_*`, `ZENY_STORAGE_MIRROR_*`, `COMPOSE_PROFILES`): o `config` falha nomeando as obrigatórias, e sem `COMPOSE_PROFILES` e `ZENY_BACKUP_S3_CA_FILE` o arquivamento falha (README).
  - O "depois de restaurar" (nova base na nova linha do tempo, religar o arquivamento) está documentado, mas o script não o exercita. O tempo medido (34–47 s) é de uma base de ~30 MB: medir de novo com dados reais.

---

## E14 — Migrações fora da `api` — #concluida

**Objetivo:** rodar as migrações Flyway num container de uso único, com o dono dos schemas, e tirar da `api` as credenciais `ZENY_DB_MIGRATION_*`.

**Por que agora:** é dívida de segurança do M1 E04 (decisão do usuário, 2026-10-14) e estava presa à E11, bloqueada pela Q-06, sem depender de nuvem ou hotel. Até aqui, um processo exposto à rede guarda as credenciais de quem pode alterar qualquer schema.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho.

**Escopo:** `docker/compose.yaml`, imagem, profiles e documentação do ambiente; o dono dos schemas deixa de ser o superusuário do container onde o modelo de implantação permitir; testes e gates anteriores continuam funcionando com o caminho novo. Desde a extensão do recorte de inauguração (2026-11-28), com a E11 já concluída, também o procedimento de implantação dela, que supõe as migrações aplicadas pela `api`: `docker/compose.prod.yaml`, o pré-voo e o teste TLS em `docker/prod/`, `docs/operacao/implantacao.md` (instalação, atualização, rollback e riscos aceitos) e `docs/operacao/checklist-inauguracao-minima.md`.

**Fora de escopo:** a implantação na VPS, que fica com o usuário. (Até 2026-11-28 o procedimento de implantação da E11 ficava fora; com a E11 concluída, a E14 o atualiza, como diz o Escopo.)

**Critérios de aceite:**

- [x] `docker compose -f docker/compose.yaml up -d --build` aplica as migrações antes de a `api` subir, e a `api` não sobe com migração pendente.
- [x] O ambiente do container `api` não tem `ZENY_DB_MIGRATION_*` (`docker inspect`).
- [x] A `api` no profile `prod` não executa Flyway e conecta só com o papel restrito; o `DatabaseRoleGuard` continua passando.
- [x] No compose de produção, o dono dos schemas não é o superusuário do container, ou o handoff registra por que o modelo não permite.
- [x] A versão anterior da `api` sobe com uma migração aditiva mais nova aplicada: a conferência não impede o rollback de versão (teste).
- [x] Migração com falha impede a `api` de subir e deixa o erro no log do container de migração.
- [x] `./gradlew bootRun` no profile `local` e os testes de integração seguem funcionando, com o caminho documentado.
- [x] O override de produção, o pré-voo e o teste TLS de `docker/prod/` usam o container de migração, e `docs/operacao/implantacao.md` e o checklist mínimo descrevem o caminho novo e deixam de listar a E14 entre os riscos aceitos.
- [x] Nenhum segredo no repositório; build e testes oficiais passam; `README.md` e captura de atualização do brain atualizados.

**Validação obrigatória:**

- `./gradlew build` → sucesso.
- `docker compose -p` isolado `-f docker/compose.yaml up -d --build` → readiness `UP`; `down -v` em seguida.

**Revisão humana:** não. Decisão do usuário em 2026-11-28: as cadeias de lotes rodam sem ele, e o lote não para nesta etapa. A revisão do procedimento de migração (o caminho novo em `docs/operacao/implantacao.md` e no checklist mínimo) acontece antes de implantar, pela lista "Revisões antes de implantar" do `docs/roadmaps/README.md`; o handoff aponta o que revisar.

**Notas para o plano:** ARCHITECTURE §11 e §15.1; nota `ZenyHotelManager - Ambiente, banco, chaves e build` (dois papéis do banco e a dívida). A ARCHITECTURE §15.1 deixa de listar a pendência na mesma mudança.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Banco já criado com o dono antigo: documentar o caminho no `README.md`; antes da inauguração não há dado real a preservar.

**Rollback / migração:** muda só o processo de implantação; voltar é restaurar a variável e o Flyway no boot, sem efeito nos dados.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e14.md`. Revisão de arquitetura **aprovada com notas** (rodada 0, `revisor-arquitetura` em opus): 0 Crítico, 7 Importantes e 2 Menores, todos aplicados no plano sem re-revisão (Flyway em `validate` sempre com o DataSource da aplicação, inclusive no `local`; `locations` preservadas para as migrações de teste; inicializadores de teste em `migrate`; recusa de dono superusuário; banco antigo só com `down -v`; `Riscos:` com autorização e a Task 1 como fatia crítica; decisões registradas na ARCHITECTURE). `Riscos:` dado pessoal ou segredo; autenticação ou autorização (papéis e privilégios do banco).
- Commits (`5546f86..a6490ec`, branch `roadmap/m8-restaurante-distribuicao`): `a04fc03` e `54b79d4` plano e revisão; `0126b22` modo `zeny.flyway.mode` (`ZENY_FLYWAY_MODE`: `validate` padrão, `migrate` no `local`), `ZenyFlywayConfiguration`, `MigrationMain` (ponto de entrada sem Spring, recusa dono superusuário), `GRANT SELECT` em `shared.flyway_schema_history` (`V2026_11_28_1900`), `05-create-migration-role.sh` e `springBoot.mainClass` (Task 1, opus high); `72e2a37` serviço `migrate`, `ZENY_DB_ADMIN_*`, override de produção, pré-voo, teste TLS, restauração e gates (Task 2); `b0a584f` README, `docs/operacao/` e ARCHITECTURE §11, §15.1 e §18 (Task 3); `cc72237` isolamento do logging dos contextos do `FlywayModeTest` (gate vermelho do fim da construção: o `ScheduledJobErrorLogTest` herdava o console ECS por ordem de testes); `b62c599` e `f787643` testador de etapa (`MigrationEntryPointAttackTest`, `ComposeDatabaseCredentialsTest`, chave `zeny.flyway.mode` no `EndOfDayDatabaseHardeningTest`); `8fe7dbc`, `c5d5864` e `a6490ec` rodada de correção.
- Revisão final (`revisor-seguranca`, opus, `5546f86..cc72237`): **With fixes**, 0 Crítico, 1 Importante, 5 Menores; testador de etapa (opus high): 1 defeito. Corrigidos na rodada única: I1 (o procedimento de atualização prometia a `api` anterior no ar com o `migrate` falhando, falso no Compose v2; agora `$DC run --rm --no-deps migrate` com a tag nova antes do `up -d`, conferido numa pilha isolada: com senha errada sai 1 e a `api` anterior segue com o mesmo container, healthy); M1 (comentários do caminho manual removido e do `psql` do dono); M2 (`migrate` nas varreduras de vazamento dos gates e do backup); M3 = defeito D1 do testador (a `MigrationMain` levava o DETAIL do PostgreSQL, com valores de linha, ao log; agora `logServerErrorDetail=false`, provado pelo teste do testador); M4 (rollback para antes da E14 e passagem do ensaio pré-E14 documentados como recriar o banco). Teste de controle do testador contestado pelo desenvolvedor (fixava o vazamento) e corrigido pelo próprio testador (`c5d5864`). Sem Crítico, sem re-revisão; Importante conferido no diff.
- Critérios verificados (gate no HEAD `a6490ec`: `./gradlew build` → `BUILD SUCCESSFUL in 25m 4s`, 5751 testes, 0 falhas, 0 pulados; `.github/scripts/check-api-breaking.sh main` → `No changes detected`; `osv-scanner` 2.7.1 com `-L gradle.lockfile -L buildscript-gradle.lockfile`, 430 + 74 pacotes → `No issues found`; `check_test_integrity.py --base 5546f86` → 1 apontamento justificado: o desenvolvedor retirou o `@Disabled` do teste do testador que provava o D1, como pedido na correção):
  - migrações antes da `api` e `api` sem subir com pendência: pilha isolada `-p zeny-e14` (`migrate` `Exited (0)` antes da `api`, readiness `UP`; segundo `up` reexecuta o `migrate` com 0) e `FlywayModeTest` `validate mode refuses to boot with a pending migration`;
  - `api` sem `ZENY_DB_MIGRATION_*`: `docker inspect` na pilha isolada e no teste TLS completo; `ComposeDatabaseCredentialsTest` sobre o `docker compose config` de quatro combinações de arquivos;
  - `api` no `prod` só com o papel restrito: em `validate` o Flyway só lê o histórico (`validate()`, sem `migrate`) pelo DataSource da aplicação, e o `DatabaseRoleGuard` passa (`FlywayModeTest` `validate mode boots with the application role…` e `an explicit validate mode wins over the local profile`, que confere o `current_user`). Interpretação registrada: "não executa Flyway" = não migra; a leitura do histórico é o que impede subir com migração pendente;
  - dono não superusuário no compose de produção: `rolsuper = f` na pilha isolada; `MigrationMainTest` `migrations apply with a non superuser schema owner`; `MigrationEntryPointAttackTest` (sem atributo privilegiado, não é dono do banco);
  - rollback: `FlywayModeTest` `validate mode tolerates a newer additive migration already applied` e `MigrationMainTest` `an older entry point succeeds over a newer additive migration`;
  - migração com falha: `MigrationMainTest` `a failing migration returns 1 and logs the error`; na pilha isolada, com a senha errada, `migrate` sai 1, erro no log sem a senha, `api` não iniciada;
  - `local` e testes de integração: toda a suíte de integração sobe o contexto no profile `local` em modo `migrate` (5751 testes); o `./gradlew bootRun` em si **não foi executado** nesta etapa (o caminho está no README);
  - override, pré-voo e teste TLS: `preflight-selftest.sh` 238 casos, 0 falhas; teste TLS completo (17 + 89 conferências, 0 falhas, `migrate` saída 0); `docs/operacao/implantacao.md` e o checklist mínimo sem a E14 entre os riscos aceitos;
  - sem segredo no repositório (revisão final); README atualizado; captura do brain publicada: `00 Inbox/2026-11-28 - ZenyHotelManager - atualização m8-restaurante-distribuicao E14 - 1dc086aa.md` (notas Ambiente, Docker, Schemas, Estado por marco e hub).
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis):
  - **Três papéis no banco, com `ZENY_DB_ADMIN_*` novo** para o superusuário do cluster (o pgBackRest precisa dele, e o dono deixa de ser superusuário). Prós: a `api` e o `migrate` não têm superusuário. Contras: mais um par de variáveis no `docker/.env` da VPS e o banco do ensaio pré-E14 precisa ser recriado. Desfazer: voltar o `POSTGRES_USER` para o dono (perde o critério do dono não superusuário).
  - **`SELECT` do papel da aplicação em `shared.flyway_schema_history`** (reverte a decisão do M1 de deixar o histórico só com o dono), necessário para a `api` recusar subir com migração pendente. Prós: rollback e conferência sem credencial de migração. Contras: a `api` lê o histórico (só lê; escrita testada como negada).
  - **Ponto de entrada de migração sem Spring**, na mesma imagem (descartados o Flyway CLI, que duplicaria a configuração, e a aplicação inteira em outro profile, que levaria chaves de cifragem e JWT ao container de migração).
  - **Atualização em dois passos** (`run --rm --no-deps migrate` e depois `up -d`). O que revisar antes de implantar (lista "Revisões antes de implantar"): `docs/operacao/implantacao.md` (Instalação, Atualização passo 4, Rollback e o bloco "Do ensaio de antes da E14 para a E14") e `docs/operacao/checklist-inauguracao-minima.md`; o `docker/.env` da VPS ganha `ZENY_DB_ADMIN_USERNAME`/`ZENY_DB_ADMIN_PASSWORD`, e um banco de ensaio criado antes da E14 é recriado.
- Notas para a próxima etapa:
  - **Dívida:** (1) `docker/postgres/initdb/05-create-migration-role.sh`: os caminhos de erro (só uma variável; nome igual ao `POSTGRES_USER`) só foram conferidos à mão, sem autoteste de shell (M5 da revisão final); (2) `ProductionProfileApiTest` (fora do diff) deixa `CONSOLE_LOG_STRUCTURED_FORMAT=ecs` como propriedade do sistema da JVM de teste, o mesmo risco de ordem que derrubou o gate desta etapa (o testador sugere uma extensão JUnit que restaure essas propriedades); (3) o testador não atacou o compose real, a recusa de nomes iguais nos scripts `05-`/`10-`, o `preflight.sh` além do autoteste e dois `migrate` simultâneos.
  - A migração nova é `V2026_11_28_1900`: o M7 renumera as dele acima da maior da `main` no merge.
  - A E16 (última do recorte) parte do procedimento novo; a tag `inauguracao-2026-12-03` sai no merge dela, ou, se a linha de corte chegar antes, no merge desta etapa.
---

## E15 — Re-cifragem de todos os valores cifrados — #pendente

**Objetivo:** garantir que qualquer chave do anel `ZENY_ENCRYPTION_KEYS` possa sair de uso, com um job de re-cifragem para cada valor cifrado que ainda não tem um.

**Por que agora:** hoje só os documentos de hóspede têm job (`GuestDocumentRekeyJob`). Sem os demais, uma chave comprometida em produção não pode ser retirada sem perder dado; e a ARCHITECTURE §8.3 deixa isso como pendência do M8.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho.

**Escopo:** todo valor cifrado em nível de campo ou de conteúdo. Conhecidos em 2026-11-06: `guests.guest.sensitive_data`, `files.stored_file.original_name`, `notifications.push_device.token`, os anexos sensíveis no bucket, `guests.guest.dietary_restrictions`, `guests.guest.gender_description` (M5 E15), `fnrh.settings` e `fnrh.requester`; o conteúdo de impressão da M5 E10 e as credenciais de M7 e M8 entram pela lista obtida na etapa.

**Fora de escopo:** a rotação das chaves JWT, que já tem caminho próprio; a troca do algoritmo de cifragem.

**Critérios de aceite:**

- [ ] Um teste percorre todos os usos de `FieldCipher`, `EncryptedStringConverter`, `ContentCipher` e `TokenSealer` e falha se um deles não tem job de re-cifragem nem exceção registrada (como um valor de vida curta).
- [ ] Depois dos jobs, nenhum valor fica com a chave antiga, e retirar essa chave do anel não quebra nenhuma leitura (teste).
- [ ] Índices cegos continuam achando os registros depois da re-cifragem.
- [ ] Os jobs são idempotentes, retomáveis e com ShedLock; falha num registro não perde o valor original.
- [ ] Cada execução vai à trilha com contagens, sem dado pessoal, e o progresso aparece em métrica.
- [ ] O procedimento de rotação fica em `docs/operacao/` (a criar) e a ARCHITECTURE §8.3 deixa de listar a pendência.
- [ ] Build e testes oficiais passam.

**Validação obrigatória:**

- `./gradlew build` → sucesso.

**Revisão humana:** sim

**Notas para o plano:** modelo no `GuestDocumentRekeyJob`; nota `ZenyHotelManager - Ambiente, banco, chaves e build`, "Chaves de cifragem". Antes da E10, os backups não entram na conta; depois, um backup antigo só restaura com a chave antiga: o procedimento diz por quanto tempo guardá-la.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Erro de re-cifragem é perda de dado: gravar só depois de decifrar e conferir o valor novo, registro a registro; rodar com backup recente.

**Rollback / migração:** a chave antiga só sai do anel depois da conferência; até lá, tudo continua legível.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E16 — Expurgo dos dados sensíveis da FNRH — #concluida

**Objetivo:** expurgar raça/cor e deficiência no prazo da Q-07 (padrão: 30 dias após o check-out, configurável), por um job semanal, antes de o hotel receber o primeiro hóspede real (RN-19).

**Por que agora:** a inauguração é neste marco e o dado passa a ser coletado nela; a automação completa de retenção só vem no M10. Decisão do usuário em 2026-11-06 (`docs/superpowers/specs/2026-11-06-revisao-arquitetura-roadmaps-design.md`, R4).

**Recorte de inauguração (decisão revisável do coordenador, 2026-11-27; atualizada em 2026-11-28):** em 2026-11-27, a etapa saiu do recorte de 03/12. A decisão R4 de 2026-11-06 dizia "antes do primeiro hóspede real"; com a inauguração em 03/12, ela passa a valer como **prazo-limite de 2026-12-20** para concluir a etapa. Prós: o prazo do expurgo (Q-07: 30 dias depois do check-out) só vence no começo de janeiro para os primeiros hóspedes; a etapa é irreversível e exige a revisão do usuário, o que pararia o lote na semana da inauguração; o recorte fica com as etapas sem as quais o hotel não opera. Contras: o hotel coleta raça/cor e deficiência sem a rotina de expurgo pronta, contra a letra da R4; se a etapa passar de 2026-12-20, o primeiro expurgo pode vencer antes de o job existir (a contingência é a anonimização manual, que já apaga esses dados). Revisável pelo usuário.

**Atualização de 2026-11-28 (extensão do recorte):** a etapa entra na segunda leva do recorte, por último (depois de E18, E17 e E14), porque é irreversível e tem "Revisão humana: sim". Ela pode ser concluída antes de 03/12, mas a primeira execução real do expurgo só acontece depois que o usuário revisar a simulação: até essa revisão, a versão implantada não apaga dado em produção. O prazo-limite de 2026-12-20 continua valendo se ela não couber antes da linha de corte. Revisável pelo usuário.

**Atualização de 2026-11-28 (cadeia automática):** por decisão do usuário, a etapa passa a ter "Revisão humana: não", e o lote não para nela. A irreversibilidade continua sob controle dele: o job nasce em modo simulação ou desligado em produção até ele ligar (critério abaixo), e a simulação é revisada antes da primeira execução real, pela lista "Revisões antes de implantar" do `docs/roadmaps/README.md`.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho.

**Escopo:** `guests`, que guarda o dado (`sensitive_data`), com o job, o prazo em configuração e a porta que informa a data do último check-out, implementada por `reservations`; uma segunda porta, implementada por `fnrh`, informa se há submissão pendente do hóspede.

**Fora de escopo:** anonimização de perfis por prazo e retenção da trilha (M10 E13).

**Critérios de aceite:**

- [ ] Depois do prazo, os dados sensíveis são apagados; antes do prazo, não (teste com `MutableClock`).
- [ ] Hóspede hospedado, ou com submissão a enviar ou em nova tentativa, não é expurgado; entra na execução seguinte em que a condição acabar (teste).
- [ ] Submissão `FAILED` ou `INVALID` segura o expurgo só até um teto configurável; passado o teto, o dado é expurgado mesmo assim e o caso fica na lista de pendências da FNRH (teste).
- [ ] O expurgo retido aparece em métrica e gera alerta.
- [ ] Reexecutar o job não muda nada; ele não roda em paralelo (ShedLock).
- [ ] Modo simulação lista as contagens sem escrever, sob permissão própria.
- [ ] No profile `prod` e no override de produção, o job nasce em modo simulação ou desligado e só apaga dado depois que o usuário o liga por configuração do host; `docs/operacao/implantacao.md` diz como rodar a simulação, revisá-la e ligar o job (teste do padrão ou inspeção do override, registrada no handoff).
- [ ] Cada execução vai à trilha com contagens, sem dado pessoal.
- [ ] Hóspede expurgado que volta tem os dados pedidos de novo: a validação local da FNRH acusa `REQUIRED`, sem erro de decifragem (teste).
- [ ] `guests` não depende de `reservations` nem de `fnrh` (`ModularityTest`); a ARCHITECTURE §13 e a SPEC §9 refletem a decisão.
- [ ] Build, testes e verificação do contrato passam.

**Validação obrigatória:**

- `./gradlew build` → sucesso.
- `.github/scripts/check-api-breaking.sh` → nenhuma mudança `ERR` em `/api/v1`.

**Revisão humana:** não. Decisão do usuário em 2026-11-28: as cadeias de lotes rodam sem ele. A revisão acontece antes de implantar (lista "Revisões antes de implantar" do `docs/roadmaps/README.md`): o usuário revisa a simulação antes da primeira execução real, e o job fica em simulação ou desligado em produção até ele ligar; o handoff aponta o que revisar e como ligar.

**Notas para o plano:**

- RN-19, RN-20 e Q-07. A revisão do usuário antes de ligar o job cobre o prazo: a Q-07 segue no padrão da SPEC até ele confirmar.
- Nota `ZenyHotelManager - Módulo guests`: a anonimização manual já apaga esses dados e a porta `GuestActiveStayCheck` é o modelo de inversão. O `fnrh` não guarda esses dados, por critério da M5 E08.
- Decida com registro: hóspede com reserva futura, e se a descrição de gênero (M5 E15) segue o mesmo prazo.
- O dado expurgado continua nos backups até a retenção deles vencer: o prazo fica em `docs/operacao/backup-e-restauracao.md` (E10) e no checklist de inauguração, e a restauração reaplica o expurgo.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Expurgo é irreversível: modo simulação, job em simulação ou desligado em produção até o usuário ligar e revisão da simulação antes de implantar; a primeira execução real só depois da simulação revisada pelo usuário.

**Rollback / migração:** irreversível por desenho; o único caminho de volta é restaurar um backup.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e16.md`. Revisão de arquitetura (`revisor-arquitetura`, opus, uma rodada): **aprovado com notas**, 0 Crítico, 10 Importantes e 6 Menores, aplicados no plano antes da execução (seção "Revisão de arquitetura" do plano).
- Ajustes ao código (sincronização restrita à etapa): (1) o `guests` não conhece o fuso do hotel (só depende de `shared` e `files`), então o prazo é calculado em instantes (último check-out ou `sensitive_data_recorded_at`, + 30 dias); (2) a submissão da FNRH é por reserva, não por hóspede, e com a integração desligada fica `PENDING` para sempre (E19): a retenção olha a cabeça da fila de cada reserva do titular e não vale sem a integração configurada; (3) todo `@Scheduled` do projeto é `fixedDelay`, sem cron: o job é `interval: P7D`; (4) critério "a validação local acusa `REQUIRED`": o validador acusa `person.race`/`REQUIRED`, que o envio leva como o erro neutro `person.sensitiveData`/`INVALID_VALUE` (decisão de privacidade do M5), mais `person.genderDescription`/`REQUIRED`; a deficiência nula não é exigida; (5) `PermissionCode` não aceita hífen: a permissão é `guests.purge.simulate`.
- Commits (`28c8209..5e34041` + fechamento, branch `roadmap/m8-restaurante-distribuicao`): `9144817` e `82f3514` plano e revisão; `576a6fc` Task 1 (portas `GuestStayHistory` e `GuestFnrhPurgeHold` em `guests/GuestsRetention.kt`, migração aditiva `V2026_11_28_2000__add_guest_sensitive_data_recorded_at.sql`, `GuestSensitiveDataPurgeService`, `GuestSensitiveDataPurgeJob` com ShedLock `guests-sensitive-data-purge`, modos `OFF`/`SIMULATE`/`PURGE`, trilha `guests.sensitive-data-purge.run`, gauges `held{reason}` e `past-cap`); `707efbe` Task 2 (`ReservationsGuestStayHistory`, `ReservationsApi.reservationIdsOfGuests`, `FnrhGuestPurgeHold`, teste ponta a ponta); `d34201c` Task 3 (`GET /api/v1/guests/sensitive-data-purge/simulation`, alertas, `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` no override, `docs/operacao/`, ARCHITECTURE §13, SPEC); `c73b3da` testador de etapa (`GuestSensitiveDataPurgeAttackTest`, 9 testes); `abad0c6` rodada de correção; `5e34041` asserção do `CardNumberGuardApiTest` tornada específica (testador); `de57308` e o commit de fechamento, handoff.
- Revisão final (`revisor-seguranca`, opus, `28c8209..d34201c`): **aprovado com ressalvas**, 0 Crítico, 1 Importante, 6 Menores; testador de etapa (opus high): verde, 0 defeitos. Corrigidos na rodada única (`abad0c6`): I1 (falha do expurgo e job parado sem sinal: gauges `zeny.guests.sensitive-data.purge.failed` e `...purge.last-run`, alertas `ZenyGuestSensitiveDataPurgeFailed` e `ZenyGuestSensitiveDataPurgeNotRunning`), M1 (permissão `guests.purge.simulate`), M2 (texto do `REQUIRED` na ARCHITECTURE), M3 (teste renomeado ao que prova; a corrida real é o teste do testador), M4 (alerta de teto documentado). M5 e M6 por ruling (abaixo). Sem Crítico, sem re-revisão; o Importante foi conferido no diff.
- Critérios verificados: gate do fechamento no HEAD `5e34041`: `./gradlew build` → `BUILD SUCCESSFUL in 25m 44s`, 5808 testes, 0 falhas, 0 pulados; `.github/scripts/check-api-breaking.sh main` (em `abad0c6`; depois só mudou um teste) → `Nenhuma mudança incompatível (nível ERR) em /api/v1`; `osv-scanner` 2.7.1 com `-L gradle.lockfile -L buildscript-gradle.lockfile`, 430 + 74 pacotes → `No issues found` (nenhum lockfile mudou); `check_test_integrity.py --base 28c8209` → nenhum apontamento (avisos `SEM_SOUL` só nos dois commits do plano). O gate depois da correção (`abad0c6`) ficou vermelho num teste antigo, `CardNumberGuardApiTest`: a asserção contava `LIKE '%4111%'` na trilha do banco de teste inteiro e casou com o UUID `…-d4111502b41d` do fólio do próprio teste, sem vazamento; o testador a tornou específica (`5e34041`: o número inteiro nos valores de texto de antes e depois), e o gate do fechamento passou.
  - Depois do prazo apaga, antes não (`MutableClock`): `GuestSensitiveDataPurgeTest` (`purges after retention and not before`) e o ataque de T+30d menos 1 µs.
  - Hospedado e submissão a enviar/em nova tentativa retêm e entram na execução seguinte: `GuestSensitiveDataPurgeTest`, `FnrhSensitiveDataPurgeEndToEndTest`.
  - `FAILED`/`INVALID` só até o teto, e o caso segue na lista de pendências da FNRH: `FnrhGuestPurgeHoldTest`, `FnrhSensitiveDataPurgeEndToEndTest`.
  - Retido em métrica e alerta: gauges `held{reason}`, `past-cap`, `failed`, `last-run`; `docker/prometheus/test/run-rules-test.sh` → OK (relatório da correção).
  - Reexecução sem efeito e ShedLock: `rerun changes nothing`, `runs once under ShedLock`.
  - Simulação sem escrita, sob permissão própria: `GuestSensitiveDataPurgeApiTest` e os ataques de 401, token de agente e escopo.
  - `prod` e override em `SIMULATE`: `ProductionProfileApiTest` e `ComposeProductionPurgeModeTest` (`docker compose config`); `docs/operacao/implantacao.md`, seção "Expurgo dos dados sensíveis da FNRH" (simular, revisar, ligar com `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=PURGE`, voltar).
  - Trilha por execução com contagens, sem dado pessoal: `audit has counts and no personal data`.
  - Expurgado que volta tem os dados pedidos de novo, sem erro de decifragem: `returning purged guest gets REQUIRED without decrypt error` (ajuste 4).
  - `guests` sem depender de `reservations` nem de `fnrh`: `ModularityTest` no gate; ARCHITECTURE §13 (`guests-sensitive-data-purge`) e SPEC RN-19/§9 atualizadas.
  - Backups: `docs/operacao/backup-e-restauracao.md` (o dado fica nos backups até a retenção deles; a primeira execução do job em `PURGE` depois da restauração o reaplica) e o checklist mínimo de inauguração.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis; nenhuma de arquitetura espera resposta):
  - **D-E16-1:** prazo contado do maior entre o último check-out e a gravação do dado (`sensitive_data_recorded_at`). Os perfis anteriores à coluna usam `created_at`: ao ligar o `PURGE`, os com mais de 30 dias saem na primeira execução.
  - **D-E16-2:** reserva futura não retém (minimização; o dado é pedido de novo na chegada). Alternativa: reter até a chegada.
  - **D-E16-3:** a descrição de gênero (M5 E15) segue o mesmo prazo.
  - **D-E16-4 (I5 da revisão de arquitetura):** com a FNRH **não configurada, nenhuma submissão retém** (sem isso, nada seria expurgado em produção; reter dobraria o prazo para 60 dias). Contra: quando a FNRH for ligada, as submissões antigas desses hóspedes vão a `INVALID` por dado obrigatório ausente. Alternativa: tratar como `CAPPED` e aceitar 60 dias.
  - **D-E16-4:** cabeça `FAILED`/`INVALID` retém a reserva inteira só até o teto (`fnrh-hold-cap`, 30 dias depois do vencimento); passado o teto, o dado sai e a submissão segue na lista de pendências da FNRH.
  - **D-E16-7:** produção nasce em `SIMULATE` (o job conta e grava na trilha toda semana, sem apagar).
  - Permissão nova `guests.purge.simulate`, só `ALL`, sugerida ao modelo do Gerente; roles já criadas precisam recebê-la à mão (`implantacao.md`).
- Revisão antes de implantar (lista "Revisões antes de implantar" do `docs/roadmaps/README.md`): rodar a simulação (`GET /api/v1/guests/sensitive-data-purge/simulation`, permissão `guests.purge.simulate`) e ler a entrada semanal `guests.sensitive-data-purge.run` da trilha; conferir as contagens; só então `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE=PURGE` no host. Rodar também `docker/prod/run-tls-test.sh`, cujo pré-voo novo só passou em `bash -n` (M5 da revisão final).
- Tag de inauguração: a E16 é a última etapa do recorte (segunda leva concluída); a tag anotada local `inauguracao-2026-12-03` é criada no commit de merge deste lote na `main` (`git rev-list -n 1 inauguracao-2026-12-03`), sem push. O gate do projeto rodou verde na árvore de código desse merge (a `main` não andou desde `28c8209`; depois do gate só entrou o commit de fechamento, só `.md`).
- Notas para a próxima etapa:
  - **Dívida:** (1) o testador não atacou a corrida real com check-in e com mesclagem (possível deadlock entre o `FOR UPDATE` do expurgo e a trava do `reservations`, na mesma ordem da anonimização), a mesclagem pela API mexendo em `recorded_at` nem o check-out parcial ponta a ponta; (2) `GuestSensitiveDataPurgeTest` zera o dado sensível de todos os perfis do banco de teste no `@BeforeEach` (não afeta outras classes; a suíte roda em série); (3) o teste ponta a ponta chama o serviço, não o job; (4) o alerta `ZenyGuestSensitiveDataPurgedPastCap` fica disparado até a execução semanal seguinte; (5) `PUT /{id}/sensitive-data` concorrente com o expurgo termina em `OptimisticLockingFailureException` (sem perda silenciosa de dado).
  - Os dois commits do plano (`9144817`, `82f3514`) têm o trailer `Soul: orquestrador` fora do bloco final (aviso `SEM_SOUL` justificado pela revisora).
  - Concluído o recorte, a "Escolha" volta à ordem do documento com o pré-requisito do cabeçalho: E01–E08, E12 e E15 exigem M7 E01–E08 `#concluida` (hoje E04–E08 do M7 seguem pendentes).

---

## E17 — Cadeia de dependências pronta para produção — #concluida

**Objetivo:** fechar antes da operação real os riscos de dependência que os lotes do M5 deixaram com prazo.

**Por que agora:** a decisão M5 E14 (a) aceitou o `opentelemetry-api` 1.62.0 (GHSA-ccrj-gw8r-854m, alcançável sem autenticação) só até a operação real, e as decisões M5 E13 (c) e (d) indicaram o M8 para reavaliar scanner no CI e checksums. Nenhuma tinha etapa dona. Desde 2026-11-21 (H8 b do M7, decisão do usuário), a etapa também é dona dos demais advisories anteriores ao M7, conferidos com `osv-scanner` nos lockfiles nessa data (0 Critical, 0 High): `commons-lang3` 3.16.0 só no `buildscript-gradle.lockfile` (GHSA-j288-q9x7-2f5v, Medium, corrigido na 3.18.0) e `logback-core` 1.3.16 só na configuração `ktlint` do `gradle.lockfile` (GHSA-jhq6-gfmj-v8fx, GHSA-p47f-322f-whfh e GHSA-qqpg-mvqg-649v, Low, corrigidos na 1.5.34).

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho.

**Escopo:** versões no catálogo e lockfiles (inclusive o classpath do buildscript e a configuração do `ktlint`); `gradle/verification-metadata.xml` e o passo de CI, conforme a decisão registrada na etapa.

**Fora de escopo:** subir versões sem relação com um risco apontado.

**Critérios de aceite:**

- [x] `opentelemetry-api` ≥ 1.67.0 no `productionRuntimeClasspath`, pelo Boot ou por restrição, com a ponte do Micrometer testada; o scanner não aponta mais a GHSA.
- [x] `commons-lang3` ≥ 3.18.0 no classpath do buildscript e `logback-core` ≥ 1.5.34 na configuração do `ktlint`, ou a versão vinda do plugin registrada como risco aceito pelo usuário, com prazo; o scanner não aponta mais essas GHSAs.
- [x] 0 Critical e 0 High no scanner na data da etapa, salvo risco aceito pelo usuário e registrado com prazo.
- [x] A verificação de checksums (`gradle/verification-metadata.xml`) e o `osv-scanner` no CI estão ligados, ou o handoff registra a decisão de não ligar, com prós e contras.
- [x] `./gradlew build` e `docker build -f docker/Dockerfile .` passam.

**Validação obrigatória:**

- `./gradlew build` → sucesso.
- `osv-scanner scan source -r .` → saída anexada ao handoff.

**Revisão humana:** não

**Notas para o plano:** decisões E13 (c) e (d) e E14 (a) no M5, H8 b do M7 e a nota `ZenyHotelManager - Ambiente, banco, chaves e build` (lockfiles, antes de mexer em dependências). Se o Boot já trouxer a versão corrigida, a primeira frente é só conferir. O `commons-lang3` 3.16.0 e o `logback-core` 1.3.16 chegam por plugins de build e pela ferramenta do `ktlint`, não pelo runtime de produção (onde já estão `commons-lang3` 3.20.0 e `logback-core` 1.5.38): a correção pode ser uma restrição no buildscript ou na configuração, ou a versão nova do plugin. Sem `osv-scanner` na máquina, a instalação é do usuário.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Subida de minor à frente do BOM do Boot: teste da ponte do Micrometer no critério; preferir a versão do BOM quando houver.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e17.md`. Revisão de arquitetura **dispensada** (sem ADR nem decisão da ARCHITECTURE afetada, sem contrato, migração, fronteira de módulo ou peça nova de runtime; só build e CI), dispensa confirmada pela `revisor-seguranca` contra o diff. `Riscos:` parsing de entrada externa não confiável (`traceparent`/`tracestate`), com testador de etapa em sonnet.
- Commits (`ac3b308..3b93f10`, branch `roadmap/m8-restaurante-distribuicao`): `0b98e5e` plano; `fc543ec` família `io.opentelemetry` 1.62.0 → 1.67.0 pela plataforma `opentelemetry-bom` e `TracingPropagationTest` (Task 1); `4ef3360` restrições de `commons-lang3` 3.20.0 no buildscript e de `logback-core`/`logback-classic` 1.5.38 na configuração `ktlint` (o `slf4j-api` dela subiu sozinho para 2.0.17), `osv-scanner.toml` e `.github/workflows/dependency-scan.yml` (Task 2); `5c6e0c0` `gradle/verification-metadata.xml`, sha256, 678 componentes (Task 3); `f160278` `TracingPropagationAttackTest` (testador); `3b93f10` rodada de correção.
- Ajuste ao código registrado na conferência (sincronização restrita): o `osv-scanner scan source -r .` da validação obrigatória não vê pacotes dentro do worktree (`No package sources found`); valeu `-L gradle.lockfile -L buildscript-gradle.lockfile`, como na nota do brain (o `settings-gradle.lockfile` não tem extrator).
- Revisão final (`revisor-seguranca`, opus, sobre `ac3b308..5c6e0c0`): **With fixes**, 0 Crítico, 2 Importantes e 6 Menores. Rodada única de correção (`3b93f10`): I1 (geração dos checksums não reproduzível com cache quente do Gradle) → comentários do `build.gradle.kts` e do `ci.yml` mandam gerar em home limpa (`GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --write-verification-metadata sha256 help`) e revisar o diff (sha256 diferente para a mesma versão é alerta; o modo de escrita não remove entradas velhas); I2 (o `tracestate` hostil não tinha o vetor do GHSA) → caso com 8 KiB de espaços e tabs sem vírgula, verde na 1.67.0, e KDoc corrigido: não provado vermelho na 1.62.0, a guarda de regressão é a guarda de versão do testador; M1 imagem construída com o cache de montagem do builder limpo; M2 e M5 corrigidos. Sem Crítico corrigido, sem re-revisão escopada; I1 e I2 conferidos pelo orquestrador no diff.
- Testador de etapa: verde, 0 defeito de produção (`TracingPropagationAttackTest`, 16 casos em Tomcat real: `traceparent` válido no MDC, 9 inválidos com trace novo, ausente, duplicado sem 5xx, `tracestate` de ~7,6 KiB mantém o traceId, acima de 16 KiB dá 4xx e nunca 5xx; guarda de versão que lê o `Implementation-Version` dos jars `io.opentelemetry` em runtime e exige a família alinhada e ≥ 1.67.0). Não atacado: a cadeia real de filtros do Boot com `@SpringBootTest` (precisa de Postgres e MinIO), o workflow, o `verification-metadata.xml` (provado por build) e a mutação para a 1.62.0.
- Critérios verificados:
  - `opentelemetry-api` e toda a família `io.opentelemetry` em 1.67.0 no `productionRuntimeClasspath` (`gradle.lockfile`); ponte do Micrometer testada (`TracingPropagationTest`, `TracingPropagationAttackTest`); GHSA-ccrj-gw8r-854m fora do scanner.
  - `commons-lang3` 3.20.0 no `buildscript-gradle.lockfile` e `logback-core` 1.5.38 na configuração `ktlint`; o ktlint segue analisando (violação temporária reprovou o `ktlintCheck`); GHSA-j288-q9x7-2f5v, GHSA-jhq6-gfmj-v8fx, GHSA-p47f-322f-whfh e GHSA-qqpg-mvqg-649v fora do scanner.
  - Scanner (`osv-scanner` 2.7.1, `-L` nos 2 lockfiles, 430 + 74 pacotes, com e sem `--config osv-scanner.toml`): `No issues found`, 0 Critical, 0 High, 0 Medium, 0 Low (base `ac3b308`: 2 Medium e 3 Low).
  - Checksums ligados (sha256, sem PGP; prova: sha256 do `spring-core` trocado → `Dependency verification failed`) e `osv-scanner` no CI ligado (workflow próprio: push na `main`, PR, segunda 09:00 UTC e `workflow_dispatch`; binário com sha256 conferido no release oficial; falha com qualquer vulnerabilidade fora do `osv-scanner.toml`, onde exceção só entra com `reason` e `ignoreUntil`).
  - Gate do projeto no HEAD `3b93f10`: `./gradlew build` → `BUILD SUCCESSFUL in 29m 49s`, 5727 testes, 0 falhas, 0 pulados (a execução anterior nesse HEAD teve 1 falha instável em `FnrhIntegrationLogAttackTest`, do M5, fora do diff, que rodou antes dos testes novos e passou 3/3 isolado; repetida uma vez); `.github/scripts/check-api-breaking.sh main` → `No changes detected`. Gate do fim da construção em `5c6e0c0`: `BUILD SUCCESSFUL in 24m 32s`, 5710 testes, 0 falhas. `docker build -f docker/Dockerfile .` → sucesso em `5c6e0c0` e, com o cache de montagem limpo, no HEAD da correção. Integridade dos testes desde `ac3b308`: exit 0, sem apontamentos.
- Decisões para o usuário (já tomadas, revisáveis):
  - **`osv-scanner` no CI ligado** (inverte a M5 E13 c). Prós: com operação real a partir de 03/12, CVE nova numa dependência já travada aparece em até uma semana, sem esperar a revisão de uma etapa; o push na `main` não é bloqueado pela CI, então a CVE alheia à mudança vira sinal, não bloqueio; o risco aceito ganha prazo no `osv-scanner.toml`. Contras: job vermelho quando sair CVE nova, até alguém triar. Desfazer: apagar o workflow.
  - **Verificação de checksums ligada** (inverte a M5 E13 d). Prós: fecha a troca de artefato com a mesma versão, inclusive no build da imagem que vai à VPS. Contras: um comando a mais, em home limpa, por mudança de dependência; esquecido, o build (local, CI ou imagem) para com `Dependency verification failed`. Desfazer: apagar `gradle/verification-metadata.xml`.
  - **Correção por restrição, não por subida de versão** (Boot, plugin do Boot, ktlint-cli ficam como estão): cada restrição tem condição de saída no catálogo. `commons-lang3` ficou em 3.20.0 (a do runtime) e o logback em 1.5.38 (a do Boot), acima do mínimo corrigido, para um só valor por biblioteca.
  - Recomendação: instalar `actionlint` (e, se quiser, `zizmor`) para validar os workflows; nesta etapa o workflow novo foi validado só como YAML e revisado à mão.
- Dívida: `FnrhIntegrationLogAttackTest` ("each outcome leaves exactly one table row and one log line") instável, com HTTP 403 sem a linha de log capturada numa execução do gate; o caso com o vetor real do GHSA no `TracingPropagationTest` não foi provado vermelho na 1.62.0 (a verificação de checksums recusa o grafo antigo); a ponte do Micrometer está testada com um filtro que imita o do Boot, não pela cadeia real de filtros com `@SpringBootTest` (Menor M3 da revisão); o `dependency-scan.yml` ainda não rodou no GitHub.
- Captura do brain: `00 Inbox/2026-11-28 - ZenyHotelManager - atualização m8-restaurante-distribuicao E17 - 795c75c9.md` (notas `Ambiente, banco, chaves e build`, `Docker, observabilidade e CI` e `Estado por marco`).
- Notas para a próxima etapa: depois do push, dispare o `dependency-scan.yml` por `workflow_dispatch` para a primeira execução real. Mudança de dependência agora regrava os lockfiles **e** o `verification-metadata.xml` (em home limpa) no mesmo commit; a E14 e a E16 (próximas do recorte) não devem precisar de dependência nova. O gate leva 25–30 min nesta máquina: use limite de 45 min.

## E18 — Coleta e entrega de alertas — #concluida

**Objetivo:** fazer os alertas chegarem a uma pessoa, com Prometheus e Alertmanager no compose e o destino de entrega configurável (ARCHITECTURE D19).

**Por que agora:** as regras de `docker/prometheus/alerts.yaml` não têm quem as avalie: o compose não sobe coletor, e o proxy recusa `/actuator/prometheus`. Sem isto, backup parado ou fechamento que não rodou passam em silêncio.

**Dependências:** E10. Exige a M6 E10, coberta pelo gate do M6.

**Escopo:** serviços `prometheus` e `alertmanager` em `docker/compose.yaml`, raspando a `api` e o `backup` pela rede interna, sem porta pública; destino por variável de ambiente, fora do repositório. Inclui a métrica de idade do último backup e a regra de alerta de backup atrasado (ARCHITECTURE §16), que saíram da E10 no recorte de inauguração (2026-11-27).

**Fora de escopo:** a credencial e o endereço reais do destino, que o usuário configura na VPS (até 2026-11-28 a atualização do procedimento da E11 ficava para depois da inauguração; com a extensão do recorte, a própria E18 leva o destino ao override de produção e atualiza o procedimento, ver o recorte); painéis; monitor externo do host, que é item do checklist de inauguração.

**Critérios de aceite:**

- [x] A métrica de idade do último backup está exposta e a regra de backup atrasado está em `docker/prometheus/alerts.yaml`.
- [x] Num compose isolado, parar o `backup` faz o alerta chegar a um receptor de teste dentro do prazo da regra.
- [x] Impedir um fechamento faz o alerta do fechamento chegar ao mesmo receptor (relógio ou regra de teste, registrado no handoff).
- [x] `/actuator/prometheus` continua respondendo 404 pelo proxy, e nem o Prometheus nem o Alertmanager têm porta pública.
- [x] Sem destino configurado, o compose não sobe no profile de produção (`${VAR:?…}`), para não haver alerta perdido em silêncio.
- [x] O override de produção recebe o destino por variável do host, e `docs/operacao/implantacao.md` diz como configurá-lo e testá-lo na VPS; o procedimento e o checklist mínimo deixam de listar a E18 entre os riscos aceitos.
- [x] Nenhum alerta leva dado pessoal; nenhum segredo no repositório; build e testes oficiais passam.

**Validação obrigatória:**

- `docker compose -p` isolado `-f docker/compose.yaml up -d --build` → alertas entregues ao receptor de teste; `down -v` em seguida.

**Revisão humana:** não

**Notas para o plano:** ARCHITECTURE D19 e §16; `docker/prometheus/alerts.yaml` e a nota `ZenyHotelManager - Docker, observabilidade e CI`. O alerta de falha da E16 e os das integrações entram no mesmo caminho.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- O servidor inteiro cair leva junto o alerta: o checklist de inauguração pede um monitor externo simples, a cargo do usuário.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e18.md`. Revisão de arquitetura (obrigatória: Prometheus e Alertmanager são peças novas de runtime, ainda que decididas na D19): **aprovado com notas**, rodada 0, `revisor-arquitetura` em opus, sem Crítico; 11 Importantes e 10 Menores aplicados no plano. `Riscos:` dado pessoal ou segredo (credencial SMTP, corpo do e-mail) e parsing de entrada externa (o `Host` do cliente vira `X-Forwarded-Port`, acrescentado em `eabfcb4`).
- Commits (`2c4519e..a01e886`, branch `roadmap/m8-restaurante-distribuicao`): `26c8558`, `0de4259` plano; `c64a867` métricas do backup (coletor e `busybox httpd` em `backup:9188`), `35298b0` regras `ZenyBackupDown`, `ZenyBackupFullMissing`, `ZenyBackupMetricsStale`, `ZenyApiDown` com testes do `promtool`, `99d9869` `X-Forwarded-Port` no `routes.caddy` (Task 1); `6019357`, `475a405`, `b58fcac` entrypoint do Alertmanager (destino validado, senha só em arquivo 600 num tmpfs), `801d331` `prometheus` e `alertmanager` no compose sem porta publicada e com a rede `alerting`, `90b1e13` harness `docker/alertmanager/run-alert-test.sh` com Mailpit (Task 2); `c17cd64` destino obrigatório no override de produção e no pré-voo, `21e6d11` procedimento, checklist e ARCHITECTURE §15.1 e §16 (Task 3); `1d04682` selftests de ataque do testador; rodada de correção `ef96928`, `d20da86`, `d00ffdd` (desenvolvedor) e `8fab616`, `a01e886` (testador).
- Ajuste ao código registrado na conferência (sincronização restrita): a regressão do anexo sensível no `run-backup-test.sh` (193/2 em `2c4519e`) vinha da E20 (`616f306`, `forward-headers-strategy: native` sem a porta do `Host`); corrigida com `header_up X-Forwarded-Port {http.request.port}` no `docker/caddy/routes.caddy`, que o `Caddyfile.prod` importa (vale também em produção).
- Revisão final (`revisor-seguranca`, opus, sobre `2c4519e..1d04682`): **bloqueado só pelo gate** (C1: o gate de `21e6d11` ficou vermelho por um teste instável do M7, sem defeito de código; "aprovado com ressalvas" com o gate verde), 4 Importantes e 6 Menores. Rodada única de correção: I1 (imagens sem scanner) → `osv-scanner` nas imagens fixadas (abaixo); I2 (`X-Forwarded-Port` sem teste do caminho de produção) → seção 4b do `docker/prod/run-tls-test.sh` (`a01e886`): anexo sensível baixado pela URL devolvida, pelo `Caddyfile.prod`, com o mesmo sha256, e o `Host` com `:8443` só na URL de quem pediu; I3 → `run-backup-test.sh` 193/0 no HEAD `d00ffdd`; I4 (`PaymentRequestAlertsTest` instável) → confere o id na forma mascarada do log (`8fab616`, 3/3 verde); M1, M2 (caso negativo do AUTH: Alertmanager com senha errada recebe `535 5.7.8` do Mailpit e nada é entregue), M3, M4, M6 corrigidos. Sem Crítico de código corrigido, sem re-revisão escopada (C1 se resolve com o gate verde, como o próprio achado prescreve).
- Testador de etapa: verde, 0 defeitos (`alertmanager-entrypoint-extra-selftest.sh` 89/89, `backup-metrics-extra-selftest.sh` 28/28, `amtool silence` contra Alertmanager real). Não atacado: `run-alert-test.sh` e `run-tls-test.sh` pelo testador na primeira passada (rodados pelo desenvolvedor e na correção); `docker inspect` com a senha no ambiente, que fica documentado (M3).
- Critérios verificados:
  - Métrica de idade do backup e regra de backup atrasado: `zeny_backup_*` em `backup:9188`, regras em `docker/prometheus/alerts.yaml`, `run-rules-test.sh` → `SUCCESS`; `backup-metrics-selftest` 41/0.
  - Parar o `backup` → `ZenyBackupDown` no Mailpit em ~204–216 s (limite 5 min); fechamento impedido → `ZenyEndOfDayNotRun` pela **regra real** em ~109–129 s, com `ZENY_ENDOFDAY_TRIGGER_CATCHUPWINDOW=PT1M` só no override de teste e `endOfDayTime` gravado 70 min antes do relógio (o harness recusa rodar entre 00:00 e 01:15 de São Paulo). Última execução, depois da correção: `alertas por e-mail: 56/56 OK, 0 falha(s)`, `sobras: contêineres 0, volumes 0, redes 0`.
  - `/actuator/prometheus` pelo proxy → 404; nenhuma porta publicada para `prometheus`, `alertmanager` e `mailpit` (conferido no `run-alert-test.sh` e, no override de produção, no `run-tls-test.sh`: 80/443 só do `proxy`).
  - Sem destino, o profile de produção não sobe: as 5 `ZENY_ALERT_*` com `${VAR:?…}` no `docker/compose.prod.yaml`; `run-tls-test.sh` confere a recusa de `config -q` sem cada uma, e o pré-voo reprova ausente, vazia ou `ZENY_ALERT_SMTP_REQUIRE_TLS` ≠ `true` (`preflight-selftest` 213/0).
  - `docs/operacao/implantacao.md` (seção Alertas: configurar, alerta de teste com `amtool`, silêncio, heartbeat do caminho do alerta no monitor externo) e `docs/operacao/checklist-inauguracao-minima.md`; a E18 saiu dos riscos aceitos.
  - Sem dado pessoal nem segredo: corpo dos e-mails e logs de `alertmanager`, `prometheus` e `mailpit` varridos contra o login e as senhas do admin, as `ZENY_*` secretas, a senha SMTP, o CPF e o marcador do hóspede de teste (0 ocorrências); a senha só no `.env`, no arquivo 600 do tmpfs e no ambiente do contêiner criado pelo Compose.
  - Gate do projeto no HEAD `a01e886`: `./gradlew build` → `BUILD SUCCESSFUL in 26m 46s`, 5708 testes, 0 falhas, 0 pulados (a primeira execução nesse HEAD estourou o limite de 30 min em `:test`, sem falha, e foi repetida com 45 min); `.github/scripts/check-api-breaking.sh main` → `No changes detected`. Integridade desde `2c4519e`: exit 1, só `TESTADOR_PRODUCAO` em `a01e886` (`docker/prod/run-tls-test.sh`, harness de teste pedido pelo I2). Scanner: `osv-scanner` 2.7.1 nos lockfiles → 0 Critical, 0 High (2 Medium e 3 Low, iguais à base); imagens `prom/prometheus:v3.16.0` → 0 Critical, 2 High (GO-2026-5264 no próprio módulo, lido como pseudo-versão `0.0.0-…+dirty`: falso positivo, a v3.16.0 é o módulo 0.316.0 > 0.305.2 corrigida) e `prom/alertmanager:v0.35.1` → 0 Critical, 0 High.
- Decisões para o usuário (já tomadas, revisáveis):
  - **Canal de entrega: e-mail SMTP** (nativo do Alertmanager, sem fornecedor novo). Contra: e-mail pode ir ao spam ou demorar; trocar por Telegram ou webhook custa cerca de uma fatia, só no entrypoint do Alertmanager.
  - **Imagens oficiais fixadas aceitas** (`prom/prometheus:v3.16.0`, `prom/alertmanager:v0.35.1`, `axllent/mailpit:v1.34.0` só no teste): os High do Prometheus são falso positivo e os `Unknown` são de dependências Go num serviço sem porta pública. Contra: CVE real no Prometheus interno; mitigação: trocar a tag numa atualização.
  - **`X-Forwarded-Port` no Caddy** (`routes.caddy`, também em produção), fora do plano original: corrige a regressão da E20 que quebrava o download do anexo sensível pela URL devolvida. Contra: o `Host` do cliente define a porta só na URL devolvida a quem pediu (provado na seção 4b do teste TLS).
  - **Heartbeat do caminho do alerta com `-le`**: depois de um reinício do Alertmanager o contador de falhas zera, e falhas logo depois só aparecem quando ele passa do valor guardado; o alerta de teste mensal continua sendo a prova da entrega.
- Dívida: `CardNumbers.mask` mascara no log um UUID que passa no Luhn (o id do pedido some do log de vez em quando; o teste agora confere a forma mascarada, sem mudar a produção). A autenticação SMTP com o servidor real só é provada pelo alerta de teste na VPS (o Mailpit só oferece LOGIN sem TLS, e o PLAIN do Go falha sem TLS uma tentativa de vez em quando). Os comandos de silêncio, de consulta aos alvos, do túnel SSH e o heartbeat da documentação não rodaram numa VPS. O Menor M5 da revisão final não entrou na rodada de correção (a lista da sessão anterior não o traz).
- Notas para a próxima etapa: o alerta de falha da E16 e os das integrações entram pelo mesmo caminho (regra em `docker/prometheus/alerts.yaml`, entrega pelo Alertmanager). A E17 (próxima do recorte) precisa entrar antes de 03/12: o `opentelemetry-api` com a GHSA-ccrj-gw8r-854m foi aceito só até a operação real. O gate do projeto já leva cerca de 26–27 min nesta máquina: planeje o limite de tempo do gate com folga. Captura do brain: `ZenyHotelManager - atualização m8-restaurante-distribuicao E18`.

---

## E19 — Pendências da FNRH agrupadas com a integração desligada — #concluida

**Objetivo:** enquanto a FNRH estiver sem integração configurada (Q-12), o fechamento do dia registra as submissões acumuladas como pendências agrupadas por tipo, com a contagem, em vez de uma pendência por submissão; com a integração configurada, volta a uma pendência por submissão.

**Por que agora:** decisão do usuário H24 c do M6 (2026-11-20). Desde a M6 E13, a etapa `end-of-day-pending` (950) levanta uma `EndOfDayIssue` por item de `ReportingApi.endOfDayPendingItems()`, e as submissões paradas por `NOT_CONFIGURED` ficam `PENDING` para sempre: cada fechamento repete todas, sem limite, e o ruído esconde as outras pendências até a homologação da FNRH (M5 E09).

**Recorte de inauguração:** terceira etapa do recorte de 03/12, se couber até a linha de corte (noite de qua 02/12). Com a FNRH desligada em produção desde o primeiro dia (E11), o ruído começa no primeiro fechamento real.

**Dependências:** nenhuma dentro deste roadmap; exige o pré-requisito do cabeçalho ou a exceção do recorte de inauguração (a M7 E08 acrescenta as notas rejeitadas ao mesmo caminho).

**Escopo:** a leitura das pendências da FNRH no `reporting` (`endOfDayPendingItems()`), a partir do que o `fnrh` publica em view; o `endofday` só se o agrupamento não couber no item que a etapa 950 já transforma em pendência. O relatório `GET /api/v1/reports/end-of-day-pending` continua mostrando cada submissão: o agrupamento vale para as pendências do fechamento.

**Fora de escopo:** a homologação da FNRH (M5 E09); o expurgo dos sensíveis (E16); mudar o envio ou o estado das submissões.

**Critérios de aceite:**

- [x] Com a FNRH sem integração configurada e N submissões pendentes de um mesmo tipo, um fechamento registra uma única pendência desse tipo, com a contagem no `detail`, só com número, código e status (teste com o fechamento real em `@EndOfDayIntegrationTest`).
- [x] O fechamento seguinte, com a situação igual, repete a mesma pendência agrupada (mesma referência estável), sem multiplicá-la (teste).
- [x] Com a integração configurada, cada submissão pendente volta a ser uma pendência própria (teste).
- [x] `GET /api/v1/reports/end-of-day-pending` lista cada submissão nos dois casos (teste).
- [x] As arestas não mudam: `endofday → reporting` só com as três operações da `ReportingApi` (H24 a do M6), e o `reporting` lendo só views (`ModularityTest`, `ReportingViewsOnlyTest`).
- [x] Build, testes e verificação do contrato passam.

**Validação obrigatória:**

- `./gradlew build` → sucesso.
- `.github/scripts/check-api-breaking.sh` → nenhuma mudança `ERR` em `/api/v1`.

**Revisão humana:** não

**Notas para o plano:**

- Handoff da M6 E13 ("Decisões para o usuário", item da FNRH sem integração) e H24 do M6; nota `ZenyHotelManager - Módulo fnrh` e as capturas do M6 sobre o `endofday` e o `reporting`.
- A view `fnrh.report_submissions` publica `operation`, `status` e `last_failure` e não muda de sentido (uma mudança incompatível cria a `report_submissions_v2`). Confira se a submissão parada por `NOT_CONFIGURED` deixa esse sinal na view; se não deixar, o `fnrh` publica o sinal da integração desligada numa view, sem texto livre, e o `reporting` não ganha dependência de módulo.
- "Por tipo" pode ser só o tipo da pendência ou o tipo e a operação da FNRH: decida no plano, com registro, e mantenha a referência estável entre fechamentos.
- Os testes do fechamento que afirmam pendências filtram pelas próprias referências ou pelo `step_name` (handoff da M6 E13).

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Esconder uma falha real da FNRH no agrupamento: só a integração desligada agrupa; `FAILED` e `INVALID` com a integração configurada continuam uma pendência por submissão.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e19.md` (2 fatias, `Riscos: nenhum`, sem testador de etapa). Revisão de arquitetura **dispensada** (view aditiva no padrão `report_*`, sem ADR, sem contrato público quebrado, sem aresta nem runtime novos); a revisão final conferiu a dispensa contra o diff: válida.
- Ajuste ao código (sincronização restrita do recorte): a view `fnrh.report_submissions` não deixa sinal da integração desligada (`NOT_CONFIGURED` não vira `last_failure`; as submissões ficam `PENDING`), então o `fnrh` publica a view nova `fnrh.report_integration_status` (coluna `configured`), lida pelo `reporting` por `ReportingQueries.fnrhIntegrationConfigured()`, como as notas para o plano previam.
- Commits: `1bce4ed` (plano e início); Task 1 `b78a3a5` (view, migração `fnrh/V2026_11_27_1800__create_fnrh_report_integration_status.sql`, porta); Task 2 `9dc845c` (agrupamento em `ReportingApiService.endOfDayPendingItems()`, constante `EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE`); correção da revisão final `dc29219`.
- Revisão final (`revisor-seguranca`, opus, `7e2254b..9dc845c`): **aprovado com ressalvas**, 0 Crítico, 0 Importante, 6 Menores. Os cinco de código foram corrigidos numa rodada (`dc29219`, conferida no diff pelo orquestrador; sem re-revisão, porque não houve Crítico): o aviso do item agrupado sai `"FNRH_SUBMISSION_PENDING: FNRH sem integração configurada"` em vez da UUID sentinela; teste de contrato da view nova (só `configured`, só `SELECT`); caso sem linha na view; helper `resetFnrhSettings()` reaproveitado; `enableFnrh()` dentro do `try`. O sexto (documentar a view nova) foi para a captura do brain.
- Critérios verificados:
  - agrupamento, referência estável entre fechamentos, uma pendência por submissão com a integração ligada e o relatório HTTP listando cada submissão: `EndOfDayFnrhGroupedPendingTest` (fechamento real, `@EndOfDayIntegrationTest`) e `EndOfDayFnrhGroupingTest` (unitário); detalhe `"FNRH sem integração configurada: N submissões (PENDING n, FAILED n, INVALID n)"`, só contagem e status;
  - arestas: `ModularityTest` e `ReportingViewsOnlyTest` verdes, sem dependência de módulo nova;
  - gate `./gradlew build` no `dc29219`: BUILD SUCCESSFUL in 29m 2s, 5695 testes, 0 falhas (no `9dc845c`: 23m 58s, 5693, 0 falhas); `.github/scripts/check-api-breaking.sh main`: "No changes detected", sem `ERR`; o commit de fechamento só muda este roadmap;
  - a primeira rodada do gate no `dc29219` falhou só em `payments.PaymentRequestAlertsTest` (intermitente, anterior à etapa, ver notas) e passou na repetição;
  - `check_test_integrity.py --base 7e2254b`: sem apontamento, com o aviso `SEM_SOUL` no `1bce4ed` (commit do orquestrador, só `.md`, trailer fora do último parágrafo; justificado na revisão). Os testes existentes alterados (`EndOfDayPendingItemsTest`, `EndOfDayPendingIssuesTest`, `EndOfDayPendingFormatTest`, `FnrhReportViewsTest`) ligam a FNRH pela API com o WireMock `FnrhTestServer` ou acrescentam a view nova, sem asserção removida (conferido pela revisão);
  - `osv-scanner` 2.7.1 nos lockfiles (sem mudança na etapa): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, iguais à E11.
- Captura do brain: `00 Inbox/2026-11-28 - ZenyHotelManager - atualização m8-restaurante-distribuicao E19 - 91cfab92.md` (reporting, endofday, fnrh, schemas e migrações, estado por marco).
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis):
  - "Por tipo" = o tipo da pendência: com a FNRH sem integração, **uma** pendência `FNRH_SUBMISSION_PENDING` com a contagem por status, inclusive `FAILED` e `INVALID` remanescentes de quando ela estava ligada (o envio não roda desligado); a alternativa (tipo e operação da FNRH) daria até 7 linhas por fechamento.
  - Referência estável fixa `00000000-0000-0000-0000-00000000e019` no lugar do id da reserva no item agrupado (o contrato declara `reference` opaca).
  - Migração com timestamp `V2026_11_27_1800`, antes da data da etapa, para ficar depois das migrações da branch estacionada do M7 (até `V2026_11_27_1700`) e a integração futura do M7 não ficar fora de ordem no Flyway num banco de produção; migração nova no M7 precisa de timestamp posterior.
- Notas para a próxima etapa:
  - O recorte de inauguração (E10, E11, E19) está completo; nenhuma outra etapa deste roadmap é elegível pelo recorte. Fora dele, as próximas na ordem do documento dependem do pré-requisito do cabeçalho (gate do M7), que não está concluído: a entrega da build de 03/12 é a `main` com este lote.
  - Teste intermitente do M7: `PaymentRequestAlertsTest` ("when the alert fails the FAILED and the attempt stay saved and the log has only the exception class") falha quando o UUID aleatório do pedido tem dígitos que o `CardNumberLogMasking` toma por PAN (`01a22187-6956-7658-9544-…` saiu `01a*****-****-7658-****-…`). Além do teste, o mascaramento esconde UUIDs nos logs de produção de vez em quando; corrigir o teste (id fixo) ou o mascaramento (não mascarar UUID) numa etapa futura.
  - Testes que precisem da FNRH ligada usam `iam.enableFnrh()` com o `FnrhTestServer` e restauram com `resetFnrhSettings()` em `finally`; com a semente desligada, a FNRH entra agrupada nas pendências do fechamento.

---

## E20 — Correções da verificação de 28/11 — #concluida

**Objetivo:** corrigir o que a verificação independente de 2026-11-28, sobre a `main` em `ab32050`, achou no procedimento de implantação, no fechamento do dia sob o `idle_in_transaction_session_timeout` e em dois pontos menores, antes da build de 03/12.

**Por que agora:** o usuário implanta na VPS a partir de 03/12 seguindo `docs/operacao/implantacao.md`. Com os passos atuais, a atualização e o rollback podem construir a imagem a partir da árvore errada, e uma etapa do fechamento que passe de 60 s com dado real falha em toda nova tentativa. Entra na segunda leva do recorte de inauguração, antes da E18, para que a E18 e a E14 partam do procedimento corrigido.

**Dependências:** nenhuma dentro deste roadmap; coberta pela exceção do recorte de inauguração (não depende de pagamento integrado nem do fiscal).

**Escopo:**

- `docs/operacao/implantacao.md`:
  - "Atualização" (passo 3) e "Rollback" (passo 1) ganham `git fetch` e o `git checkout` do commit a implantar antes de construir.
  - O rollback usa `--no-build`, porque `up -d` com uma tag de imagem ausente reconstrói a partir da árvore atual e rotula o resultado com a tag antiga. O Caddyfile e os scripts montados do checkout ficam no mesmo commit da imagem.
  - A construção da imagem sai dos "Pré-requisitos" e vai para depois do `.env`.
  - Entram o tamanho mínimo da VPS (pelo menos 4 GB de RAM, porque a construção usa `-Xmx2g`), a instalação do Docker, a definição de `$DC` antes do primeiro uso, os comandos concretos da troca da senha do admin e a instalação de `dig` e `nmap`, ou alternativas a eles.
  - Seção nova: como limpar ou recriar o banco depois do ensaio geral e qual data operacional a VPS deve ter na abertura real (pedido do front para o roteiro de inauguração).
- Fechamento do dia (`endofday`): a transação externa das etapas do fechamento (`EndOfDaySteps.kt`; NoShow, RoomCharges e Reports) fica ociosa enquanto o trabalho por item roda em `REQUIRES_NEW`, e o `idle_in_transaction_session_timeout=60s` das opções da conexão (`src/main/resources/application.yaml`, linhas 59–61, M8 E11) derruba a sessão: com dado real, uma etapa que passe de 60 s falha em toda nova tentativa. Correção: `SET LOCAL idle_in_transaction_session_timeout = 0` (ou um valor alto, escolhido com registro) na transação da etapa.
- Perfil `prod`: `server.forward-headers-strategy: native`. Hoje `FilesController.kt` (linhas 163–170) devolve a URL do anexo sensível em `http://` atrás do Caddy.
- `docs/operacao/backup-e-restauracao.md`: a verificação diária ("Verificação do backup") e o passo 1 de "Depois de restaurar" passam a usar também o `docker/compose.prod.yaml`.

**Fora de escopo:** a implantação na VPS, que fica com o usuário; o limite de transação ociosa fora das etapas do fechamento, que continua em 60 s; as mudanças da E18 e da E14 no mesmo procedimento.

**Critérios de aceite:**

- [x] Um teste segura a transação externa de uma etapa do fechamento ociosa por mais que o `idle_in_transaction_session_timeout` em vigor (reduzido no teste, se preciso) enquanto o trabalho por item roda em `REQUIRES_NEW`, e a etapa conclui; sem a correção, o mesmo teste falha (registrado no handoff). Cobre NoShow, RoomCharges e Reports, ou o ponto comum que as três usam.
- [x] Revisão do diff dos documentos e da configuração, item a item contra o Escopo: `docs/operacao/implantacao.md`, `docs/operacao/backup-e-restauracao.md` e o `server.forward-headers-strategy: native` no perfil `prod`.
- [x] Gate do projeto verde: `./gradlew build` e verificação do contrato.

**Validação obrigatória:**

- `./gradlew build` → sucesso.
- `.github/scripts/check-api-breaking.sh main` → nenhuma mudança `ERR` em `/api/v1`.
- Inspeção manual: diff de `docs/operacao/implantacao.md` e de `docs/operacao/backup-e-restauracao.md` contra cada item do Escopo.

**Revisão humana:** não

**Notas para o plano:**

- `Riscos:` do plano: concorrência (transações do fechamento). O testador de etapa ataca a transação externa ociosa, a nova tentativa de uma etapa e o vazamento do ajuste para outras transações da mesma conexão do pool (`SET LOCAL` vale só na transação; `SET` de sessão não serve).
- A E11 escolheu os 60 s e criou o `IdleInTransactionTimeoutTest` (handoff da E11); ele continua verde e serve de modelo para o teste novo.
- A E18 e a E14 vêm depois no recorte e também editam `docs/operacao/implantacao.md`.
- Origem: verificação independente de 2026-11-28 sobre a `main` em `ab32050`. A seção de limpeza do banco e da data operacional atende a um pedido do `ZenyHotelManager-DesktopFront` para o roteiro de inauguração.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Transação do fechamento sem limite de ociosidade: o ajuste fica só na transação externa da etapa, que o ShedLock e o próprio fechamento delimitam, e o `lock_timeout` de 10 s continua valendo; se o plano preferir um valor alto a 0, registra o motivo.
- Comando errado no procedimento: a revisão do diff confere cada comando, e o usuário roda o procedimento no ensaio geral.

**Rollback / migração:** sem migração; voltar é reverter o commit (configuração, código da transação e documentação).

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e20.md`. Revisão de arquitetura (obrigatória na dúvida: exceção ao limite de 60 s da ARCHITECTURE §15 e efeito no cursor offline da §9): **aprovado com notas**, rodada 0, `revisor-arquitetura` em opus, sem Crítico; as 4 notas Importantes e 3 Menores foram aplicadas no plano (teto finito de 30 min em vez de 0, texto da §9/§15, decisão do `native` na §15, `Riscos:` ampliado).
- Commits (`af43dc8..d9aa78c`, branch `roadmap/m8-restaurante-distribuicao`): `2fd301a` teto de transação ociosa das etapas do fechamento (Task 1); `616f306` `forward-headers-strategy: native` no `prod` e `62e5c25` procedimentos de implantação e backup (Task 2); `c30e594` testes de ataque do testador; `644ce22` HSTS só no Caddy e `d9aa78c` procedimento com a revisão final (rodada de correção). Commits do orquestrador: `af43dc8` (início), `8ea2500` e `d624261` (plano).
- Ajuste ao código registrado na conferência (sincronização restrita): o ponto comum das etapas é `EndOfDayRunTransitions.complete` (único chamador de `handler.execute`, `EndOfDayEngine.kt:149`), e não `EndOfDaySteps.kt`; o ajuste é `set_config('idle_in_transaction_session_timeout', '30min', true)` em `EndOfDayRunRepository.limitIdleInTransaction`, no padrão do `limitLockWait` (efeito de `SET LOCAL`). Valor: **30 min**, não 0 (o teto derruba uma transação presa e solta a trava de `endofday.run` e o horizonte do snapshot; o ShedLock com *keep-alive* não faz isso).
- Revisão final (`revisor-seguranca`, opus, sobre `af43dc8..62e5c25`): **With fixes**, 0 Crítico, 2 Importantes e 6 Menores. Importantes, corrigidos na rodada única: (1) o `native` ligava o HSTS do Spring Security (segundo `Strict-Transport-Security` com `includeSubDomains`, que faria o smoke test falhar): desligado nas duas cadeias (`SecurityConfiguration.proxyOwnsHsts`, teste `HstsOwnedByProxyTest` vermelho 2/2 antes, verde depois); (2) Atualização e Rollback não recriavam os serviços que só montam arquivos do checkout: `$DC up -d --no-build --force-recreate proxy storage-mirror storage-init` depois do `up`. Menores 1 a 5 corrigidos; o 6 ficou na dívida. Sem Crítico, sem re-revisão: o orquestrador conferiu no diff da correção que os dois Importantes foram tratados.
- Testador de etapa (`Riscos:` concorrência e outros): verde, `EndOfDayIdleTransactionAttackTest` (7 testes: controle sem o ajuste derrubado, retentativa depois de falha, não vazamento para o item em `REQUIRES_NEW` e para a conexão concorrente, `lock_timeout` 10 s dentro da etapa, conclusão recusada sem vazamento, motor real com 30 min). Não atacados: `X-Forwarded-*` com Tomcat real (fica para o ensaio geral; o item novo da "Verificação" confere a URL `https://` de um anexo sensível), procedimentos em documento, etapa presa por 30 min reais.
- Critérios verificados:
  - Teste da transação ociosa: `EndOfDayIdleTransactionTest` (limite de 300 ms na transação externa, item de 1,5 s em `REQUIRES_NEW`): **sem a correção falhou** com `FATAL: terminating connection due to idle-in-transaction timeout` no `update endofday.run` (e o de não vazamento com `expected:<30min> but was:<1min>`); com a correção, 3/3 verdes. Cobre o ponto comum de NoShow, RoomCharges e Reports.
  - Revisão do diff item a item contra o Escopo: feita pela revisão final (tabela item a item, todos `ok`, com os 2 Importantes corrigidos); `docker/prod/run-tls-test.sh` depois da correção: composição 8/0, smoke 15/0 (HSTS `max-age=31536000`), roteiro 73 conferências, 0 falhas.
  - Gate do projeto no HEAD `d9aa78c`: `./gradlew build` → `BUILD SUCCESSFUL in 24m 10s`, 5708 testes, 0 falhas, 0 pulados; `.github/scripts/check-api-breaking.sh main` → `No changes detected`, nenhuma mudança `ERR` em `/api/v1`. Integridade dos testes desde `af43dc8`: exit 0 (avisos `SEM_SOUL` só nos dois commits do plano, justificados pela revisora). Scanner (`osv-scanner` 2.7.1 com `-L` nos 3 lockfiles): 505 pacotes, 0 Critical, 0 High, 2 Medium, 3 Low, todos anteriores à etapa.
- Decisões para o usuário (já tomadas, revisáveis):
  - **Teto de 30 min** para a transação das etapas do fechamento, em vez de 0 (recomendação da revisão de arquitetura). Contra: uma etapa real acima de 30 min falharia em toda nova tentativa (com 30 UHs, as etapas levam segundos); mitigação: subir a constante em `EndOfDayRunTransitions`.
  - **HSTS só no Caddy**: a aplicação deixa de emitir `Strict-Transport-Security` (nunca o emitia atrás do proxy antes do `native`). Contra: se a `api` for exposta sem o Caddy, fica sem HSTS (a composição não publica a porta da `api`).
  - **Ensaio geral com dois buckets novos**: depois do ensaio, o backup e o espelho passam a usar buckets novos (`ZENY_BACKUP_S3_BUCKET`, `ZENY_BACKUP_FILES_BUCKET`), porque o caminho `/pgbackrest` e a stanza `zeny` são fixos no compose e o bucket não deixa apagar versões. Alternativa: uma variável de prefixo no compose (etapa nova). Contra: o usuário cria dois buckets a mais com as mesmas políticas.
- Dívida: `docs/operacao/backup-e-restauracao.md` ainda tem `docker compose` sem o `-f docker/compose.prod.yaml` em "Antes de começar" (passo 4), em "Restauração só dos anexos" e no `MC=` (Menor 6 da revisão; a E18 e a E14 editam o mesmo procedimento). O fechamento do dia num hotel recém-criado e vazio não foi provado (a seção do ensaio avisa e diz o que fazer).
- Notas para a próxima etapa: a E18 e a E14 partem do procedimento corrigido (Atualização e Rollback com checkout, `--no-build` e a recriação de `proxy`, `storage-mirror` e `storage-init`). Alerta da revisão: o `opentelemetry-api` com a GHSA-ccrj-gw8r-854m foi aceito na M5 E14 (a) só até a operação real (03/12); a E17 precisa entrar antes da abertura ou o usuário renova o aceite. Captura do brain: `ZenyHotelManager - atualização m8-restaurante-distribuicao E20`.

---

## E11 — Ambiente de produção na nuvem (VPS) — #concluida

**Objetivo:** preparar o ambiente de produção na VPS decidida na D2 (SPEC Q-06, 2026-11-27) para a inauguração de 03/12: HTTPS pelo Caddy com Let's Encrypt, SSE pelo proxy, segredos fora do repositório, integrações não homologadas desligadas, destino real do backup da E10 e o procedimento de implantação, com smoke test e checklist mínimo de inauguração, conforme a ARCHITECTURE §15.2.

**Por que agora:** é o último passo de infraestrutura antes da inauguração de 03/12 (segunda etapa do recorte); depende do backup (E10).

**Dependências:** E10. E14, E15 e E18 eram dependências e ficam para depois da inauguração (recorte de inauguração, 2026-11-27), com o risco aceito em "Riscos e mitigação". Independente de E12; nenhum adaptador do M7 nem a E09 está homologado, então nenhuma integração real é configurada aqui. Conflito possível em `docker/compose.yaml`.

**Escopo:**

- Override de produção do compose para a VPS (a criar em `docker/`) com o profile `prod`: Caddy com TLS de Let's Encrypt para o domínio do hotel e o SSE pelo proxy (`flush_interval` sem buffer e tempo limite das conexões longas, com o heartbeat do M2).
- Segredos fora do repositório, por Docker secrets ou variáveis do host: chave de cifragem, chaves JWT, credenciais do banco e do backup, `ZENY_FCM_*`.
- **Integrações não homologadas desligadas em produção:** nenhum provedor falso ativo, pagamento só manual e FNRH desligada (as submissões ficam paradas como sem integração configurada; a E19 agrupa as pendências). O planejador confirma no código as chaves de configuração de cada integração.
- Destino real do backup e do espelhamento da E10: storage S3 da nuvem, com credencial do usuário, só por variáveis do host.
- `docs/operacao/implantacao.md` (a criar): instalação na VPS, atualização (com as migrações ainda aplicadas pela `api` até a E14), verificação pós-implantação (inclui a idade da última cópia no bucket) e rollback de versão; documenta também o monitor externo simples do host, a cargo do usuário, que compensa a falta de alertas até a E18.
- Script de smoke test (a criar): readiness `UP` via TLS, login e um evento SSE, que o usuário roda contra a VPS, ou que a sessão roda com autorização explícita do usuário.
- `docs/operacao/checklist-inauguracao-minima.md` (a criar), com:
  - o que o usuário faz: provisionar a VPS, domínio e DNS, bucket de backup e credencial, JDK 25 nos PCs do hotel, Cadastur e credencial da FNRH (Q-12), NFS-e emitida no portal da prefeitura até o módulo fiscal existir e a taxa de serviço padrão (nasce em 0%: `PUT /api/v1/hotel/tax-settings`, nota herdada do M3 E11);
  - o que o sistema não faz em 03/12: restaurante e PDV, channel manager (reservas entram à mão), pagamento integrado (Pix e cartão), NFS-e e NFC-e, FNRH integrada, entrega de alertas, re-cifragem e migrações fora da `api`, e o prazo-limite da E16 (2026-12-20).
- A ARCHITECTURE §15.2 e §18 e a SPEC §10 (Q-06) passam a registrar a D2.

**Fora de escopo:** provisionar a VPS, contratar domínio, DNS e bucket (ação do usuário); a implantação na VPS, que o usuário executa a partir das 12:00 de 03/12 pelo procedimento (ou a sessão, com autorização explícita); migrações fora da `api` (E14), re-cifragem e rotação de chaves (E15) e entrega de alertas (E18), todas depois da inauguração; configuração de integrações homologadas (não há nenhuma); a pendência do M1 E04 sobre o login com usuário inexistente (trilha ou métrica), que fica para depois da inauguração; o modo servidor no hotel.

**Critérios de aceite:**

- [x] O override de produção sobe com o profile `prod` e o Caddy com TLS automático; contra um compose local com TLS de teste (CA interna do Caddy ou staging do Let's Encrypt, registrado no handoff), o script de smoke test passa: `/actuator/health/readiness` `UP` via TLS, login de um usuário de teste e um evento SSE recebido pelo proxy.
- [x] No profile `prod`, nenhum provedor falso fica ativo, o pagamento aceita só o registro manual e a FNRH fica desligada (teste ou conferência da configuração, registrada no handoff).
- [x] Swagger UI e endpoints sensíveis do actuator não respondem em produção.
- [x] O log de acesso do proxy e o da aplicação não trazem a query string (teste com uma busca de hóspede), e o `idle_in_transaction_session_timeout` está definido.
- [x] O backup e o espelhamento da E10 apontam para o destino configurado só por variáveis do host; `docs/operacao/implantacao.md` diz como conferir a primeira cópia no bucket real.
- [x] `docs/operacao/implantacao.md` cobre instalação, atualização, verificação, rollback e o monitor externo do host.
- [x] `docs/operacao/checklist-inauguracao-minima.md` lista as ações do usuário e o que o sistema não faz em 03/12.
- [x] Nenhum segredo no repositório nem no override; build e testes oficiais passam.

**Validação obrigatória:**

- Script de smoke test contra o compose local com TLS de teste → sucesso.
- Comandos oficiais de build e teste → sucesso.
- Smoke test contra a VPS → executado pelo usuário a partir das 12:00 de 03/12 (ou pela sessão, com autorização explícita), resultado registrado no handoff.

**Revisão humana:** sim (a implantação depende do usuário)

**Notas para o plano:**

- D2 registrada (VPS, 2026-11-27). A implantação vai só ao ambiente autorizado pelo usuário (efeito fora da branch: parada do superpowers); sem autorização, a etapa entrega o override, o procedimento, o script e o checklist, e o usuário executa. Leia o handoff de E10.
- Aplique as notas herdadas do cabeçalho: SSE pelo proxy com TLS (`flush_interval` sem buffer e tempo limite das conexões longas), log de acesso **sem query string** no proxy e na aplicação, segredos `ZENY_FCM_*` com os demais e a taxa de serviço padrão em 0% (para o checklist mínimo).
- Entra nesta etapa o `idle_in_transaction_session_timeout` e o restante da configuração do PostgreSQL de produção (nota `ZenyHotelManager - Sincronização offline`, "Cursor sem perda"). A re-cifragem é da E15, e a dívida das migrações, da E14, ambas depois da inauguração.
- Swagger UI e `/v3/api-docs` já ficam desligados no `prod`, e o actuator só expõe liveness, readiness e prometheus (o proxy responde 404 ao prometheus); o critério confere isso no ambiente final (notas `ZenyHotelManager - Segurança, autenticação e autorização` e `ZenyHotelManager - Docker, observabilidade e CI`).
- O checklist mínimo é a base do `docs/operacao/checklist-inauguracao.md` completo do gate E13.
- Pontos de atenção da revisão: segredo no repositório ou no override, porta aberta na VPS além de 80 e 443 (e do SSH do usuário), provedor falso ou integração não homologada ativa no `prod`, Swagger ou actuator sensível expostos.

**Bloqueios:** Nenhum bloqueio conhecido. Desbloqueada em 2026-11-27: o bloqueio pela Q-06 caiu com a D2 (servidor na VPS, decisão do usuário).

**Riscos e mitigação:**

- **Risco aceito para a inauguração (recorte de 2026-11-27):** E14, E15 e E18 ficam para depois. A `api` ainda tem as credenciais de migração (`ZENY_DB_MIGRATION_*`), não há re-cifragem (uma chave comprometida não sai do anel sem perder dado) e nenhum alerta é entregue a uma pessoa. Compensação: um monitor externo simples do host, a cargo do usuário, documentado em `docs/operacao/implantacao.md`; as três etapas entram logo depois da inauguração.
- Queda de internet no hotel com servidor na nuvem: contingência 4G para recepção e PDV (ARCHITECTURE §15.2), registrada na documentação de operação.
- Certificado não emitido no dia (DNS atrasado, limite do Let's Encrypt): o procedimento manda conferir o DNS antes e usar o staging do Let's Encrypt no primeiro teste.

**Rollback / migração:** o override e o procedimento não mudam dados; voltar de versão segue o rollback de `docs/operacao/implantacao.md` (imagem anterior com migrações só aditivas), e o backup da E10 é o caminho para os dados.

**Evidências e handoff:**

- Plano: `docs/superpowers/plans/2026-11-28-m8-restaurante-distribuicao-e11.md` (3 fatias). Revisão de arquitetura obrigatória (registra a decisão de hospedagem na ARCHITECTURE e muda a topologia pública de produção): **aprovado com notas**, rodada 0, `revisor-arquitetura` em opus, sem Crítico; 11 Importantes e 6 Menores aplicados no plano sem re-revisão.
- Commits: `d6f319a`, `0f5c9f0` (plano e revisão); Task 1 `36f138d`; Task 2 `e3d0e89`; Task 3 `5608000`, `fd3caee`, `85397ee`; testador `7665c4b`; correção da revisão final `ccb1447`.
- Revisão final (`revisor-seguranca`, opus, `e252453..85397ee`): **aprovado com ressalvas**, 0 Crítico, 3 Importantes e 4 Menores, corrigidos numa rodada (`ccb1447`, conferida no diff pelo orquestrador; sem re-revisão, porque não houve Crítico): a restauração na VPS ganhou a composição do trio (base + produção + restauração, `ZENY_POSTGRES_IMAGE`, readiness por HTTPS); `restore-files.sh` respeita `ZENY_BACKUP_S3_URI_STYLE`; o risco de concorrência do `idle_in_transaction_session_timeout` ganhou teste (testador); Compose ≥ 2.24.4, senha do smoke por `read -rs`, preflight recusa destino de backup privado ou local, verificação do log por `jq`. Testador de etapa: 0 vermelhos; `IdleInTransactionTimeoutTest` novo.
- Critérios verificados:
  - gate `./gradlew build` no `ccb1447`: BUILD SUCCESSFUL in 24m 1s, 5686 testes, 0 falhas (no `85397ee`: 23m 50s, 5685, 0 falhas); `api/openapi.yaml` sem diferença desde `e252453`; o commit de fechamento só muda este roadmap;
  - TLS de teste: **CA interna do Caddy** (`ZENY_TLS_ISSUER=internal`, só no harness). `docker/prod/run-tls-test.sh` (projeto Compose próprio, `compose.yaml` + `compose.prod.yaml` + `docker/prod/compose.tls-local.yaml`): 8 conferências da composição e 73 do roteiro, 0 falhas, em 54 s e 47 s (imagens em cache). A composição de produção publica só 80/tcp e 443/tcp, ambas do `proxy`, passa à `api` exatamente 18 chaves e roda todos os serviços com rotação de log. O smoke (`docker/prod/smoke-test.sh`, 15 itens) passa por HTTPS sem `-k`: redirecionamento HTTP→HTTPS, readiness `UP`, HSTS, login, `event: ready` e `: heartbeat` do SSE pelo proxy; Swagger, `/v3/api-docs`, `/actuator/prometheus`, `/actuator/health`, `/actuator/env` e `/actuator/heapdump` sem 200;
  - profile `prod`: `ProdProfileConfigurationTest` (sem as fontes de ambiente) confere provedor falso desligado, `pix-provider`/`card-provider` vazios, TEF desligado, sem terminais Smart POS, springdoc desligado, actuator só `health` e `prometheus`, sem log de acesso do Tomcat, logs ECS; a FNRH não tem chave em configuração e o harness confere pela API que ela segue sem configuração (`configured`/`enabled` falsos);
  - logs: busca de hóspede com marcador no nome e no e-mail, download pré-assinado (200, mesmo sha256) e a busca repetida com a `api` parada (502): o log do `proxy` tem a linha de `/api/v1/guests` sem query string e sem cabeçalhos (log de acesso, `http.log.error` e o log padrão do `reverse_proxy` filtrados), e o marcador e o `X-Amz-Signature` não aparecem em nenhum serviço. `idle_in_transaction_session_timeout=60s` em toda sessão do pool (`DatabaseSessionSettingsTest`: `1min` e `lock_timeout` `10s`; `IdleInTransactionTimeoutTest`: a sessão ociosa é encerrada e o pool volta a entregar conexão válida);
  - backup: `ZENY_BACKUP_S3_URI_STYLE` (`path`/`host`) e `ZENY_BACKUP_FILES_S3_*` (credencial própria do espelho, com recuo para `ZENY_BACKUP_S3_*`) só por variáveis do host; `docker/backup/run-backup-test.sh` (E10) 188 conferências, 0 falhas, em 6 min 23 s; autotestes `run-backup-selftest` 115/0, `preflight-selftest` 190/0, `roteiro-guard` 7/0, `lib-edge` 27/0, `run-gate` 43/0;
  - documentos: `docs/operacao/implantacao.md` (10 seções conferidas por `grep`), `docs/operacao/checklist-inauguracao-minima.md` (as duas listas), `docs/operacao/backup-e-restauracao.md` (destino na nuvem, imutabilidade, restauração na VPS), `docker/.env.prod.example`, `docker/prod/preflight.sh`; caminhos citados conferidos por `test -e`; ARCHITECTURE §2 (D20), §15.1–§15.3 e §18; SPEC §10 (Q-06 decidida);
  - `check_test_integrity.py --base e252453`: sem apontamento (também depois da correção). `osv-scanner` 2.7.1 (`-L` nos dois lockfiles, sem mudança na etapa): 431 + 74 pacotes, 0 Critical, 0 High, 2 Medium e 3 Low, iguais à E10; nenhuma imagem nova.
  - **Pendente do usuário (validação obrigatória):** o smoke test contra a VPS, a partir das 12:00 de 03/12, pelo `docs/operacao/implantacao.md`; resultado a registrar aqui.
- Decisões para o usuário (tomadas pela opção recomendada, revisáveis):
  - Hospedagem registrada como **D20** na ARCHITECTURE §2 (a "D2" deste roadmap colidiria com a D2 da linguagem); SPEC Q-06 decidida.
  - Imutabilidade do backup: versionamento nos buckets do repositório e do espelho, expiração das versões não correntes em 30 dias e credenciais do pgBackRest e do espelho sem `s3:DeleteObjectVersion`, `PutBucketVersioning`, `PutLifecycleConfiguration` e `PutBucketPolicy`; Object Lock descartado (depende do provedor e briga com o `expire` do pgBackRest e o `--remove` do espelho). A configuração no provedor é sua (checklist).
  - `idle_in_transaction_session_timeout=60s` só nas sessões do pool da aplicação (parâmetro de partida, como o `lock_timeout`), não no servidor: pgBackRest, Flyway e sessões manuais ficam de fora.
  - Proxy de produção: HTTP/3 desligado (nenhuma porta UDP), HSTS de 1 ano sem `includeSubDomains` nem `preload`, log de acesso ligado em JSON sem query string e sem cabeçalhos (o IP do cliente fica no log).
  - Imagens versionadas por `ZENY_VERSION` (obrigatória no override): o rollback é voltar a tag; o build é na VPS ou local com `docker save`/`docker load`.
  - `docker/prod/preflight.sh` recusa configuração de teste no `.env` de produção (CA interna, `backup-target-local`, destino de backup local ou privado, segredos de desenvolvimento, `ZENY_PAYMENTS_*`/`ZENY_FNRH_*`).
- Notas para a próxima etapa:
  - **E19** é a próxima do recorte de inauguração.
  - Configuração do PostgreSQL de produção: além do `idle_in_transaction_session_timeout`, nada foi ajustado (memória e conexões nos padrões da imagem, adequados a ~30 usuários num banco pequeno); revisar com os números da E12.
  - Risco de leitura do testador: `DayReportsArchive.archiveOne` (reporting, no fechamento do dia) renderiza o PDF e envia ao MinIO dentro de uma transação `REQUIRES_NEW`; se passar de 60 s, a sessão cai e o fechamento falha, sem corrupção, e repete. Mover a renderização e o envio para fora da transação numa etapa futura.
  - Não atacado pelo testador: sondagens extras do `.env` (`COMPOSE_PROFILES` com espaços, `$` em valores) e conferências próprias de log em 401/404/redirecionamento (o roteiro existente cobre os logs sem query string).
  - O harness deixa as tags locais `zeny-hotel-manager:tls-test` e `zeny-postgres:tls-test` como cache (remoção em `docs/operacao/implantacao.md`).
  - E18: alertas (até lá, o monitor externo do host do `implantacao.md`). E14 e E15: risco aceito do recorte.

---

## E12 — Teste de desempenho e tempo real — #pendente

**Objetivo:** medir e comprovar a RNF-06 (p95 < 300 ms nas operações comuns com ~30 usuários simultâneos) e a RNF-04 (mudanças de status de UH, tarefas, comandas e notificações chegam aos clientes conectados em até 2 s), corrigindo gargalos encontrados.

**Por que agora:** com PDV e distribuição prontos, o sistema tem a carga de operação real da inauguração.

**Dependências:** E06, E08. Independente de E09–E11; conflito possível em configurações de pool e cache.

**Escopo:**

- Scripts de carga (a criar em `perf/`, ferramenta conforme H8) com cenários: painel de UHs, consulta de disponibilidade, criação de reserva, check-in, lançamento e fechamento de comanda, sincronização offline de tarefas.
- Massa de dados sintética realista para 30 UHs (sem dados pessoais reais).
- Medição de latência ponta a ponta de eventos SSE (alteração → recebimento no cliente).
- Relatório em `docs/operacao/desempenho.md` (a criar) com resultados e ajustes feitos.

**Fora de escopo:** teste de carga em produção (pode ser repetido em E11 ou E13 pelo usuário).

**Critérios de aceite:**

- [ ] Scripts de carga em `perf/` cobrem painel de UHs, disponibilidade, criação de reserva, check-in, lançamento e fechamento de comanda e sincronização offline.
- [ ] Com ~30 usuários simultâneos, p95 < 300 ms em cada operação do cenário (relatório da ferramenta anexado ao handoff).
- [ ] Latência ponta a ponta de eventos SSE (alteração → cliente) ≤ 2 s no p95.
- [ ] A massa de dados é sintética, sem dados pessoais reais.
- [ ] Ajustes de código têm testes de regressão; build e testes oficiais passam.
- [ ] `docs/operacao/desempenho.md` registra ambiente, cenários, resultados e ajustes.

**Validação obrigatória:**

- Execução dos scripts de carga contra o compose local → métricas dentro dos limites.
- Comandos oficiais de build e teste → sucesso.

**Revisão humana:** não

**Notas para o plano:**

- Hipótese H8 (k6 ou Gatling). Leia RNF-04 e RNF-06 na SPEC §7 e os handoffs de E06 e E08; as operações mais frequentes por perfil vêm da SPEC §3.1.
- A cotação já tem medição dentro dos testes (`QuotePerformanceTest`, M4 E06: p95 de 21 a 43 ms com 30 UHs e 730 dias; nota `ZenyHotelManager - Módulo reservations (inventário, disponibilidade e reservas)`), útil como linha de base e modelo de massa. O canal SSE manda mensagens só depois do commit, com *heartbeat* e buffer em memória por tópico (nota `ZenyHotelManager - Tempo real (SSE)`): a latência é medida no cliente, não no servidor.
- Pontos de atenção da revisão: medição com cache quente ou sem concorrência real, latência SSE medida só no servidor, dados pessoais reais na massa, otimização que quebra regra de negócio.

**Bloqueios:** Nenhum bloqueio conhecido.

**Riscos e mitigação:**

- Máquina de desenvolvimento diferente do servidor final: repetir o cenário no ambiente de E11 antes do gate.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa: —

---

## E13 — Gate de inauguração (Fases 0–2) — #pendente

**Objetivo:** confirmar que o servidor está pronto para inaugurar: definição global de pronto deste marco atendida, gate de M7 concluído e um cenário ponta a ponta das Fases 0, 1 e 2 executado no ambiente de produção (ou homologação equivalente) com os fornecedores reais.

**Por que agora:** é o critério da SPEC §9 ("Para a inauguração, o mínimo são as Fases 0, 1 e 2") e a entrada do marco M9.

**Dependências:** E09, E11, E12, E16, E17, E19, E20 (que cobrem transitivamente todas as demais). Não paralelizável.

**Escopo:**

- Conferir que os gates de M0 a M7 e a homologação da FNRH (M5 E09, que o gate do M5 não exigiu) estão `#concluida` nos respectivos roadmaps.
- Rodar build, testes, verificação de módulos e do contrato numa cópia limpa.
- Cenário ponta a ponta: reserva vinda da OTA, check-in com FNRH e caução, tarefa de governança concluída offline, consumo no restaurante com NFC-e e outro lançado no quarto, fechamento do dia, check-out com NFS-e e captura, conciliação, backup e restauração.
- Checklist de inauguração em `docs/operacao/checklist-inauguracao.md` (a criar): credenciais de produção, Cadastur e FNRH (Q-12), cadastros iniciais (UHs, tarifas, cardápio, perfis fiscais, usuários e roles), a configuração do hotel (inclusive a taxa de serviço padrão, que nasce em 0%: `PUT /api/v1/hotel/tax-settings`, nota herdada do M3 E11), impressoras e agente, monitoramento e alertas (com um monitor externo simples do host, a cargo do usuário), o prazo de retenção dos backups diante do expurgo da E16, contatos de suporte dos fornecedores.
- Atualizar `docs/roadmaps/README.md` registrando a conclusão do M8 no histórico de revisões.

**Fora de escopo:** funcionalidade nova. Problemas voltam para a etapa de origem (reabrir com `#em-andamento` e registrar no handoff dela), salvo ajustes triviais de documentação.

**Critérios de aceite:**

- [ ] Os gates de M0 a M7 e a M5 E09 estão `#concluida` nos respectivos roadmaps.
- [ ] As decisões tomadas pela opção recomendada nos marcos anteriores foram revistas pelo usuário, e as revisões humanas pendentes, concluídas.
- [ ] O no-show foi executado na homologação da FNRH, ou está registrado como risco aceito pelo usuário.
- [ ] Todas as integrações estão configuradas no ambiente final, no modo decidido.
- [ ] O cenário de carga da E12 foi repetido no ambiente final, com os resultados dentro de RNF-04 e RNF-06.
- [ ] `osv-scanner scan source -r .` na data do gate: 0 Critical e 0 High, salvo risco aceito pelo usuário.
- [ ] Todos os itens da "Definição global de pronto" estão marcados, cada um com evidência.
- [ ] O cenário ponta a ponta das Fases 0–2 foi executado com os fornecedores reais, sem erro e sem divergência na conciliação.
- [ ] `docs/operacao/checklist-inauguracao.md` cobre credenciais, Cadastur e FNRH, cadastros iniciais, impressoras, monitoramento, LGPD e contatos de suporte, e foi revisado com o usuário.
- [ ] `docs/roadmaps/README.md` registra a conclusão do M8 no histórico de revisões.

**Validação obrigatória:**

- Comandos oficiais de build, teste e verificação do contrato numa cópia limpa → sucesso.
- Cenário ponta a ponta → evidências registradas.

**Revisão humana:** sim

**Notas para o plano:**

- Parta do `docs/operacao/checklist-inauguracao-minima.md` da E11 (recorte de inauguração de 03/12) para o checklist completo.
- Leia o "Evidências e handoff" de todas as etapas E01 a E12 e, nos gates de M0 a M7, as pendências que ainda dependem de ação do usuário; o checklist de inauguração é revisado com o usuário (entrevista), não só escrito.
- Convenção dos gates anteriores (handoffs dos gates de M1 a M4 nos roadmaps; resumo na nota `ZenyHotelManager - Estado por marco`): validação numa cópia limpa (`git archive`, `GRADLE_USER_HOME` novo, `--no-daemon --no-build-cache`), cenário num `docker compose` isolado (`-p` próprio, `--env-file` gerado do `docker/.env.example` fora do repositório, profile `prod`, pelo proxy, `down -v` no fim), oasdiff contra o gate anterior e o cenário do marco também como teste de integração na raiz do pacote de testes (como `MilestoneM3EndToEndTest` e `MilestoneM4EndToEndTest`).
- A captura de atualização do brain desta etapa leva o estado do marco (M8 concluído, inauguração) para a nota `ZenyHotelManager - Estado por marco`.
- Pontos de atenção da revisão: item da definição de pronto sem evidência, cenário executado só com adaptadores falsos, gate de marco anterior não concluído, checklist sem itens legais (FNRH, fiscal, LGPD).

**Bloqueios:** Nenhum bloqueio conhecido. Esta etapa só fica disponível depois que E09 e E11 forem desbloqueadas e concluídas.

**Riscos e mitigação:**

- Pendência legal fora do sistema (Cadastur, credencial FNRH, cadastro na prefeitura): listada no checklist com responsável e prazo.

**Evidências e handoff:**

- Plano: —
- Commits: —
- Revisão final: —
- Critérios verificados: —
- Decisões para o usuário: —
- Notas para a próxima etapa (marco M9): —

---

## Histórico de revisões

- 2026-10-13 — roadmap criado.
- 2026-10-13 — aplicadas as decisões da entrevista SPEC × ARCHITECTURE (regra por camadas na ARCHITECTURE §3.1; `TabClosed` tratado por listener do próprio `pos`, agora registrado na ARCHITECTURE e na SPEC §8.3): restrições de grafo e alertas reescritas, H5 simplificada (`pos` → `rates` permitido), E01, E04 e E07 ajustados (critérios, escopo e prompt).
- 2026-10-14 — E11 recebe duas pendências do M1 E04, decididas pelo usuário: migrações num job de uso único com o dono dos schemas (a `api` deixa de receber `ZENY_DB_MIGRATION_*`) e a decisão entre trilha de auditoria e métrica para o login com usuário inexistente. Nenhuma tag mudou.
- 2026-10-15 — notas herdadas do M2 acrescentadas em "Hipóteses e decisões em aberto" (SSE pelo proxy com TLS e `ZENY_FCM_*` como segredos de implantação). Nenhuma etapa reescrita; tags inalteradas.
- 2026-10-20 — nota herdada do gate do M3 (E11, decisão do usuário): configurar a taxa de serviço padrão do hotel, que nasce em 0%, na implantação; acrescentada às notas herdadas e ao checklist de inauguração da E13. Tags inalteradas.
- 2026-10-22 — migrado para o formato da skill development-roadmap com superpowers (branch `roadmap/m8-restaurante-distribuicao`, protocolo e prompt de execução únicos, etapas sem prompt e estratégia) e para o Second Brain (notas de tema no lugar das seções do CLAUDE.md, captura de atualização por etapa); decisão do usuário.
- 2026-10-27 — protocolo de execução migrado para as souls do Second Brain: a sessão roda como `orquestrador-etapa` (`claude --agent orquestrador-etapa`), e as tarefas passam por `desenvolvedor` → `testador` → verificação mecânica dos testes → `revisor-seguranca`; a captura do brain é publicada pelo `brain-escriba`. Sem fallback para os prompts padrão do superpowers nem para `executing-plans`. Nenhuma etapa, tag, evidência ou handoff mudou.
- 2026-10-29 — protocolo de execução alinhado ao template atual da skill `development-roadmap`: o orquestrador passou de `orquestrador-etapa` para `orquestrador` (`claude --agent orquestrador`), entrou o papel "Revisor de plano" (`revisor-arquitetura`, pré-condição das souls e passo 1 do prompt) e o passo "Plano" diz que o plano passa pela revisão de arquitetura do orquestrador antes de executar. Só "Como usar", "Protocolo de execução" e "Prompt de execução" mudaram; etapas, handoffs e entradas anteriores do histórico seguem como estavam.
- 2026-11-06 — revisão de arquitetura (`docs/superpowers/specs/2026-11-06-revisao-arquitetura-roadmaps-design.md`). Protocolo e prompt alinhados ao template de 2026-11-05. Novo bloco de prontidão: E14 (migrações fora da `api`, retirada da E11, bloqueada pela Q-06, da qual não depende), E15 (re-cifragem, antes só uma nota da E11), E16 (expurgo dos sensíveis da FNRH, decisão do usuário, trazido do M10) e E17 (cadeia de dependências, com o prazo do `opentelemetry-api`). O gate E13 passou a exigir essas etapas, a homologação da FNRH e a revisão das decisões pendentes. E10 passou a ter revisão humana. Texto do "mecanismo genérico de falha", que não existe, corrigido; serviço `backup` marcado como a criar. O marco ficou com 18 etapas, acima da referência da skill: divisão em dois arquivos oferecida ao usuário, não aplicada. Nenhuma etapa renumerada; tags existentes inalteradas.
- 2026-11-06 — achados do `revisor-arquitetura` sobre a revisão, corrigidos. Decisões do usuário: conta `WALK_IN` por comanda (E04, D18) e Prometheus com Alertmanager (nova E18, D19). A E11 passou a depender de E15 e E18 e só configura as integrações já homologadas; o gate confere as demais. Novos critérios: restauração utilizável (E10), rollback de versão (E14), teto para a retenção do expurgo (E16), ARI nas pendências do fechamento (E08), A&B no snapshot (E06) e, no gate, no-show homologado, integrações, carga no ambiente final e scanner.
- 2026-11-21 — pendências do M6 encaminhadas pelo `arquiteto` na sincronização do M7 (skill `development-roadmap`, modo atualização; `main` em `8450920`). Etapa nova **E19** (pendências da FNRH agrupadas no fechamento enquanto a integração estiver desligada), no bloco "Prontidão para operação real", cumprindo a decisão do usuário H24 c do M6; o usuário deixou ao `arquiteto` escolher entre o gate E13 e uma etapa de manutenção, e ficou a etapa própria porque o gate não aceita funcionalidade nova e a E16 (expurgo) tem outro objetivo e é irreversível. O gate E13 passou a depender da E19, a exceção do cabeçalho passou a incluí-la e a definição global de pronto ganhou o item. A **E17** passou a cobrir também o `commons-lang3` 3.16.0 do buildscript e o `logback-core` 1.3.16 do `ktlint` (decisão do usuário H8 b do M7, conferidos com `osv-scanner` na mesma data). O marco passa a ter 19 etapas, acima da referência da skill; a divisão em dois arquivos segue oferecida e não aplicada. O resto do roadmap não foi sincronizado com o código: isso fica para antes do primeiro lote do M8 (regra 2). Nenhuma etapa renumerada; tags existentes inalteradas.
- 2026-11-27 — **recorte de inauguração** (hotel real usa o sistema a partir de 2026-12-03; decisões do usuário e do coordenador, aplicadas pela skill `development-roadmap` no modo atualização). D2 (Q-06) decidida pelo usuário: servidor na nuvem (VPS) com HTTPS (Caddy com Let's Encrypt). Seção nova "Recorte de inauguração (03/12/2026)" no cabeçalho: ordem E10, E11, E19, exceção ao pré-requisito (M7 parado com E04 a E08 e a E19 do M7 pendentes e a E20 estacionada na branch `roadmap/m7-pagamentos-fiscal`), "Escolha" pela ordem do recorte, sincronização com o código só na etapa em execução, linha de corte na noite de 2026-12-01 e a lista do que fica para depois. **E11** desbloqueada (`#bloqueada` → `#pendente`), renomeada para "Ambiente de produção na nuvem (VPS)", com dependência só da E10 (E14, E15 e E18 saem, com risco aceito e monitor externo do host como compensação) e escopo reduzido para 03/12 (override de produção com TLS, segredos, integrações não homologadas desligadas, destino real do backup, `implantacao.md`, smoke test e `checklist-inauguracao-minima.md`); saíram o alerta no destino real, a configuração de integrações homologadas, a rotação de chaves e a pendência do M1 E04. **E10** sem a métrica e o alerta de backup atrasado (passam para a **E18**) e com Revisão humana `não`. **E16** fora do recorte, com a R4 valendo como prazo-limite de 2026-12-20 (decisão revisável do coordenador, prós e contras na etapa). **E19** entra no recorte como terceira. Protocolo e prompt alinhados ao novo ciclo das souls (sem revisão por fatia, revisão de arquitetura numa rodada só quando a etapa a exige, testador só com `Riscos:`, uma etapa por sessão). Nenhuma etapa renumerada; só a tag da E11 mudou.
- 2026-11-27 — **prazo da build** (correção do usuário no mesmo dia): a implantação na VPS começa em qui 03/12, com a build entregue até as 12:00. A execução vai até qua 02/12, e a linha de corte passa para a noite de qua 02/12. A manhã de 03/12 fica só para integrar o lote em andamento e gerar a build. A implantação, o smoke test, o cadastro dos dados reais, a validação no Windows e o ensaio geral ficam com o usuário, a partir das 12:00 de 03/12. Tags inalteradas.
- 2026-11-28 — **extensão do recorte de inauguração** (decisão do usuário; E10, E11 e E19 `#concluida` na madrugada de 28/11): segunda leva antes de 03/12, na ordem E18 (alertas entregues a uma pessoa, com produção na VPS), E17 (dependências), E14 (migrações fora da `api`) e E16 (expurgo, por último: irreversível e com revisão humana). A exceção ao pré-requisito do cabeçalho passa a valer para as quatro, que não dependem de pagamento integrado nem do fiscal. Dependências conferidas, nenhuma ajustada: a E18 depende só da E10 e da M6 E10, concluídas; E17, E14 e E16 não têm dependência no roadmap. Escopo ajustado: a E14 conflita com o procedimento de implantação da E11 e passa a atualizá-lo (override, pré-voo, `implantacao.md` e checklist mínimo); a E18 leva o destino de entrega ao override e ao procedimento. Nota da decisão revisável da E16 atualizada (prazo-limite de 2026-12-20 mantido; primeira execução real só depois da simulação revisada). Linha de corte e entrega da build inalteradas. Tags inalteradas.
- 2026-11-28 — **preparação para a cadeia automática de lotes** (decisões do usuário; skill `development-roadmap`, modo atualização, `main` em `1e18d53`). Etapa nova **E20** (correções da verificação independente de 2026-11-28 sobre `ab32050`: procedimento de implantação, `idle_in_transaction_session_timeout` nas etapas do fechamento, `forward-headers-strategy` no `prod` e verificação do backup com o `compose.prod.yaml`), no bloco "Prontidão para operação real" e na segunda leva do recorte, antes da E18; o gate E13 passou a depender dela. **Tag de inauguração:** a build de 03/12 sai da tag anotada local `inauguracao-2026-12-03`, criada pelo orquestrador que fechar a última etapa do recorte, no merge dela na `main` e sem push; correção depois da tag pela branch `hotfix/inauguracao`; etapas de fora do recorte podem seguir depois da linha de corte, porque não entram na build. **E14 e E16** com "Revisão humana: não": o lote não para nelas, e a revisão acontece antes de implantar (lista "Revisões antes de implantar" do `docs/roadmaps/README.md`); a E16 ganhou o critério do job em simulação ou desligado em produção até o usuário ligar. Depois do recorte, a "Escolha" volta à ordem do documento, com a exceção do pré-requisito do cabeçalho mantida; a sincronização da regra 2 fica restrita à etapa em execução em todo o marco, sem parar ("Como usar", recorte e passo "Conferência"). Tabela de Papéis trocada pela do template atual (modelos e esforço do desenvolvedor e do testador, condições do revisor de plano), com o passo "Plano" alinhado; o limite de 1 etapa do prompt já estava. A exceção do pré-requisito do cabeçalho passa a citar a E20 (E14–E20), para o caso de ela ficar fora do recorte. Nenhuma etapa renumerada; tags existentes inalteradas.
- 2026-11-30 — **tag de inauguração móvel** (decisão do usuário; skill `development-roadmap`, modo atualização): até a linha de corte, a tag `inauguracao-2026-12-03` acompanha a `main` verde (`docs/roadmaps/README.md`), e a build de 29/11 fica em `inauguracao-2026-12-03-base`. Itens "Entrega da build" e "Tag de inauguração" do recorte atualizados. Etapas inalteradas.
- 2026-12-01 — orquestrador, lote sem etapa (cadeia automática): recorte concluído e M7 E04–E08 pendentes, então nenhuma etapa elegível pelo pré-requisito do cabeçalho; tag `inauguracao-2026-12-03` movida de `1772346` para `db424c5` (merge da M7 E19), com as condições conferidas no estado do recorte. Nenhuma tag de etapa mudou.
- 2026-12-01 — orquestrador, segundo lote sem etapa do dia (cadeia automática): M7 E04–E08 continuam pendentes, então nenhuma etapa elegível; tag `inauguracao-2026-12-03` movida de `db424c5` para `2f1b8bf` (merge da M7 E23; entram as M7 E24, E25 e E23), com as condições conferidas no recorte. Etapas inalteradas.
- 2026-12-03 (entrevista de decisões do usuário, fora de lote): D1 decidida (HotelRunner); a E09 segue `#bloqueada`, agora pelas credenciais de sandbox (e pela E08). H6 (Q-08) confirmada. Nenhuma outra tag mudou.
