# printing

Impressão: cadastro de agentes e impressoras, fila de jobs entregue ao agente da LAN (SSE ou long-poll), credencial de serviço do agente e renderização de documentos (PDF e ESC/POS) a partir de templates dos módulos donos. Código em `src/main/kotlin/com/zeny/hotel/printing`; migrações em `src/main/resources/db/migration/printing/`; templates em `src/main/resources/templates/`.

A referência completa de fila, protocolo do agente, reenvio, validade, renderização, limpeza de texto, layout e ESC/POS está em `docs/ARCHITECTURE.md` §14 ("Impressão"); token do agente em §8.1; cifragem do conteúdo em §8.3; o SSE do agente em §10; convenção das rotas de documento em §7 ("Documentos impressos"); job de manutenção em §13. Este doc traz só o que falta lá. O agente fica em repositório próprio e segue o contrato da §14.

## Fronteira

- Camada Plataforma; depende só de `shared`, `hotel` e `files` (`src/main/kotlin/com/zeny/hotel/printing/PrintingModule.kt:14`; teste exato em `src/test/kotlin/com/zeny/hotel/ModularityTest.kt:520`).
- **Nunca escuta eventos de módulos de negócio** (ArchUnit no `DocumentsStageEndToEndTest`) e não chama `notifications` nem `iam`. Um alerta de falha de impressão, se vier, sai do Prometheus/Alertmanager sobre `zeny_printing_jobs`, nunca por aresta `printing` → `notifications`.
- **Não conhece modelo de negócio:** o dono manda `DocumentRequest(templateCode, model)` e o `printing` não sabe o que é reserva ou conta.
- **`PrintingApi` não confere permissão** (`src/main/kotlin/com/zeny/hotel/printing/PrintingApi.kt:5-11`): quem chama confere a dele antes. A validação do conteúdo (tamanho, formato) e a cifragem são do `printing`.
- Donos atuais de documento: `frontdesk` (`frontdesk.registration-card`), `billing` (`billing.statement`), `reservations` (`reservations.confirmation`) e `reporting` (`reporting.day-report`, só `render` para arquivar o PDF do fechamento pelo `files`, `src/main/kotlin/com/zeny/hotel/reporting/application/DayReportsArchive.kt:93`).

## API pública

- `PrintingApi` (`src/main/kotlin/com/zeny/hotel/printing/PrintingApi.kt:11-38`), um único bean (a fachada `PrintingApiService`):
  - `enqueue(NewPrintJob)`: bytes prontos; até `zeny.printing.max-content-bytes` (5 MiB). `NewPrintJob` nunca põe o conteúdo em `toString`/`equals`/`hashCode`.
  - `render(DocumentRequest, DocumentFormat)`: só renderiza.
  - `print(DocumentRequest, printerId)`: formato pelo `PrinterKind` (`A4_PDF` → PDF, `THERMAL_ESCPOS` → ESC/POS), enfileira com o código do template como `documentType` e devolve o id do job.
- Tipos de documento na raiz (`src/main/kotlin/com/zeny/hotel/printing/PrintingDocuments.kt`): `DocumentTemplate`, `ModuleDocumentTemplates`, `DocumentRequest`, `DocumentFormat`, `RenderedDocument`, e os DTOs `PrintDocumentRequest {printerId}` e `PrintJobAccepted {printJobId}`, que os donos reaproveitam nas rotas.
- Erros em `PrintingErrorCodes` (`src/main/kotlin/com/zeny/hotel/printing/PrintingTypes.kt`): `UNKNOWN_PRINTER` (400), `PRINTER_INACTIVE`, `PRINT_CONTENT_TOO_LARGE`, `PRINT_CONTENT_EMPTY`, `PRINT_CONTENT_NOT_PDF` (422), `PRINT_JOB_NOT_ACKNOWLEDGEABLE` (409), `INVALID_FAILURE_CODE`, entre outros.

## Rotas e permissões

