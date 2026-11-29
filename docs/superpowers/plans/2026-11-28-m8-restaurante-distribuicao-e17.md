# M8 E17 — Cadeia de dependências pronta para produção — Plano de implementação

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** fechar, antes da operação real de 03/12, os advisories de dependência herdados do M5/M7 (`opentelemetry-api` 1.62.0, `commons-lang3` 3.16.0 no buildscript, `logback-core` 1.3.16 no `ktlint`) e ligar o `osv-scanner` no CI e a verificação de checksums do Gradle.

**Architecture:** só build e CI. As versões corrigidas entram como restrição (piso) com condição de saída comentada, no padrão da restrição do freemarker (`build.gradle.kts`, bloco `buildscript`, e catálogo): o BOM do OpenTelemetry como plataforma, para a família `io.opentelemetry` subir alinhada; restrições no `classpath` do buildscript e na configuração `ktlint`. O scanner roda num workflow próprio, com exceções com prazo em `osv-scanner.toml`. A verificação de checksums (`gradle/verification-metadata.xml`, sha256) é gerada por último, sobre o grafo final.

**Tech Stack:** Gradle 9.8 (dependency locking estrito, dependency verification), Spring Boot 4.1.2, Micrometer Tracing com a ponte OpenTelemetry, GitHub Actions, osv-scanner 2.7.1.

**Spec:** `docs/roadmaps/roadmap-m8-restaurante-distribuicao.md`, seção "E17 — Cadeia de dependências pronta para produção" (cópia em `etapa.md` do workspace); decisões M5 E13 (c), E13 (d) e E14 (a) em `docs/roadmaps/roadmap-m5-recepcao-fnrh.md` (linhas ~156–163); H8 b em `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`; nota do brain `ZenyHotelManager - Ambiente, banco, chaves e build` (seções "Travamento de dependências" e "Spring Boot 4.1.2 e restrições de versão").

Riscos: parsing de entrada externa não confiável (os cabeçalhos `traceparent` e `tracestate` de toda requisição são lidos pelo propagador W3C do OpenTelemetry, alvo do GHSA-ccrj-gw8r-854m).

## Global Constraints

- Versões só em `gradle/libs.versions.toml`; nunca versão literal no `build.gradle.kts`.
- Toda mudança no catálogo ou em plugin regrava os lockfiles no mesmo commit: `./gradlew dependencies --write-locks` (gradle.lockfile, buildscript-gradle.lockfile, settings-gradle.lockfile).
- Restrição de versão é piso: cada uma leva `because(...)` e um comentário no catálogo com a condição de saída ("sai quando X trouxer ≥ Y").
- Fora de escopo: subir versões sem relação com um risco apontado (nada de subir o Boot, plugins ou outras libs "de carona").
- Preferir a versão do BOM quando houver; aqui o Boot 4.1.2 traz `opentelemetry-api` 1.62.0, então vale a restrição.
- Scanner: `osv-scanner scan source -L gradle.lockfile -L buildscript-gradle.lockfile` (o `-r .` não vê nada dentro do worktree; o `settings-gradle.lockfile` não tem extrator). Meta: 0 Critical, 0 High, e as 5 GHSAs da base ausentes.
- Comandos com tempo-limite (`timeout`), sem laço de espera. `./gradlew build` completo leva ~27 min e é do orquestrador, não das fatias.
- Commits em pt-BR com o trailer `Soul: desenvolvedor`.

## Review Focus

1. `traceparent` válido numa requisição: o traceId de entrada continua chegando ao MDC/span depois da subida (ponte do Micrometer quebrada por desalinhamento de versão entre `opentelemetry-api` e `opentelemetry-sdk*`). Teste na Task 1.
2. `tracestate` hostil próximo do limite de cabeçalho do Tomcat (8 KiB): extração termina rápido e não derruba a requisição. Teste na Task 1.
3. Família `io.opentelemetry` desalinhada no lockfile (api numa versão, sdk/context/common noutra). Conferência por `grep` na Task 1.
4. `ktlintCheck`/`ktlintFormat` quebrando com o logback 1.5 (exige slf4j 2.0.x compatível) — ferramenta de lint que para de rodar em silêncio. Verificação na Task 2.
5. Artefato resolvido só no `docker build` ou na CI sem checksum no `verification-metadata.xml` (build da imagem quebra). Verificação na Task 3.

## Revisão de arquitetura

