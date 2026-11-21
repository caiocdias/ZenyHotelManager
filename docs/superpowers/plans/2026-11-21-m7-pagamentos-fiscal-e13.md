# E13 do M7 — Métricas do fechamento no primeiro boot e Menores dos roteiros do gate: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** o primeiro boot com banco novo deixa de registrar o `WARN` do `EndOfDayMetrics` (hotel ainda não criado passa a ser "sem dado"), e os roteiros do gate em `docker/gate/` deixam de ter os Menores herdados da M6 E12 e da M5 E12.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`, seção "E13", H8 e "Base técnica herdada do M6"; handoff da M6 E12 (`docs/roadmaps/roadmap-m6-operacao-fechamento.md`, "Decisões para o usuário", item do `EndOfDayMetrics`, e "Menores para o handoff") e da M5 E12 (Menores do gate); `docker/gate/README.md`. Brain: `ZenyHotelManager - Módulo endofday` (métricas), `ZenyHotelManager - Docker, observabilidade e CI` (gate) e as capturas pendentes da M6 E12 (`cd8a9129`) e da sincronização do M7 (`99b9e258`). Código: `endofday/infrastructure/EndOfDayMetrics.kt`, `hotel/HotelApi.kt` (`profile(): CurrentHotelProfile?`), `docker/gate/*`.

**Architecture:** no `EndOfDayMetrics.refresh`, uma consulta explícita a `HotelApi.profile()` antes da leitura: `null` (hotel ainda não criado) mantém o snapshot anterior (nulo no boot, gauges `NaN`) sem log; qualquer exceção da leitura continua `WARN` só com a classe. Nos roteiros, as correções ficam na `lib-roteiro.sh` (um lugar só para os controles de segredo), com um autoteste novo sem Docker (`docker/gate/lib-selftest.sh`) que prova os casos sintéticos; a prova completa são os dois gates (m5 e m6) num banco novo, que o orquestrador roda no fim da etapa.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Micrometer, Bash, jq, WireMock 3.13.2 (imagem do `fnrh-mock`).

**Riscos:**
- **dado pessoal ou segredo:** a varredura do gate (`leak_sweep`/`leaked_kinds`) passa a procurar também a forma escapada em JSON e a cobrir as linhas fora do JSON; uma regressão aqui deixa passar vazamento no log (Task 2). A métrica não pode levar mensagem do banco no `WARN` (Task 1).

## Global Constraints

