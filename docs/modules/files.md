# files

Anexos no armazenamento S3 (MinIO no compose): finalidades declaradas por módulo, upload repetível, reencode de imagem, URL de download assinada, cifragem dos sensíveis, ciclo de vida e expurgo de órfãos. Código em `src/main/kotlin/com/zeny/hotel/files`; API pública `FilesApi` e tipos de finalidade (`FilePurposes.kt`) na raiz. Visão geral em `docs/ARCHITECTURE.md` §14 (Arquivos) e §8.3; variáveis de ambiente no `README.md`.

## Registrar uma finalidade (convenção)

- O módulo dono declara, na raiz do próprio pacote, `object <Módulo>FilePurposes : ModuleFilePurposes` com `module = "<módulo>"` e cada `FilePurpose(FilePurposeCode("<módulo>.<nome-kebab>"), descrição, maxSizeBytes, acceptedTypes, sensitive, uploadPermission, downloadPermission, reencode?, serverOnly?)`. Exemplos: `src/main/kotlin/com/zeny/hotel/hotel/HotelFilePurposes.kt`, `src/main/kotlin/com/zeny/hotel/checklists/ChecklistsFilePurposes.kt`.
- Publica como bean numa `@Configuration` da `application` do módulo (`@Bean fun xFilePurposes(): ModuleFilePurposes = XFilePurposes`), como as permissões. Sem o bean, a finalidade não existe para o upload.
- O `FilePurposeCatalog` recusa o **boot** com: código fora do módulo, código repetido, `maxSizeBytes` acima de `zeny.files.max-upload-size` (20 MB), permissão que não está no catálogo de permissões, ou limite de multipart que barraria um anexo aceito.
- **Multipart**: `spring.servlet.multipart.max-file-size` segue `zeny.files.max-upload-size`, mas `max-request-size` é fixo (21 MB) em `src/main/resources/application.yaml:29`. Ao aumentar o `max-upload-size`, aumente o `max-request-size` à mão; o boot recusa se ele não superar.
- **Um código publicado não muda**: os anexos gravados o citam.
- Tipos aceitos (`FileType`): `PNG`, `JPEG`, `WEBP`, `PDF`, **detectados pela assinatura do conteúdo**. A extensão do nome, se houver, precisa ser a do tipo detectado (`400 FILE_EXTENSION_MISMATCH`).
- **Não existe política de acesso por finalidade** (porta `FileAccessPolicy`; decisão H11 do M3): a regra de acesso de um anexo é só a permissão da finalidade, com o escopo `OWN` = quem enviou. O vínculo com o registro dono é responsabilidade do módulo dono.
- Finalidades sensíveis de produção: as do `guests` (foto do documento, autorização de menor, PDF do documento) e `reporting.day-report` (PDFs do fechamento, `serverOnly`). Finalidades com reencode: as fotos do `guests`, `checklists.photo` e `maintenance.work-order-photo`.

## Regras e invariantes

- **Reencode** (`src/main/kotlin/com/zeny/hotel/files/domain/ImageReencoder.kt`): a imagem é decodificada e regravada no servidor, no mesmo tipo, **antes** do SHA-256, da cifragem e do bucket. Sai sem nenhum metadado (EXIF, GPS, XMP, comentários, miniatura, chunks de texto, `iCCP`) e sem o que vinha depois da imagem (arquivos poliglotas); a orientação EXIF é aplicada aos pixels; o lado maior é reduzido até o máximo (nunca ampliado). Acima de 50 MP lidos do cabeçalho, `400 FILE_IMAGE_TOO_LARGE`; ilegível (corrompido, JPEG CMYK), `400 FILE_IMAGE_UNREADABLE`.
- O reencode só lê PNG e JPEG (o JDK não lê WebP sem biblioteca): finalidade com reencode que aceite `WEBP` ou `PDF` recusa o boot (`src/main/kotlin/com/zeny/hotel/files/FilePurposes.kt:128`).
- A linha guarda o SHA-256 e o tamanho do **gravado** (o regravado, se houve reencode) e, à parte, o SHA-256 do **recebido** (`received_sha256`), que é o que a repetição por `clientFileId` compara.
- **Upload repetível** (H10): `clientFileId` é um UUIDv7 canônico gerado pelo cliente (o app offline envia a foto antes do comando que a cita) e vira o id do anexo. O caso de uso trava o id (`pg_advisory_xact_lock`) e procura o anexo, apagado ou não: mesmo usuário, mesma finalidade e mesmo `received_sha256` → `200` com o existente, sem gravar nada nem trilha; qualquer diferença, ou anexo já apagado → `409 CLIENT_FILE_ID_CONFLICT` (o cliente gera outro id).
- **Sem `clientFileId`, o upload não é idempotente**: o `IdempotencyFilter` recusa multipart, então `@Idempotent` não se aplica. Repetir cria outro anexo, que fica órfão e sai no expurgo.
- **Ordem da gravação**: metadados (`saveAndFlush`) e depois o objeto, na chave `<módulo>/<nome>/<id>`. Se a transação desfizer, o objeto é apagado (`afterCompletion`). O nome original é gravado **cifrado** e apagado na exclusão e no expurgo (pode citar o titular).
- **Download comum**: URL pré-assinada (SigV4) direto ao bucket, no `ZENY_STORAGE_PUBLIC_ENDPOINT`, sem trilha. **Download sensível**: o objeto é cifrado com o `ContentCipher` antes de ir ao bucket e só o servidor o serve, decifrando, em `/api/v1/files/{id}/content?token=…`. O token é um `DownloadGrant` (anexo, validade, usuário, sessão) selado pelo `TokenSealer`, sem estado. Emissão e cada download vão para a trilha, inclusive o vencido (`REJECTED`, `DOWNLOAD_URL_EXPIRED`); token adulterado ou de outro anexo é `403 DOWNLOAD_URL_INVALID` sem entrada.
- Validade da URL: `zeny.files.download-url-ttl`, padrão 5 min; o boot recusa fora de 1 s a 15 min. Na leitura do token, validade além de agora + TTL é recusada (token forjado com validade longa).

