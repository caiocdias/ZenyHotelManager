# Zeny Hotel Manager — servidor

Servidor do PMS e das operações de **um único hotel** de até 30 UHs: monólito modular em Kotlin 2.4 / JDK 25, Spring Boot 4.1, Spring Modulith 2.1, PostgreSQL 18. Este repositório contém **só o servidor**; os clientes (desktop, mobile, PDV, tela de produção, agente de impressão) ficam em outros repositórios e geram seus SDKs do contrato `api/openapi.yaml` (gerado; nunca edite à mão).

Documentação, mensagens ao usuário e commits em pt-BR. Código, API e banco em inglês (D17); o glossário da SPEC §4 mapeia os termos.

## Comandos

Na raiz, sempre com `./gradlew` (o `gradle` do apt é antigo demais). Docker é obrigatório para `build`/`test` (Testcontainers sobe `postgres:18` e MinIO) e para o compose.

| Para | Comando |
|---|---|
| Build | `./gradlew build` (compila, testes com `ModularityTest` e ArchUnit, detekt, ktlint, `checkOpenApi`, `koverVerify`) |
| Teste de uma classe | `./gradlew test --tests 'com.zeny.hotel.<pacote>.<Classe>'` |
| Verificação rápida | `./gradlew lint test --tests 'com.zeny.hotel.ModularityTest'` (também em `.claude/verificacao.json`) |
| Gate do projeto | `./gradlew build` e `.github/scripts/check-api-breaking.sh` (verdes antes de integrar e de cada push) |
| Lint / formatação | `./gradlew lint` / `./gradlew ktlintFormat` |
| Contrato OpenAPI | `./gradlew checkOpenApi` confere; `./gradlew updateOpenApi` regrava `api/openapi.yaml` (versione junto com a mudança da API) |
| Cobertura | `./gradlew koverHtmlReport` (`build/reports/kover/html/`) |
| Subir a aplicação | `./gradlew bootRun --args='--spring.profiles.active=local'` (PostgreSQL, chaves e administrador inicial: `docs/platform/ambiente-e-build.md`) |
| Subir o ambiente | `docker compose -f docker/compose.yaml up -d --build` (`http://localhost`; precisa do `docker/.env`; `down -v` apaga os volumes) |
| Só a imagem | `docker build -f docker/Dockerfile -t zeny-hotel-manager .` |

Profiles: `local` e `prod`, sem padrão; informe sempre um. O `check-api-breaking.sh [ref]` compara com `origin/main` por padrão e falha em mudança `ERR` em `/api/v1`.

## Armadilhas

- O gate leva de 25 a 55 min nesta máquina. Não rode dois Gradle nem `docker build` ao mesmo tempo, e nunca `./gradlew --stop` (mata os daemons de outras sessões).
- Relógio e DNS do WSL desajustados dão falsos vermelhos no gate (`docs/platform/ambiente-e-build.md`).
- Banco de testes compartilhado: afirme só sobre os próprios dados, datas a partir de `HotelApi.currentBusinessDate()`, devolva relógio e configuração no `finally`; job novo é adiado nos testes (`docs/platform/testes.md`).
- Migração com versão abaixo da maior existente, ou editada depois de aplicada, derruba o boot; view e tabela append-only novas precisam de `REVOKE` na mesma migração (ADR 0005).
- Valor novo de enum gravado no banco quebra o rollback da `api` (`valueOf`); migração só aditiva.
- O outbox só grava evento que tem ouvinte; mudar a forma de um evento com publicações guardadas quebra o reenvio (ADR 0007).
- Travas sempre na ordem que o doc do módulo dá (deadlock `40P01` já se repetiu); depois da trava, releia do banco, não do contexto JPA; no Hibernate 7, travar entidade já carregada é `find` + `refresh(PESSIMISTIC_WRITE)`.
- Autoinvocação (`this.`) pula o proxy de `@Transactional` e `@Audited`. `REQUIRES_NEW` não vê o que a transação de fora não confirmou, e capturar exceção de bean `REQUIRED` dá `UnexpectedRollbackException`.
- Referência inexistente no corpo é `400 …_UNKNOWN_…`; regra violada é `422`. Corrida otimista sem `If-Match` cai como `412`.
- Nenhum dado de hóspede nem texto livre em trilha, log, evento, view `report_*` ou notificação.
- Mapa de propriedade por variável de ambiente perde `_` e caixa da chave: use colchetes, arquivo ou `SPRING_APPLICATION_JSON`.
- Chamada a provedor externo (Serpro, PSP, FCM) nunca dentro de transação nem em `afterCommit`.