| Rota | Permissão |
|---|---|
| Cadastro de agentes (`/api/v1/print-agents`, criar, ler, `rotate-token`, `deactivate`) e escrita de impressoras (criar, `PUT`, `deactivate`) | `printing.agents.manage` (sem modelo: só o Administrador) |
| `GET /api/v1/printers`, `GET /api/v1/printers/{id}` | `printing.jobs.read` (Gerente, Recepcionista; `src/main/kotlin/com/zeny/hotel/printing/application/PrintAgentsService.kt:199,205`), para o cliente escolher a impressora |
| `GET /api/v1/print-jobs` (cursor, **sem o conteúdo**) | `printing.jobs.read` |
| `POST /api/v1/print-jobs` (manual, `@Idempotent`, base64 até 700 KiB, `zeny.printing.max-manual-content-bytes`) | `printing.jobs.manage` (só Gerente) |
| `/api/v1/print-agents/me/…` (identidade, `jobs/stream`, `jobs?wait=`, `jobs/{id}/content`, `jobs/{id}/ack`) | só o esquema `printAgentToken` |
| `…/<documento>/pdf` e `…/<documento>/print` dos donos | a permissão do dono |

- O `{id}` das rotas de administração aceita só `[0-9a-fA-F-]+`.
- Quem tem a permissão de um documento imprime em **qualquer impressora ativa** (decisão do usuário; não há impressora por setor).
- O limite manual fica abaixo do limite de corpo da idempotência com o base64; não o suba sem subir o outro.

## Agente e token

- Realm `PrintAgentRealm` (`src/main/kotlin/com/zeny/hotel/printing/infrastructure/PrintAgentRealm.kt:27-43`): `name = "print-agent"`, `pathPrefix = "/api/v1/print-agents/me/"`, esquema `printAgentToken`. Só consulta o banco se o token começa por `zpa_`, numa transação `REQUIRES_NEW`; falha de banco propaga como `500`, nunca `401`.
- Criação e rotação devolvem o token **uma vez**, com `Cache-Control: no-store` e **sem `@Idempotent`** (a resposta guardada teria o token em claro). Rotação invalida o anterior na hora; desativação apaga o hash.
- `token_generation` é o `credentialStamp`, conferido a cada chamada e a cada volta do stream: trocar o token derruba o stream aberto.
- O contato (`last_seen_at`) é gravado no máximo uma vez por minuto, fora do versionamento do cadastro e **sem trilha** (registro técnico).

## Como criar um documento novo

1. **Template.** No arquivo do serviço do documento, na `application` do módulo dono, declare um `object` que implementa `ModuleDocumentTemplates` (`module = "<módulo>"`) com `DocumentTemplate("<módulo>.<documento>", título, "templates/<módulo>/<nome>.xhtml", "templates/<módulo>/<nome>.txt")`, e publique-o num `@Bean` de uma `@Configuration(proxyBeanMethods = false)` no mesmo arquivo. Modelo pronto: `FrontdeskDocumentTemplates` em `src/main/kotlin/com/zeny/hotel/frontdesk/application/RegistrationCardService.kt:37` ou `ReportingDocumentTemplates` em `src/main/kotlin/com/zeny/hotel/reporting/application/DayReportsArchive.kt:24-44`.
2. O `DocumentTemplateCatalog` **recusa a partida** com código repetido, prefixo de outro módulo, código fora de `[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+`, caminho fora de `templates/<módulo>/` ou arquivo inexistente (`src/main/kotlin/com/zeny/hotel/printing/application/DocumentTemplateCatalog.kt:56-57,96`).
3. **`.xhtml`** (XHTML bem formado, `TemplateMode.XML`) com um fragmento `th:fragment="body"`; **`.txt`** (`TemplateMode.TEXT`; linha `---` vira régua; quebra automática em 48 colunas). Use só `document.*` e o utilitário `fmt` (`date`, `time`, `instant`, `money`, `percent`, `cnpj`; `src/main/kotlin/com/zeny/hotel/printing/domain/DocumentFormatter.kt`). **Sem `<style>`**: use as classes do layout (`table.lines`, `td.amount`, `.muted`, `.total`, `h1`, `h2`). O `.txt` não escapa nada à mão.
4. Proibidos (o `DocumentTemplatesSafetyTest` varre `templates/**`): `th:utext`, `[( … )]`, pré-processamento (`__${`, `__*{`, `__#{`, `__@{`, `__~{`, e `__` em atributo `th:*` ou em `[[…]]`) e `th:insert`/`th:replace`/`th:include` com `${`.
5. **Serviço.** Confira a permissão do dono antes de tudo. Monte o modelo só com `Map`/`List` e folhas `String`, `Number`, `Boolean`, `LocalDate`, `LocalTime`, `Instant`, `Money`, `Percent` ou `null`, até 32 níveis (`src/main/kotlin/com/zeny/hotel/printing/application/PrintingApiService.kt:236`); outro tipo, ciclo ou profundidade maior é `IllegalArgumentException` (erro de programação, `500`). Monte o texto final no serviço (rótulos, máscaras, "não informado"); o template só mostra. Nunca ponha número de documento inteiro nem dado da RN-19.
6. O `pdf` é leitura (`@Transactional(readOnly = true)`, sem trilha). O `print` é caso de uso `@Audited("<módulo>.<documento>.print")` + `@Transactional`, com retrato só de ids (nunca o texto do documento). Devolva o código do registro junto do PDF para o nome do arquivo.
7. **Rotas** no `web` do dono: `GET …/<documento>/pdf` (`200 application/pdf`, `format: binary`, `Content-Disposition: attachment; filename="<doc>-<código>.pdf"`, `Cache-Control: no-store`) e `POST …/<documento>/print` (`@Idempotent`, corpo `PrintDocumentRequest`, `202 PrintJobAccepted`). Modelo: `src/main/kotlin/com/zeny/hotel/frontdesk/web/RegistrationCardController.kt`. O erro sai em `application/problem+json` mesmo com `Accept: application/pdf`.
8. Acrescente a aresta `<dono>` → `printing` no `allowedDependencies` do dono, no `ModularityTest` e na tabela da `docs/ARCHITECTURE.md` §3.1; regenere `api/openapi.yaml`.