Dispensada. Conferido: a etapa não cria nem contraria ADR (o repositório não tem pasta de ADR) nem decisão da ARCHITECTURE (§16 "Tracing: OpenTelemetry opcional" continua igual: nenhum exportador é ligado); não toca contrato público (`api/openapi.yaml` não muda); não tem migração; não muda fronteira de módulo; não traz peça nova de runtime (a subida é de versão de biblioteca já presente; scanner e verificação de checksums são do build e da CI, não da aplicação). A `revisor-seguranca` confere a dispensa contra o diff na revisão final.

---

### Task 1: `opentelemetry-api` ≥ 1.67.0 alinhado, com a ponte do Micrometer testada

**Objetivo:** tirar o GHSA-ccrj-gw8r-854m do `productionRuntimeClasspath` subindo a família `io.opentelemetry` inteira, alinhada, e provar que a propagação W3C continua funcionando.

**Critérios de aceite:**
- `grep -E '^io\.opentelemetry:' gradle.lockfile` mostra todos os artefatos da família (`opentelemetry-api`, `-common`, `-context`, `-extension-trace-propagators`, `-sdk`, `-sdk-common`, `-sdk-logs`, `-sdk-metrics`, `-sdk-trace`) na mesma versão ≥ 1.67.0, inclusive em `productionRuntimeClasspath`. (`io.opentelemetry.semconv` tem versionamento próprio e fica como está.)
- `osv-scanner scan source -L gradle.lockfile -L buildscript-gradle.lockfile` não lista GHSA-ccrj-gw8r-854m.
- Teste novo verde: `./gradlew test --tests '*TracingPropagation*'`, cobrindo (a) uma requisição com `traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01` faz o traceId `4bf92f3577b34da6a3ce929d0e0e4736` chegar ao contexto de tracing da requisição (span corrente ou MDC `traceId`), e (b) a mesma requisição com um `tracestate` hostil de ~8 KiB (muitos membros, inclusive malformados) responde sem 5xx e a extração pelo `Propagator` termina em < 1 s (`assertTimeoutPreemptively`), mantendo o traceId do `traceparent`.
- `./gradlew dependencies --write-locks` não muda nada depois do commit; `./gradlew lint` verde.

**Áreas tocadas:** `gradle/libs.versions.toml` (versão `opentelemetry` e biblioteca `opentelemetry-bom = io.opentelemetry:opentelemetry-bom`, com comentário da condição de saída: "sai quando o Spring Boot trouxer o opentelemetry ≥ 1.67.0"), `build.gradle.kts` (`implementation(platform(libs.opentelemetry.bom))` junto do BOM do Boot, com comentário), lockfiles, teste novo em `src/test/kotlin/com/zeny/hotel/shared/` (pacote da infraestrutura de observabilidade/logging já existente; nome `TracingPropagationTest` ou `TracingPropagationIntegrationTest`, conforme precise de contexto Spring). Para o contexto de tracing nos testes, use `@AutoConfigureTracing` (do `spring-boot-micrometer-tracing-test`), porque o Boot desliga o tracing nos testes por padrão.

**Versão:** a menor corrigida, `1.67.0`, salvo se o scanner apontar algo nela (então a patch mais nova da mesma minor que limpe o scanner). Confirme que o artefato existe no Maven Central antes de fixar.

**Tamanho:** ~35 min; 3 arquivos de produção (catálogo, `build.gradle.kts`, `gradle.lockfile`) + 1 de teste.

**Depende de:** nenhuma.

**Interfaces:** produz a entrada `opentelemetry` / `opentelemetry-bom` no catálogo (a Task 3 só a consome por estar no grafo).

### Task 2: dependências de build corrigidas e `osv-scanner` no CI

**Objetivo:** tirar `commons-lang3` 3.16.0 do classpath dos plugins e `logback-core` 1.3.16 da configuração `ktlint`, e ligar o `osv-scanner` num workflow próprio, com exceções só com prazo.