- Só "hotel ainda não criado" vira "sem dado"; qualquer outra falha da leitura continua `WARN`, só com a classe da exceção (`error.javaClass.simpleName`), sem mensagem do banco (roadmap E13, "Riscos e mitigação").
- Sem endpoint novo, sem migração, sem dependência nova e sem mudança no contrato OpenAPI: `checkOpenApi` sem diferença.
- Readiness sem dependência nova; sem `HealthIndicator` (ARCHITECTURE §16).
- Fora de escopo: o `WARN` do PDFBox (continua esperado); o `m7-roteiro.sh` e o `run-gate.sh … m7` (E12); os Menores de teste da M6 E13; as dependências do scanner (M8 E17).
- O gate nunca lê nem toca o `docker/.env` do usuário; `down -v` no fim; o projeto `zeny` é recusado (regras do `docker/gate/README.md`, que continuam).
- Código em inglês; comentários de script, KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (Gradle: `LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. O desenvolvedor não roda o `run-gate.sh` completo (de 21 a 54 min por roteiro): o orquestrador roda os dois gates no fim da etapa.

## Review Focus

1. **Hotel criado entre a consulta ao perfil e a leitura:** a leitura que vier depois funciona normalmente e preenche os gauges; nenhuma corrida gera `WARN`. Teste na Task 1 (perfil nulo numa chamada e presente na seguinte).
2. **Banco indisponível (ou a consulta ao perfil falhando):** a falha da própria consulta ao perfil não é tratada como "hotel não criado": continua `WARN` com a classe, e os gauges ficam `NaN`. Teste na Task 1.
3. **Segredo com aspas, barra invertida ou não-ASCII:** a varredura acusa o valor cru e as formas escapadas pelo encoder JSON (`\"`, `\\`, `\uXXXX` em minúsculas e maiúsculas, se o encoder as usar). Caso no autoteste da Task 2.
4. **Duas execuções simultâneas no mesmo workdir:** a segunda sai com 2 sem tocar no env, na saída nem no projeto da primeira; uma execução que caiu sem limpar deixa uma mensagem clara de como liberar o workdir. Caso no autoteste ou num teste de script da Task 2.
5. **Linha do log da `api` fora do JSON com segredo ou com `ERROR`/`Exception`:** acusada pela revisão do log, não só contada. Caso no autoteste da Task 2.

## Decisões do plano

- **D1 — como tratar o boot (padrão para as métricas de integração do M7).** Consulta explícita (`HotelApi.profile() == null` → "sem dado", sem log), e não atraso inicial: o atraso esconde só a primeira leitura e falharia de novo num boot lento ou num hotel criado depois de 30 s; a consulta vale para qualquer instante. O padrão fica registrado no handoff para o `payments` (E01) e o `fiscal` (E06): leitura agendada que depende do hotel confere `profile()` antes e trata `null` como "sem dado", sem `WARN`.
- **D2 — prova do boot com banco novo.** Teste de unidade (`HotelApi` falso com `profile()` nulo e `ListAppender` do Logback no logger do `EndOfDayMetrics`) e, ponta a ponta, os gates m5 e m6 do fim da etapa, que sobem um banco novo e reprovam qualquer `WARN` fora da lista (a entrada do `EndOfDayMetrics` sai da lista nesta etapa). Sem teste de integração novo com banco próprio: o banco compartilhado já tem o hotel.
- **D3 — `gate.env` no mesmo workdir: recusa.** O `run-gate.sh` toma uma trava atômica do workdir (por exemplo, `mkdir <workdir>/.gate.lock`) antes do `gate-env.sh`; sem a trava, sai com 2 dizendo que outra execução usa o workdir e como liberá-lo; o `trap` da execução que a tomou a solta no fim. O `gate-env.sh` também recusa (saída 2) sobrescrever um `gate.env` existente. Alternativa descartada: um env por projeto (`gate.<projeto>.env`), que ainda deixaria a saída `<roteiro>-roteiro.out` em disputa.
- **D4 — linhas fora do JSON.** A `lib-roteiro.sh` ganha `NON_JSON_ALLOWED` (prefixos permitidos, comum aos roteiros, com os `WARNING:` da JVM que os gates do M6 registraram). Cada linha fora do JSON é redigida e entra nos grupos da revisão; a que não casa com a lista conta como inesperada (`LOG_UNEXPECTED`) e reprova o gate, como um `WARN` fora da lista. A varredura de segredo já lê o log inteiro, inclusive essas linhas; o autoteste prova.
- **D5 — forma escapada.** `secret` registra, além do valor cru, a forma que o encoder JSON do log produz (a codificação do valor por `jq` com e sem `-a`, sem as aspas das pontas), sem duplicar quando coincidem; a contagem de "valores procurados distintos" continua contando valores, não formas.

## Revisão de arquitetura

- **Veredito:** dispensada. Conferi: a etapa não cria nem contraria decisão da ARCHITECTURE (não há ADRs no projeto), não muda contrato público (sem endpoint, DTO ou `api/openapi.yaml`), não mexe em persistência nem migração, não cria nem muda fronteira de módulo (o `EndOfDayMetrics` já usa a `HotelApi`, aresta `endofday → hotel` existente) e não traz peça nova de runtime (os scripts do gate ficam fora da imagem e da CI).

---

### Task 1: `EndOfDayMetrics` sem `WARN` antes de o hotel existir

**Objetivo:** o `refresh` agendado trata hotel ainda não criado como "sem dado", sem log; outras falhas continuam `WARN` com a classe; a entrada do `EndOfDayMetrics` sai da `WARN_ALLOWED` dos dois roteiros e da tabela "WARN e ERROR esperados" do `docker/gate/README.md`.

**Áreas tocadas:** `src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayMetrics.kt` (e o KDoc dele), `src/test/kotlin/com/zeny/hotel/endofday/EndOfDayMetricsTest.kt` (ou um teste novo ao lado, se o existente for do testador), `docker/gate/m5-roteiro.sh`, `docker/gate/m6-roteiro.sh` (só a `WARN_ALLOWED`), `docker/gate/README.md` (tabela e contagens que citam o `WARN` do boot).

**Tamanho:** ~30 min; 4 arquivos de produção ou de gate.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `HotelApi.profile(): CurrentHotelProfile?` (já existe; `null` = hotel não criado).
- Produz: o padrão D1, citado no handoff para a E01 e a E06.

**Critérios de aceite:**
- Com `profile()` nulo, `refresh()` não registra nenhum evento de log no logger do `EndOfDayMetrics` e os gauges (`zeny.endofday.runs.failed` e os demais do componente) leem `NaN`; na chamada seguinte, com o perfil presente, os gauges passam a ter o valor lido. Teste: `EndOfDayMetricsTest` (casos `hotel ainda não criado não registra WARN e deixa NaN` e `primeira leitura depois de o hotel existir preenche os gauges`).
- Com a leitura lançando uma `RuntimeException` com mensagem de banco (por exemplo, `DataAccessResourceFailureException("connection refused to db:5432 password=x")`), há exatamente um `WARN` com a classe e sem a mensagem, e os gauges ficam `NaN`; o mesmo quando a própria `profile()` lança. Teste: os mesmos casos do `EndOfDayMetricsTest`/`EndOfDayMetricsAttackTest` (sem alterar asserções existentes do testador).
- `grep -n 'EndOfDayMetrics' docker/gate/m5-roteiro.sh docker/gate/m6-roteiro.sh docker/gate/README.md` sai vazio (ou só com texto histórico explícito, sem entrada na lista nem na tabela).
- Verificação da fatia: `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.endofday.EndOfDayMetrics*' --no-daemon` e `timeout 900 ./gradlew lint --no-daemon` verdes.

### Task 2: Menores dos roteiros do gate

**Objetivo:** corrigir na `lib-roteiro.sh`, no `m6-roteiro.sh`, no `run-gate.sh`/`gate-env.sh` e no mock da FNRH os Menores listados na E13, com um autoteste sem Docker que prove os casos da biblioteca.

**Áreas tocadas:** `docker/gate/lib-roteiro.sh`, `docker/gate/m6-roteiro.sh`, `docker/gate/run-gate.sh`, `docker/gate/gate-env.sh`, `docker/gate/fnrh-mock/mappings/*.json` (os que copiam valor do pedido), `docker/gate/README.md`, novo `docker/gate/lib-selftest.sh`.

**Tamanho:** ~55 min; 7 arquivos de gate (mais os mapeamentos do mock que copiam valor do pedido).

**Depende de:** nenhuma (toca o README e o `m6-roteiro.sh` depois da Task 1; em série).

**Interfaces:**
- Produz: `docker/gate/lib-selftest.sh` (carrega a `lib-roteiro.sh` com `T` e `OUT` temporários, sem `docker`, e sai 0 só se todos os casos passam; imprime um caso por linha); `NON_JSON_ALLOWED` na `lib-roteiro.sh`; a recusa do workdir em uso no `run-gate.sh` (saída 2). A E12 do M7 escreve o `m7-roteiro.sh` sobre essa biblioteca.

**Critérios de aceite:**
- **Forma escapada (D5):** um valor registrado com `secret` contendo não-ASCII (`Rua das Acácias`), aspas e barra invertida é acusado por `leaked_kinds` num arquivo que só tem a forma escapada pelo encoder (`Rua das Ac\u00e1cias`, `\"`, `\\`) e num que só tem a forma crua; um arquivo sem nenhuma das formas dá `nenhum`. Prova: casos do `lib-selftest.sh`, com a saída citada no relatório.
- **`@tsv` (Menor da M6 E12):** uma mensagem de `WARN` com `C:\tmp\x` chega à revisão do log com uma barra só (`C:\tmp\x`) e casa com uma entrada da `WARN_ALLOWED` escrita com uma barra. Prova: caso do `lib-selftest.sh`.
- **Linhas fora do JSON (D4):** um log sintético com uma linha JSON válida, um `WARNING:` da JVM permitido, uma linha crua com `Exception in thread` e uma com um valor registrado como `secret` dá: o `WARNING:` aceito, a linha de exceção contada como inesperada e listada redigida, e a varredura acusando o segredo na linha crua. Prova: caso do `lib-selftest.sh`.
- **`m6-roteiro.sh`:** sem laço de espera próprio (`grep -nE 'while :|until ' docker/gate/m6-roteiro.sh` vazio; as esperas usam o `poll` da lib) e sem `RES_ID` global (a variável só aparece como `local` ou parâmetro de função; `grep -n 'RES_ID' docker/gate/m6-roteiro.sh` citado no relatório).
- **Workdir em uso (D3):** com a trava presente, `docker/gate/run-gate.sh <workdir> <porta> <projeto> m6` sai com 2 antes de gerar env ou chamar `docker compose up`, sem apagar a trava alheia; `gate-env.sh` recusa (2) quando o `gate.env` já existe. Prova: comando do relatório com a trava criada à mão num diretório temporário fora do repositório (ele não chega ao `docker`).
- **Mock da FNRH:** os mapeamentos que copiam valor do pedido (`request.pathSegments`, `request.query`) o escapam em JSON pelo helper do WireMock 3.13.2. Prova: `docker run` descartável da imagem fixada do `compose.gate.yaml` com os mapeamentos montados, um pedido com `"` e `\` no valor copiado e `jq -e .` na resposta (saída citada; contêiner removido com `--rm`).
- `bash -n` de todos os scripts de `docker/gate/` sem erro; `jq -e . docker/gate/fnrh-mock/mappings/*.json` sem erro; `bash docker/gate/lib-selftest.sh` sai 0.
- `docker/gate/README.md` descreve a recusa do workdir em uso, a `NON_JSON_ALLOWED`, a forma escapada na varredura e o `lib-selftest.sh` (tabela de arquivos).
