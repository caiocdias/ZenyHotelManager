# M8 E20 — Correções da verificação de 28/11 — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** corrigir, antes da build de 03/12, a transação das etapas do fechamento sob o `idle_in_transaction_session_timeout`, os cabeçalhos do proxy no perfil `prod` e os passos do procedimento de implantação e de backup apontados pela verificação independente de 2026-11-28 (sobre a `main` em `ab32050`).

**Architecture:** o ponto comum de todas as etapas do fechamento é `EndOfDayRunTransitions.complete` (`@Transactional`, roda `handler.execute` dentro da transação que trava a linha `endofday.run`); ela passa a abrir com `SET LOCAL idle_in_transaction_session_timeout = '30min'`, no padrão do `SET LOCAL` que a `AdvanceBusinessDateStep` já usa (`JdbcClient`). O perfil `prod` ganha `server.forward-headers-strategy: native` (Tomcat `RemoteIpValve`, que confia nos IPs privados da rede do compose, onde está o Caddy). Os documentos de operação são corrigidos item a item.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (Tomcat), Spring transactions (`TransactionTemplate`, `REQUIRES_NEW`), PostgreSQL 18, Testcontainers 2, Docker Compose.

**Spec:** `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md`, seção "E20 — Correções da verificação de 28/11" (cópia em `etapa.md` do workspace), com o "Recorte de inauguração (03/12/2026)" e as "Restrições e invariantes" do mesmo arquivo.

Riscos: concorrência; dado pessoal ou segredo (troca da senha do admin no procedimento); parsing de entrada externa não confiável (`X-Forwarded-*`); migração ou escrita destrutiva de dados (recriar os volumes depois do ensaio geral, no procedimento)

## Global Constraints

- Sem migração; voltar é reverter o commit (configuração, código da transação e documentação).
- O limite de transação ociosa **fora** das etapas do fechamento continua em 60 s (`application.yaml`, `options: "-c lock_timeout=10s -c idle_in_transaction_session_timeout=60s"`); o ajuste é `SET LOCAL` (vale só na transação), nunca `SET` de sessão nem mudança no `options`.
- O `lock_timeout` de 10 s continua valendo dentro das etapas.
- Contrato: `api/openapi.yaml` sem mudança; `.github/scripts/check-api-breaking.sh main` sem `ERR` em `/api/v1`.
- Fora de escopo: a implantação na VPS (fica com o usuário); as mudanças da E18 (alertas) e da E14 (migrações fora da `api`) no mesmo procedimento.
- Documentação e commits em pt-BR; código em inglês (D17). Referência técnica nunca vai ao `CLAUDE.md`.
- Segredos: nenhum valor real nos documentos; comandos que tocam senha leem de variável (`read -rs`), nunca de argumento de processo.
- Comandos de build e teste com limite de tempo (`timeout`), sem laço de espera.

## Review Focus

1. Vazamento do ajuste para a conexão do pool: depois do commit (e do rollback) da etapa, a mesma conexão física volta com `idle_in_transaction_session_timeout` = `1min`.
2. Nova tentativa de uma etapa que falhou: a retomada roda de novo em `complete` com o ajuste, e conclui.
3. Etapa que falha (exceção em `execute`) com o ajuste: rollback normal, a etapa fica falha, sem efeito colateral do `SET LOCAL`.
4. Atrás do Caddy, a URL do anexo sensível (`FilesController.serverUrl`) sai em `https://` com o host público; um cliente fora da rede do compose não consegue forjar `X-Forwarded-*` (o Caddy sobrescreve e o `RemoteIpValve` só confia em IP privado).
5. Rollback do procedimento com a imagem da tag anterior ausente: o procedimento não reconstrói da árvore atual com a tag antiga (`--no-build` falha alto em vez disso).

## Revisão de arquitetura