**Critérios de aceite:**
- `grep commons-lang3 buildscript-gradle.lockfile` → versão ≥ 3.18.0; `grep -E '^ch\.qos\.logback:' gradle.lockfile | grep '=ktlint'` → `logback-core` e `logback-classic` ≥ 1.5.34 (as duas juntas; o `slf4j-api` da configuração `ktlint` sobe junto só se o logback novo exigir).
- Restrições declaradas no padrão do freemarker: `commons-lang3` em `buildscript { dependencies { constraints { classpath(...) } } }`; logback como restrição na configuração `ktlint` (por exemplo, `dependencies { constraints { add("ktlint", libs.logback.core) { because(...) } } }`), cada uma com `because(...)` e condição de saída no catálogo ("sai quando o plugin X trouxer ≥ Y"; identifique no `./gradlew buildEnvironment` qual plugin arrasta o `commons-lang3`).
- `./gradlew ktlintCheck` verde **e** prova de que o ktlint ainda analisa: num arquivo temporário fora do commit com uma violação conhecida, `ktlintCheck` falha; depois do teste, o arquivo é apagado (registre o comando e a saída no relatório).
- `osv-scanner scan source -L gradle.lockfile -L buildscript-gradle.lockfile` → nenhuma vulnerabilidade (as 5 GHSAs da base fora, junto com a da Task 1).
- Novo `.github/workflows/dependency-scan.yml`: gatilhos `push` na `main`, `pull_request`, `schedule` semanal (segunda, cron fixo) e `workflow_dispatch`; `permissions: contents: read`; actions fixadas por SHA como no `ci.yml`; baixa o binário `osv-scanner` 2.7.1 do release oficial e confere o sha256 antes de executar (sha256 fixado no workflow, obtido do `osv-scanner_SHA256SUMS` do release); roda `osv-scanner scan source --config osv-scanner.toml -L gradle.lockfile -L buildscript-gradle.lockfile` e falha com qualquer vulnerabilidade não listada.
- Novo `osv-scanner.toml` na raiz, sem entradas ativas, com comentário de uso: exceção só como `[[IgnoredVulns]]` com `id`, `reason` (risco aceito por quem e por quê) e `ignoreUntil` (prazo); comando local `osv-scanner scan source --config osv-scanner.toml -L ...` dá o mesmo resultado do CI.
- Cabeçalho do `ci.yml` cita o novo workflow; `.github/dependabot.yml` sem mudança (actions do workflow novo entram no grupo mensal existente).
- `./gradlew dependencies --write-locks` não muda nada depois do commit; `./gradlew lint` verde.

**Áreas tocadas:** `gradle/libs.versions.toml`, `build.gradle.kts`, `gradle.lockfile`, `buildscript-gradle.lockfile`, `.github/workflows/dependency-scan.yml`, `.github/workflows/ci.yml` (só comentário), `osv-scanner.toml`.

**Se o ktlint 1.8.0 não funcionar com o logback ≥ 1.5.34:** não force. Reverta só a restrição do logback, mantenha o resto, e devolva DONE_WITH_CONCERNS com a evidência (erro do `ktlintCheck`) para o orquestrador decidir (risco aceito com prazo em `osv-scanner.toml` ou subida do `ktlint-cli`).

**Tamanho:** ~45 min; 7 arquivos de produção/configuração.

**Depende de:** nenhuma (roda depois da Task 1 só pela ordem em série; ambas regravam os lockfiles).

**Interfaces:** produz `osv-scanner.toml` e o workflow `dependency-scan.yml`, citados pela Task 3 na documentação de manutenção.

### Task 3: verificação de checksums do Gradle (sha256)

**Objetivo:** ligar a verificação de dependências do Gradle sobre o grafo final, para que a troca de um artefato com a mesma versão falhe o build local, o da CI e o da imagem.

**Critérios de aceite:**
- `gradle/verification-metadata.xml` gerado com `./gradlew --write-verification-metadata sha256 help` (resolve todas as configurações resolvíveis, inclusive buildscript e plugins), com `<verify-metadata>true</verify-metadata>` e `<verify-signatures>false</verify-signatures>`; só sha256, sem PGP.
- `trusted-artifacts` só para `-sources.jar` e `-javadoc.jar` (uso de IDE), nada mais.
- Prova de que verifica: trocando um sha256 de um artefato do `gradle.lockfile` no arquivo, `./gradlew compileKotlin --offline` (ou equivalente) falha com `Dependency verification failed`; o arquivo é restaurado depois (registre o comando e a saída no relatório).
- `./gradlew compileTestKotlin lint` verde e `timeout 1200 docker build -f docker/Dockerfile -t zeny-hotel-manager:e17 .` verde (o contexto da imagem já inclui `gradle/`).
- Convenção documentada onde ela já vive: o comentário do `dependencyLocking` no `build.gradle.kts` e o passo "Lockfiles em dia com o catálogo" do `ci.yml` passam a dizer que toda mudança de dependência ou plugin roda, no mesmo commit, `./gradlew dependencies --write-locks` **e** `./gradlew --write-verification-metadata sha256 help`, revisando o diff do `verification-metadata.xml` (entrada nova = artefato novo). O passo da CI não muda de comportamento.

**Áreas tocadas:** `gradle/verification-metadata.xml` (novo, gerado), `build.gradle.kts` (só comentário), `.github/workflows/ci.yml` (só comentário).

**Tamanho:** ~30 min; 3 arquivos (1 gerado).

**Depende de:** Task 1 e Task 2 (precisa do grafo final de dependências).

**Interfaces:** consome o catálogo e os lockfiles finais das Tasks 1 e 2.