## Ciclo de vida pela `FilesApi`

- **Padrão do consumidor**: antes de guardar um `FileId` recebido do cliente, chame `find(id)` e confira `summary.purpose == XFilePurposes.Y` (e, se a regra pedir, `createdBy`); depois `attach(id, purpose, ownerEntityId)` **na transação do caso de uso**. O consumidor responde com o próprio código de erro (o `hotel` usa `422 LOGO_FILE_INVALID`, o `checklists` `422 CHECKLIST_PHOTO_INVALID`) e confere só o id **novo**: manter o atual não falha.
- `detach` volta o anexo a órfão desde agora (`detached_at`); o expurgo o apaga depois da retenção. `delete` marca `deleted_at` e remove o objeto **só depois do commit** de quem chama (`StoredObjectRemovals`); rollback não apaga nada. Uma falha do armazenamento depois do commit vai só para o log (o objeto fica no bucket sem linha viva).
- O anexo apagado some de `find`, dos metadados, da URL e de `attach`/`detach`/`delete` (`404 FILE_NOT_FOUND`), mas a **linha fica**: a trilha a referencia.
- `readContent(id, purpose, owner)` lê o conteúdo de um anexo **comum** vinculado ao dono, conferindo o SHA-256. Anexo **sensível** é `IllegalArgumentException` antes de ler o objeto (decisão D-E11-7 do usuário, 2026-11-12): quem precisar ler sensível pelo servidor acrescenta uma leitura com trilha própria. Único consumidor: o logotipo no `printing`.
- `store(purpose, owner, name, content)` grava conteúdo gerado pelo servidor (os PDFs do fechamento no `reporting`), já vinculado, cifrando se a finalidade for sensível, com trilha `files.file.store` e `createdBy` nulo fora de requisição. Recusa finalidade com reencode e conteúdo que não confere com a finalidade (`IllegalArgumentException`: erro de programação).
- **`FilePurpose.serverOnly`**: finalidade que só o servidor grava. O `POST /api/v1/files` responde `400 UNKNOWN_FILE_PURPOSE` para ela **antes da autorização**, inclusive para o Administrador (não revela que existe).

## Expurgo de órfãos

- `FileOrphanPurgeJob` (ShedLock `files-orphans-purge`, a cada `zeny.files.orphan-purge.interval`, 1 h) apaga anexos sem vínculo e não apagados há mais de `zeny.files.orphan-retention` (`PT24H`; o boot recusa menos de 1 h), contados de `COALESCE(detached_at, created_at)`. Lotes de 100, até 10 por execução, cada anexo na própria transação, com ator sistema e a linha travada de novo (um `attach` simultâneo preserva o anexo).
- Consequência: um logotipo ou foto enviado e não citado por nenhum registro em 24 h desaparece. O app offline que guarda o `FileId` e manda o comando muito depois recebe "foto ausente" (o `checklists` tolera com `photoMissing`).

## Armazenamento

- `src/main/kotlin/com/zeny/hotel/files/infrastructure/S3FileStorage.kt`, AWS SDK v2. Credenciais do **usuário de serviço**, nunca do root; o usuário só lê, grava, apaga e lista objetos do bucket (`docker/storage/init-storage.sh`, o mesmo no compose e nos testes). Bucket privado.
- O cliente S3 não conecta no boot, e a readiness não depende do armazenamento: armazenamento fora do ar aparece só nas operações com anexo.

## Armadilhas

- **Precisão de `created_at`**: vai na precisão do banco (microssegundos), não na do `Clock` da JVM; ao comparar com o instante da resposta, trunque.
- **Testes compartilham um contexto** com `FILES_TEST_URL_TTL` (2 min, `src/test/kotlin/com/zeny/hotel/files/FilesTestSupport.kt:45`) e o `MutableClock`. O vencimento da URL do servidor é testado avançando o relógio, o da URL do bucket com uma URL assinada no passado (`presignedAt`); nunca `Thread.sleep`. Quem avança o relógio o devolve num `finally`.
- O `@IntegrationTest` adia o expurgo de órfãos (`FILES_PURGE_DEFERRED`); os testes o chamam direto. Os testes de anexos ressincronizam o catálogo de permissões no `@BeforeEach` (`PermissionCatalogSynchronizer`), porque as permissões de exemplo só existem no contexto deles.
- Finalidades e permissões só de teste ficam fora do pacote do app, em `src/test/kotlin/filesexample/` (documento sensível, foto de 1 KB, foto reencodada). Não crie finalidade de teste dentro de um módulo de produção.
- Memória do reencode: o pico é o raster decodificado (uns 36 MB numa foto de 12 MP) mais a imagem final; imagem com o lado maior acima do dobro do máximo é decodificada já subamostrada. Finalidade nova com reencode e `maxSizeBytes` alto pesa no heap.