- **Veredito:** aprovado com notas (rodada 0, `revisor-arquitetura` em opus, agente `a8046f4407bad4705`), sem Crítico.
- **Correções aplicadas no plano:** (1) teto finito de 30 min em vez de 0, com a alternativa descartada registrada; (2) texto da §9/§15 e do comentário do `application.yaml` sobre o atraso do download offline de todas as fontes enquanto a etapa dura; (3) decisão de confiança do `forward-headers-strategy: native` registrada na ARCHITECTURE §15 pela Task 2; (4) `Riscos:` ampliado (segredo, entrada externa, escrita destrutiva) e `Confere com:` em todos os critérios.
- **Menores aplicados:** laço do pool limitado a `maximum-pool-size`; Review Focus 4 para o ensaio geral, com item na "Verificação"; Task 2 no limite de tamanho, em série com a Task 1.
- **Não verificado pelo revisor:** comportamento do Caddy 2.11 com `X-Forwarded-*` (documentação), sub-rede real do compose na VPS, duração real das etapas.

---

### Task 1: Etapas do fechamento com teto próprio de transação ociosa (30 min)

**Objetivo:** a transação externa de toda etapa do fechamento (NoShow, RoomCharges, Reports e as demais, pelo ponto comum `EndOfDayRunTransitions.complete`) deixa de ser derrubada pelo `idle_in_transaction_session_timeout` enquanto o trabalho por item roda em `REQUIRES_NEW`, sem vazar o ajuste para outras transações da mesma conexão.

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/endofday/application/` (`EndOfDayRunTransitions.kt`; KDoc de `EndOfDaySteps.kt`, item "Transação"); comentário do `options` em `src/main/resources/application.yaml` (só o comentário: dizer que as etapas do fechamento desligam o limite com `SET LOCAL`); `docs/ARCHITECTURE.md`, parágrafo "Produção na VPS (M8 E11)" (§15: "As sessões da aplicação no banco levam `idle_in_transaction_session_timeout=60s`…" ganha a exceção da transação das etapas do fechamento, com o motivo) e a frase do cursor offline (§9, "`idle_in_transaction_session_timeout` limita o atraso": a transação de uma etapa do fechamento já tem xid desde o `FOR NO KEY UPDATE` de `endofday.run`, então segura o download de **todas** as fontes, para todos os aparelhos, enquanto dura, até o teto de 30 min, mesmo sem escrever em tabela sincronizável); o comentário do `options` no `application.yaml` (linha ~61, "nenhuma chamada externa nem long-poll fica dentro de transação") passa a registrar a exceção; teste novo em `src/test/kotlin/com/zeny/hotel/endofday/`.

**Tamanho:** ~40 min; 2 arquivos de produção (mais o comentário no `application.yaml`).

**Depende de:** nenhuma.

**Interfaces:**
- Produz: nenhuma interface nova. `EndOfDayRunTransitions.complete(runId, stepName, attempts, work)` mantém assinatura e semântica; a primeira instrução SQL da transação passa a ser `SET LOCAL idle_in_transaction_session_timeout = '30min'` (constante nomeada no próprio arquivo, com o motivo no KDoc).

**Decisão de valor (revisão de arquitetura, nota 1):** teto finito de `30min`, não `0`. Com 30 UHs uma etapa real leva segundos a poucos minutos, então 30 min fica muito acima dela; e o teto derruba uma transação externa presa (por exemplo, parada em I/O externo como o arquivo no S3 da E13), soltando a trava `FOR NO KEY UPDATE` de `endofday.run` e o horizonte do snapshot, coisa que o ShedLock com *keep-alive* não faz. Alternativa descartada: `0` (download offline e vacuum parados sem limite até reiniciar a `api`). O `lock_timeout` de 10 s e o `statement_timeout` da etapa de avanço continuam valendo.

**Critérios de aceite:**
- [ ] Teste de integração (`@IntegrationTest`) que roda uma etapa por `EndOfDayRunTransitions.complete` (ou pelo motor, com um `EndOfDayStepHandler` de teste) cujo `execute` faz trabalho em `REQUIRES_NEW` (pelo `EndOfDayItems.inOwnTransaction`) que dura mais que o `idle_in_transaction_session_timeout` em vigor na transação externa, reduzido no teste (por exemplo, uma transação externa de teste aberta por `TransactionTemplate` com `SET LOCAL idle_in_transaction_session_timeout = '300ms'` em que o `complete` entra por `REQUIRED`, e um item que dorme ~1,5 s); a etapa conclui (`complete` devolve `true`, a etapa fica concluída). Confere com: `timeout 900 ./gradlew test --tests 'com.zeny.hotel.endofday.EndOfDayIdleTransactionTest'`.
- [ ] O mesmo teste, com a linha do `SET LOCAL` comentada, falha (sessão encerrada pelo servidor); o desenvolvedor registra no relatório a saída vermelha (nome do teste e a exceção) antes de aplicar a correção. Confere com: o trecho da saída vermelha no relatório da fatia.
- [ ] Teste de não vazamento: dentro da transação da etapa, capture `pg_backend_pid()`; depois do commit, segure ao mesmo tempo até `maximum-pool-size` conexões do pool (sem laço de espera), falhe se a mesma `pg_backend_pid()` não aparecer, e confira `SHOW idle_in_transaction_session_timeout` = `1min` (Review Focus 1); o mesmo depois de uma etapa cujo `execute` lança exceção (Review Focus 3). Confere com: `timeout 900 ./gradlew test --tests 'com.zeny.hotel.endofday.EndOfDayIdleTransactionTest'`.
- [ ] `IdleInTransactionTimeoutTest` continua verde (o limite de 60 s fora do fechamento não mudou): `timeout 900 ./gradlew test --tests 'com.zeny.hotel.shared.IdleInTransactionTimeoutTest' --tests 'com.zeny.hotel.endofday.*'`.

**Verificação da tarefa:** `timeout 1200 ./gradlew test --tests 'com.zeny.hotel.endofday.*' --tests 'com.zeny.hotel.shared.IdleInTransactionTimeoutTest' && timeout 600 ./gradlew lint`.

---

### Task 2: Perfil `prod` atrás do proxy e procedimentos de implantação e backup

**Objetivo:** o perfil `prod` aceita os cabeçalhos do Caddy (URL do anexo em `https://`), e `docs/operacao/implantacao.md` e `docs/operacao/backup-e-restauracao.md` passam a cobrir cada item do Escopo da E20.

