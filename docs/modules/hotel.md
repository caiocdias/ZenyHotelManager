# hotel

Hotel único (singleton), políticas, taxas, parâmetros operacionais, fuso e **data operacional** (RN-01). Código em `src/main/kotlin/com/zeny/hotel/hotel`; API pública `HotelApi` e evento `BusinessDateAdvanced` na raiz do pacote. Requisitos em `docs/SPEC.md` RF-CFG-01 a 05, RN-01, RN-11 e RNF-14.

## Regras e invariantes

- **Um hotel só.** Cada tabela do schema `hotel` tem no máximo uma linha (`hotel_singleton_uk`, `src/main/resources/db/migration/hotel/V2026_10_14_2230__create_hotel.sql:34`); as outras partes usam o id do hotel como chave. Não há criação de hotel pela API.
- **O hotel nasce no boot**, pelo `HotelInitializer` (`src/main/kotlin/com/zeny/hotel/hotel/application/HotelApiService.kt:88`), sem dados cadastrais (`profile()` nulo), com o fuso `America/Sao_Paulo`, as políticas, taxas e parâmetros padrão e a data operacional = hoje no fuso do hotel. Auditado com ator sistema (`hotel.hotel.initialize`).
- **A data operacional não é configurável.** Só avança, exatamente um dia, por `HotelApi.advanceBusinessDate(expectedCurrent)`, que só o fechamento do dia (`endofday`) chama. Não há endpoint que a mude, e o trigger `hotel.business_day_advances_one_day` (`V2026_10_14_2230__create_hotel.sql:144`) recusa no banco qualquer mudança que não seja +1 dia. Para abrir o hotel numa data certa, o caminho é recriar o banco nesse dia (`docs/operacao/implantacao.md`, seção "Depois do ensaio geral").
- **Data esperada errada não tem efeito**: `409 BUSINESS_DATE_MISMATCH`, nada gravado nem publicado. O avanço publica `BusinessDateAdvanced` pelo outbox na mesma transação; os listeners (rotinas de checklist, governança) precisam ser idempotentes.
- **Ler × travar a data.** `currentBusinessDate()` é leitura simples. Quem carimba um lançamento (o `billing`) usa `lockBusinessDate()`, a trava `FOR SHARE` de RF-FEC-05; o protocolo e as exigências de transação estão em `docs/ARCHITECTURE.md` §11 e no KDoc de `src/main/kotlin/com/zeny/hotel/hotel/HotelApi.kt:46`.
- **Validação dupla.** As regras de políticas, taxas e parâmetros (horário em minuto inteiro, janela de arrumação até 3 h e dentro do intervalo check-out → check-in, ISS de 0 a 5%, early/late com horário e preço juntos) estão no domínio e repetidas em `CHECK` no banco (`V2026_10_14_2230__create_hotel.sql:65` em diante); a contiguidade das faixas etárias fica só no domínio. Uma regra nova que caiba numa linha entra nos dois lugares.
- **Edição por parte.** Dados, políticas, taxas e parâmetros são recursos separados (`/api/v1/hotel`, `/policies`, `/tax-settings`, `/operational-settings`), cada um com o próprio `ETag`; o `If-Match` de uma parte não serve para outra.
- **Permissões.** `hotel.settings.read` (modelos Gerente, Recepcionista e Financeiro) e `hotel.settings.manage`, que **não está em nenhum modelo de papel**: só o Administrador edita (`src/main/kotlin/com/zeny/hotel/hotel/HotelPermissions.kt:41`). `GET /api/v1/hotel/business-date` não exige permissão.
- **Taxa de serviço em cascata.** `TaxSettings.serviceChargeRate` é a padrão do hotel. Ponto de venda e código de lançamento guardam a própria taxa, anulável, e caem na do hotel quando não têm. Não copie a taxa do hotel para o registro dono: ela mudaria lá sem refletir aqui.

## Logotipo

- O logotipo é um anexo do `files`, finalidade `hotel.logo` (PNG, JPEG ou WebP até 2 MB, sem reencode; `src/main/kotlin/com/zeny/hotel/hotel/HotelFilePurposes.kt:16`). Upload exige `hotel.settings.manage`; download, `hotel.settings.read`.
- Ao salvar os dados, só um `logoFileId` **novo** é conferido (`FilesApi.find` + finalidade) e vinculado ao id do hotel; inválido é `422 LOGO_FILE_INVALID` (`src/main/kotlin/com/zeny/hotel/hotel/application/HotelSettingsService.kt:138`). Manter o atual não reconfere.
- Logotipo enviado e não salvo no hotel fica órfão e o expurgo do `files` o apaga em 24 h.
- O `printing` lê o logotipo por `FilesApi.readContent` com o id de `HotelApi.profile()`; o WebP é aceito no upload, mas o PDF sai sem logotipo (o JDK não lê WebP), com `WARN` e sem erro.

## Armadilhas

- **Hotel ainda não criado.** As leituras da `HotelApi` (fuso, data, políticas) lançam `IllegalStateException` se a linha não existe (`src/main/kotlin/com/zeny/hotel/hotel/application/HotelStore.kt:48`). Um job agendado que lê o hotel pode rodar antes do `HotelInitializer` (ou num teste sem ele). O padrão adotado: checar `hotel.profile() == null` antes e não fazer nada (`src/main/kotlin/com/zeny/hotel/payments/application/ReconciliationRuns.kt:210`), ou, numa leitura de métrica, tratar a `IllegalStateException` como "sem dado" só quando `profile()` é nulo (`src/main/kotlin/com/zeny/hotel/endofday/infrastructure/EndOfDayMetrics.kt:117`). Limitação aceita: `profile()` também é nulo com o hotel criado e ainda não configurado; um predicado próprio ("hotel existe") mudaria a API do `hotel`.
- **`profile()` nulo não é erro.** Quem monta documento ou texto com os dados cadastrais trata o hotel não configurado (o layout do `printing` usa só "Hotel" e nenhum logotipo).
- **Nunca leia a data pela entidade dentro da transação que vai travar**: a entidade já carregada traz a data anterior ao avanço. É por isso que `lockBusinessDate()` usa consulta escalar nativa.
- **Datas nos testes.** O banco de teste é compartilhado e o `BusinessDateTest` avança a data de verdade. Todo teste parte de `HotelApi.currentBusinessDate()`, nunca de `LocalDate.now()` nem de data fixa.
- **Outbox em teste.** O Event Publication Registry só grava a publicação quando existe um listener. Para conferir `BusinessDateAdvanced` pelo outbox, o teste registra um listener próprio (`BusinessDateListenerConfiguration`, `src/test/kotlin/com/zeny/hotel/hotel/BusinessDateTest.kt:41`). Com mais de um listener do evento em produção (rotinas de checklist, governança), filtre a publicação pelo listener do teste.

## Integrações

- Dependências: `shared` e `files` (só a `FilesApi`, para o logotipo).
- Quem usa a `HotelApi`: praticamente todos os módulos (fuso, data, políticas). `advanceBusinessDate` tem um único chamador, a etapa de avanço da data do `endofday`.
- Quem escuta `BusinessDateAdvanced`: a geração de rotinas do `checklists` (`ChecklistRoutineListener`) e o `housekeeping` (`src/main/kotlin/com/zeny/hotel/housekeeping/application/HousekeepingTaskListeners.kt`). Jobs que dependem da virada do dia estão em `docs/ARCHITECTURE.md` §13.