## Armadilhas

- O logotipo é lido pelo `HotelLogoReader` numa transação **própria** `REQUIRES_NEW` + `readOnly` (`src/main/kotlin/com/zeny/hotel/printing/application/PrintingApiService.kt:253-270`): se ler na transação do dono, uma falha de leitura a deixa *rollback-only*. Custo aceito: uma segunda conexão do pool durante a leitura, sem cache. Qualquer falha gera o documento sem logotipo, com `WARN`.
- `FilesApi.readContent` serve só anexo **comum**; quem precisar ler anexo sensível pelo servidor acrescenta a leitura com trilha.
- Sem fonte embutida: PDF em WinAnsi e ESC/POS em IBM850; fora deles sai `?` (nome em escrita não latina).
- O log do openhtmltopdf passa pelo `RedactedXRLogger` (`src/main/kotlin/com/zeny/hotel/printing/infrastructure/HtmlPdfRenderer.kt:33`; o `XRLog` é estático, vale para o processo inteiro): a URI `data:` do logotipo vazava em `WARN`. Não troque o logger.
- O resolvedor de URI do PDF só aceita `data:`; não acrescente `http:`/`file:` (SSRF e leitura de arquivo local).
- A regra "sem `<style>` em template de dono" é só convenção: a varredura não a impõe.
- `PrintingProperties` valida limites e a partida falha se violados (`src/main/kotlin/com/zeny/hotel/printing/infrastructure/PrintingProperties.kt:35-44`; `max-manual-content-bytes` não passa de `max-content-bytes`). Ao contrário do `fnrh`, que não valida.
- O job `printing-jobs-maintenance` roda a cada minuto também nos testes; quem precisa da fila parada usa a constante `PRINTING_MAINTENANCE_DEFERRED` do `testsupport` (`zeny.printing.maintenance-initial-delay=PT24H`).

## Limites conhecidos e pendências

- O registro de conexões (um stream por agente, limite de long-polls, despejo, encerramento na parada) é **por instância**; a entrega e a reivindicação valem com várias instâncias.
- `claimPending` e `unackedSent` ainda carregam o conteúdo; com PDFs reais, separar o conteúdo numa tabela lida só pela entrega e pelo expurgo.
- A rotação de chave do anel ainda não re-cifra o `print_job.content` (dura até cerca de 48 h, `docs/ARCHITECTURE.md` §8.3).
- Contrapressão por ack não existe (um stream por agente, um job por vez).
- O aviso da licença LGPL-2.1+ do openhtmltopdf (`gradle/libs.versions.toml:11`) deve constar da documentação de implantação (decisão do usuário); ainda não consta em `docs/operacao/`.