**Áreas tocadas:** `src/main/resources/application.yaml` (documento `on-profile: prod`); `docs/ARCHITECTURE.md` §15, parágrafo "Produção na VPS (M8 E11)" (a decisão de confiança: `native`, pelo `RemoteIpValve` do Tomcat, que só confia em IP privado; a `api` não publica porta; depende do Caddy sobrescrever os `X-Forwarded-*` do cliente, comportamento padrão sem `trusted_proxies`; alternativa `framework` descartada, porque o `ForwardedHeaderFilter` confia em qualquer origem); `src/test/kotlin/com/zeny/hotel/shared/ProdProfileConfigurationTest.kt`; `docs/operacao/implantacao.md`; `docs/operacao/backup-e-restauracao.md`; `docs/operacao/checklist-inauguracao-minima.md` só se ele repetir um comando corrigido aqui.

**Tamanho:** ~60 min (no limite; se passar, o desenvolvedor avisa no relatório); 1 arquivo de produção (`application.yaml`) e 2–3 documentos.

**Depende de:** nenhuma.

**Interfaces:**
- Produz: no perfil `prod`, `server.forward-headers-strategy: native`, com comentário (Caddy na rede do compose, IP privado, confiado pelo `RemoteIpValve` do Tomcat; a URL de `FilesController.serverUrl` sai em `https://`).