## Onde está cada coisa (leia quando…)

- `docs/SPEC.md` diz **o quê**: requisitos `RF-<MÓDULO>-NN`, regras `RN-NN`, domínio (§8), fases (§9), questões `Q-NN` (§10).
- `docs/ARCHITECTURE.md` diz **como**: decisões D1–D20 (§2), módulos (§3), API (§7), segurança (§8), offline (§9), persistência (§11), integrações e pagamentos (§12), jobs (§13). As dependências reais entre módulos são as do `allowedDependencies` de cada `*Module.kt` (a §3.1 diverge em algumas arestas).
- Antes de criar módulo ou dependência → `docs/platform/estrutura-de-modulos.md`.
- Controller, erro, paginação, concorrência, idempotência → `docs/platform/api.md`.
- Migração, schema, privilégios, views → `docs/platform/persistencia.md`.
- Evento, listener, job → `docs/platform/eventos-e-jobs.md`; SSE → `docs/platform/tempo-real.md`; offline → `docs/platform/offline.md`.
- Teste de integração → `docs/platform/testes.md`; ambiente, chaves, dependências → `docs/platform/ambiente-e-build.md`; Docker, métricas, alertas, CI → `docs/platform/docker-e-observabilidade.md`.
- Mexeu em `src/main/kotlin/com/zeny/hotel/<módulo>/` → `docs/modules/<módulo>.md` (kernel: `docs/modules/shared.md`; permissões: `iam.md`; trilha: `audit.md`).
- Antes de mudar fronteira de módulo, contrato público, banco ou dependência → `docs/adr/` (decisões posteriores à §2; decisão nova vira ADR novo, ADR superado ganha um com `Substitui: NNNN`).
- Implantação, backup e inauguração → `docs/operacao/`; provedores de pagamento → `docs/payments/`; API da FNRH → `docs/fnrh/`.
- Mudou comportamento descrito num doc → atualize o doc no mesmo commit.

## Roadmaps

- `docs/roadmaps/README.md` tem o mapa dos marcos M0–M10, as regras e a tabela que liga as referências antigas dos handoffs aos docs atuais; um `roadmap-mN-*.md` por marco.
- Execute uma etapa com `/dev:etapa docs/roadmaps/roadmap-mN-<slug>.md` (ADR 0002). O protocolo antigo escrito nos roadmaps (orquestrador, souls, capturas) não vale mais; valem cabeçalho, índice, etapas e handoffs.
- Um marco só começa com o gate do anterior `#concluida`, salvo as exceções do `docs/roadmaps/README.md`.
- Valide um roadmap editado com o `check_roadmap.py` do plugin `dev` (`python3 -I <plugin>/scripts/check_roadmap.py <arquivo>`).

## Decisões do usuário

Pontos que cabem ao usuário (hipóteses, trade-offs, versões e ferramentas, "Revisão humana" de etapa) viram entrevista com `AskUserQuestion`, até 4 perguntas por chamada, a opção recomendada em primeiro com o rótulo "(Recomendado)". Registre a decisão no handoff da etapa, nas hipóteses do roadmap ou num ADR. Subagentes não entrevistam: devolvem os pontos a quem os chamou.

## Git

- Fora de roadmap: trabalhe direto na `main`, sem branch de feature salvo pedido; commit e push só quando o usuário pedir.
- Roadmap: branch `roadmap/<slug>`; no fim, com o gate verde, merge local na `main` (decisão do usuário, 2026-11-06). Push e deploy são sempre do usuário; push direto na `main` não é bloqueado pela CI, então rode o gate antes.