**Critérios de aceite:**
- [ ] `ProdProfileConfigurationTest` ganha o teste `cabecalhos do proxy aceitos` que confere `server.forward-headers-strategy` = `native` no perfil `prod`, no estilo dos testes já existentes na classe. Confere com: `timeout 600 ./gradlew test --tests 'com.zeny.hotel.shared.ProdProfileConfigurationTest'`.
- [ ] `implantacao.md`, "Atualização" (passo 3): antes de construir, `git fetch` e `git checkout <commit>` do commit a implantar (o Caddyfile e os scripts montados do checkout ficam no mesmo commit da imagem).
- [ ] `implantacao.md`, "Rollback" (passo 1): `git fetch` (se preciso) e `git checkout` do commit registrado da versão anterior antes de subir; o passo 2 usa `$DC up -d --no-build`, com a explicação de que `up -d` com a tag ausente reconstrói da árvore atual e rotula com a tag antiga; com a imagem ausente, reconstruir do commit registrado ou `docker load` (Review Focus 5).
- [ ] `implantacao.md`: a construção da imagem sai dos "Pré-requisitos" e vira um passo da "Instalação" depois do `.env` (e do pré-voo); os "Pré-requisitos" ficam só com o que se prepara antes.
- [ ] `implantacao.md`, "Pré-requisitos": tamanho mínimo da VPS (pelo menos 4 GB de RAM, porque a construção usa `-Xmx2g`; conferir o valor no `docker/Dockerfile` ou no `gradle.properties` e citar de onde vem), a instalação do Docker Engine e do Compose v2 (comando oficial ou link para a documentação oficial da distribuição), e `dig` e `nmap` (pacotes, por exemplo `dnsutils`/`bind9-dnsutils` e `nmap`, ou as alternativas `getent hosts`/`host` e um teste com `curl`/`nc` de fora).
- [ ] `implantacao.md`: `$DC` definido antes do primeiro uso (hoje só aparece em "Primeira cópia do backup"), num ponto da "Instalação" antes de qualquer comando que o use, e os comandos anteriores que repetem o `docker compose -f … -f …` podem passar a usá-lo.
- [ ] `implantacao.md`, "Primeiro boot", passo 1: comandos concretos da troca da senha do admin (`read -rs`, `curl` com `jq` para o `login` → `accessToken` → `POST /api/v1/auth/password` → `refresh`), com os nomes dos campos conferidos nos DTOs de `iam` (`src/main/kotlin/com/zeny/hotel/iam/`) e no `api/openapi.yaml`, sem senha em argumento de processo (corpo por `--data @-` ou `--data-binary @-` a partir de variável, por exemplo).
- [ ] `implantacao.md`, seção nova "Depois do ensaio geral: limpar o banco e a data operacional da abertura" (pedido do `ZenyHotelManager-DesktopFront` para o roteiro de inauguração): como recriar o banco e os anexos do ensaio (volumes do `db` e do `storage`, com o comando exato e o aviso de que apaga tudo), o que acontece com o repositório do pgBackRest e o espelho dos anexos que guardam o ensaio (o banco novo tem outro *system identifier* e a stanza existente recusa; dizer o caminho conferido em `backup-e-restauracao.md` e no `docker/backup/`, por exemplo um prefixo novo no bucket por variável do `.env`, e que o bucket não deixa apagar versões), o primeiro boot de novo (admin inicial) e qual data operacional a VPS deve ter na abertura real: o hotel nasce com a data operacional = hoje no fuso do hotel (`America/Sao_Paulo`), então o banco é recriado no dia da abertura e a data é conferida por `GET /api/v1/hotel/business-date` antes do primeiro check-in.
- [ ] `backup-e-restauracao.md`: a "Verificação do backup" (diária) e o passo 1 de "Depois de restaurar" usam o `docker/compose.prod.yaml` junto com o `docker/compose.yaml` (por `$DC` com a definição repetida ou referenciada), sem quebrar os trechos que valem para o ambiente de desenvolvimento (diga qual comando vale em cada um, se ambos ficarem).
- [ ] Os critérios de documento acima conferem com: inspeção do diff item a item no relatório, mais `grep -n -- '--no-build\|^ *DC=\|read -rs\|git checkout\|business-date\|compose.prod.yaml' docs/operacao/implantacao.md docs/operacao/backup-e-restauracao.md` com a saída no relatório.
- [ ] Review Focus 4 fica para o ensaio geral (o `run-tls-test.sh` não sobe anexo sensível): o procedimento, na "Verificação", ganha o item de conferir que a URL de download de um anexo sensível sai em `https://<domínio>`.
- [ ] Cada comando novo ou alterado é conferido contra o arquivo que ele usa (serviços e variáveis do `docker/compose.yaml`, `docker/compose.prod.yaml`, `docker/.env.prod.example`, scripts de `docker/prod/`); o relatório lista, item a item, o Escopo da E20 e a linha do documento que o atende.

**Verificação da tarefa:** `timeout 600 ./gradlew test --tests 'com.zeny.hotel.shared.ProdProfileConfigurationTest' && timeout 600 ./gradlew lint && docker compose -f docker/compose.yaml -f docker/compose.prod.yaml --env-file docker/.env.prod.example config -q` (se o último falhar só por variável obrigatória vazia no modelo, registre a saída no relatório e diga o motivo).
