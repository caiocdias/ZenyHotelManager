# guests

Hóspedes e empresas: perfil, documentos com índice cego, dados sensíveis da FNRH, restrição, mesclagem de duplicados, consentimentos, anexos, direitos do titular (LGPD) e expurgo por prazo. Código em `src/main/kotlin/com/zeny/hotel/guests`, migrações em `src/main/resources/db/migration/guests`. Requisitos: RF-HOS-01 a 08, RN-19, RN-20 e RN-24 (`docs/SPEC.md`).

## Fronteiras

- Camada Cadastros; depende só de `shared` e de `files` (só a `FilesApi` e os tipos de finalidade): `src/main/kotlin/com/zeny/hotel/guests/GuestsModule.kt:18`. Não conhece reservas, contas, FNRH nem `iam`.
- Tudo o que precisa de outro módulo entra por **porta implementada pelo outro**, nunca por dependência: `GuestActiveStayCheck` e `GuestPersonalDataContributor` (`src/main/kotlin/com/zeny/hotel/guests/GuestsPrivacy.kt:61`, `:78`), `GuestStayHistory` e `GuestFnrhPurgeHold` (`src/main/kotlin/com/zeny/hotel/guests/GuestsRetention.kt:10`, `:32`). Hoje `reservations` implementa as três primeiras (`src/main/kotlin/com/zeny/hotel/reservations/application/BookingService.kt:261`, `:276`, `:302`) e `fnrh` a última (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhGuestPurgeHold.kt:23`).
- O `guests` **nunca escreve noutro schema**. Mesclar publica `GuestsMerged` (`src/main/kotlin/com/zeny/hotel/guests/GuestsEvents.kt:21`, só ids e instante) e cada módulo que guarda id de hóspede reponta as próprias referências num `@ApplicationModuleListener` idempotente (hoje só `reservations`, `GuestsMergedListener` em `src/main/kotlin/com/zeny/hotel/reservations/application/BookingService.kt:220`). O `fnrh` não escuta: resolve o sobrevivente na hora por `GuestsApi.identification(id).id`. Módulo novo que gravar `guest_id` precisa de um dos dois caminhos (ARCHITECTURE §3.1).
- JPA para os agregados `Guest` (com `GuestDocument` e `GuestConsent`) e `Company`; buscas por `JdbcClient` em `infrastructure/JdbcGuestsDirectory.kt`, que **só devolvem ids**.

## Perfil

- **Endereço completo só para quem reside no Brasil** (`residenceCountry = BR`, `Address` com IBGE); o estrangeiro informa só o país (decisão do usuário, 2026-10-16). `400 ADDRESS_REQUIRES_BRAZIL_RESIDENCE`.
- **Documentos e data de nascimento são opcionais no cadastro** (reserva por telefone). A exigência para a FNRH e para o menor fica no check-in (`frontdesk`), não aqui.
- Menor (RN-24): menos de 18 anos completos por `Period` (`domain/Guest.kt:284`); nascido em 29/2 completa em 1º/3; sem data de nascimento devolve `null`, não `false`.
- `dietaryRestrictions` é **dado de saúde**: cifrado, e só aceito com o consentimento **ativo** `DIETARY_RESTRICTIONS` (`422 DIETARY_RESTRICTIONS_REQUIRE_CONSENT`). No `POST`, os `consents` do corpo são gravados antes dos dados. Revogar o consentimento apaga a restrição (sem base legal, o dado sai).
- `genderDescription` (até 100, cifrada) só com gênero `OTHER` (agregado e `CHECK guest_gender_description_ck`). Volta no `GuestResponse`, nunca no `GuestSummary`; anda com o gênero na mesclagem, entra na exportação e sai na anonimização e no expurgo.
- Nada é apagado: sem `DELETE`, trigger `guests.refuse_delete`. `PUT /{id}` com `If-Match` troca só os dados do perfil (documentos e dados sensíveis têm rotas próprias).
- O texto livre do perfil aceita caracteres de controle e de formatação Unicode; quem renderiza (ficha, PDFs) precisa tratá-los.

## Busca

- Por nome: `search_name` (nome + nome social, sem acento, minúsculo) gravado pela aplicação (`GuestsRules.searchKey`, `domain/GuestsRules.kt:92`); cada palavra vira `LIKE '%…%'` escapado, servido pelo índice GIN de trigramas (`pg_trgm`, extensão criada pelo `shared`).
- **Nome e e-mail vão na query string**, e o cursor leva o `search_name`: nunca ligue log de acesso com query string no proxy nem na aplicação.
- Por documento: `POST /api/v1/guests/search-by-document` com o número **no corpo** (nunca na URL), pelo índice cego, até 50 perfis (`application/GuestService.kt:378`).
- Toda busca, os candidatos a duplicado e `GuestsApi.findByDocument`/`findIdsByName` só devolvem perfis **ativos**; o mesclado e o anonimizado só se leem pelo id. `findIdsByName` corta em `MAX_NAME_MATCHES` = 1000 (`src/main/kotlin/com/zeny/hotel/guests/GuestsApi.kt:99`).

## Documentos e índice cego

- Tipos da FNRH (`CPF`, `RG`, `CNH`, `PASSPORT`, `RNM`, `FOREIGN_ID`), **um por tipo e país emissor** no perfil (`guest_document_kind_uk`). CPF/RG/CNH/RNM sempre `BR`; passaporte exige o país; identidade estrangeira nunca `BR`.
- O caso de uso cifra o número (`FieldCipher`); a entidade guarda o texto cifrado opaco e **nunca decifra**. Ao lado: índice cego de `IdDocuments.indexInput` (tipo, país e número unidos por `:`, `domain/IdDocuments.kt:83`) com o id da chave, e o **sufixo em claro** (4 últimos; 2 abaixo de 8 caracteres, `domain/IdDocuments.kt:68`).
- Consequência buscada: listagem, detalhe e busca mostram `***` + sufixo **sem decifrar nada**. Só três caminhos decifram: o `reveal` (um documento, `guests.documents.reveal`, `Cache-Control: no-store`, trilha `guests.guest-document.reveal` sem o número), `GuestsApi.fnrhData` e a exportação do titular.
- Rotação de chave: a busca procura o hash com cada chave do anel; o `GuestDocumentRekeyJob` (ShedLock `guests-documents-rekey`, `zeny.guests.document-rekey.interval`, padrão 1 h) re-cifra e reindexa os da chave anterior, com a métrica `zeny.guests.documents.rekey.pending` (ARCHITECTURE §8.3). No meio da rotação, dois documentos iguais indexados com chaves diferentes só viram candidatos a duplicado depois do job.

## Dados sensíveis da FNRH (RN-19)

- Raça/cor e deficiência vão **juntas num texto de tamanho fixo** (96, `domain/SensitiveGuestData.kt:47`) cifrado numa coluna (`sensitive_data`), para o tamanho do texto cifrado não revelar a resposta. `PUT /{id}/sensitive-data` define o valor sem `If-Match`; os dois nulos apagam.
- **Nunca voltam** pela API (só `hasSensitiveData`), pela trilha (só `changedFields`) nem pelo log (`toString` mascarado). Só `GuestsApi.fnrhData` os decifra, exclusiva do `fnrh`, e **sem entrada na trilha** (quem audita é o envio da FNRH; decisão do usuário).
- Exceção à RN-19: a exportação do titular os entrega decifrados ao próprio titular, por ação sensível aprovada e auditada.
- `sensitive_data_recorded_at` é gravado quando o dado é definido; serve ao expurgo por prazo (abaixo).

## Restrição e mesclagem

- Restringir e liberar exigem `guests.restrictions.manage`; mesclar, `guests.profiles.merge` (só Gerente no modelo). **O corpo da resposta depende de `guests.profiles.read`**: com ela, o perfil inteiro; sem ela, `GuestWriteSummaryResponse {id, restricted}`, com a versão no `ETag` (decisão do usuário, 2026-11-15; contrato `oneOf` pela ARCHITECTURE §7, "Resposta que varia com a permissão"). A decisão fica no caso de uso (`Guest.writeResult`, `application/GuestsSupport.kt:150`): sem a permissão, nada é decifrado.
- **Mesclar** (`POST /{survivorId}/merge`, `If-Match` do sobrevivente): trava os dois perfis em ordem do texto do UUID (`infrastructure/GuestsPersistence.kt:54`, a mesma ordem da anonimização e do expurgo). Regras em `Guest.absorb` (`domain/Guest.kt:546`): vale o que o sobrevivente tem; os vazios recebem os do absorvido; os campos de `takeFromMerged` vêm do absorvido **só se ele os tiver** (a mesclagem nunca troca valor por vazio). VIP e restrição: se qualquer um tiver (a mesclagem nunca apaga um alerta).
- Documentos iguais ficam uma vez no sobrevivente e a cópia **fica no absorvido**; os de tipo e país que o sobrevivente não tem **mudam de `guest_id` por `JdbcClient`**, depois do `flush` e com os perfis recarregados (a coleção JPA com `orphanRemoval` apagaria a linha). Mesmo tipo e país com outro número: `409 GUEST_MERGE_DOCUMENT_CONFLICT`, sem efeito.
- Consentimentos do absorvido passam todos ao sobrevivente (mesma técnica); o ativo do absorvido numa finalidade em que o sobrevivente já tem um fica **substituído** (`superseded_at`/`superseded_by`), o que não é revogação do titular. A restrição alimentar só fica se o sobrevivente terminar com o consentimento ativo. Anexos **não** se movem: ficam no absorvido e a exportação e a anonimização os alcançam pela cadeia.
- O absorvido fica `MERGED` com `mergedInto`, legível por `GET /{id}`, e toda escrita nele é `409 GUEST_ALREADY_MERGED`, conferido **antes da versão** (um `ETag` velho não vira `412`). O sobrevivente pode ser absorvido depois (cadeia A → B → C).

## Consentimentos (RF-HOS-02, RN-20)

- Um ativo por perfil e finalidade (índice único parcial; as escritas travam o perfil). Nunca apagados: a revogação marca `revoked_*` e um consentimento novo é outra linha.
- **Revogar nunca é recusado** (LGPD art. 8º §5º; decisão do usuário): vale em perfil anonimizado e mesclado. Pedido pelo id de um mesclado procura o consentimento também na cadeia de sobreviventes (`survivorChain`, `infrastructure/JdbcGuestsDirectory.kt:142`, lida sem trava; os perfis da cadeia são travados juntos; se uma mesclagem no meio estendeu a cadeia, `409 CONFLICT`). Dar consentimento num mesclado ou anonimizado é `409`.

## Anexos (RF-HOS-08)

- Finalidades **sensíveis** `guests.id-document-photo`, `guests.minor-authorization-photo` (JPEG/PNG reencodados) e `guests.document-pdf`, cifradas e servidas só pelo servidor; o `files` audita emissão de URL e download. Só escopo `ALL` (o `OWN` do `files` seria "quem enviou", sem sentido aqui). Sem a porta `FileAccessPolicy`: a regra de acesso é só a permissão da finalidade.
- Vincular confere pela `FilesApi.find` (`422 GUEST_ATTACHMENT_INVALID` para finalidade fora de `guests.*`, de outro registro ou apagado). Retirar **apaga** o arquivo e vale até num mesclado (apagar dado pessoal nunca é recusado).

## Direitos do titular (RF-HOS-07)

- Exportar e anonimizar são **ações sensíveis** (`guests.data.export`, `guests.data.anonymize`, só Gerente no modelo): sem a permissão, `403 APPROVAL_REQUIRED` e a repetição com `X-Approval-Token` (ARCHITECTURE §6.3). O pedido vale para o **titular inteiro**: o perfil mais os absorvidos (`absorbedChain`, `WITH RECURSIVE`, `infrastructure/JdbcGuestsDirectory.kt:127`); pedido num mesclado, `409 GUEST_ALREADY_MERGED` (faça no sobrevivente).
- **Contribuidores** (`GuestPersonalDataContributor`): todo módulo que guarda dado ligado a hóspede publica um bean com `section` (`<módulo>[.<assunto>]`; repetido ou fora do formato impede o boot) e `personalData(guestIds)`, chamado na transação da exportação, sem conferir permissão e sem gravar. Hoje: `guests` e `reservations`. O `billing` não liga lançamento a hóspede (o dono da conta é opaco).
- **Exportação**: o pacote vai na resposta (`no-store`), **sem `@Idempotent`** (a resposta guardada teria os dados pessoais) e sem arquivo. Leva os documentos inteiros e os dados sensíveis decifrados (LGPD art. 18). A trilha registra só ids, seções e anexos.
- **Anonimização** (`Guest.anonymize`, `domain/Guest.kt:463`): recusada com `409 GUEST_HAS_ACTIVE_STAY` se algum `GuestActiveStayCheck` disser que há estadia ativa. Fica: id, situação, consentimentos (prova da RN-20), nacionalidade, país de residência, UF e município IBGE, VIP e datas. Sai todo o resto, inclusive as linhas de documento (cifrado, sufixo e índice) e os anexos; o nome vira `Guest.ANONYMIZED_NAME` (`domain/Guest.kt:812`). O banco repete a regra em `CHECK guest_anonymized_ck`. O anonimizado recusa escrita com `409 GUEST_ANONYMIZED`, salvo revogar consentimento e retirar anexo.
- Correção a pedido do titular: `?dataSubjectRequest=true` nas rotas de edição grava `origin: DATA_SUBJECT_REQUEST` na trilha.
- A anonimização automática por prazo (RN-20) ainda não existe no código.

## Expurgo dos dados sensíveis por prazo

Desenho, prazo, retenções e decisões D-E16-n em ARCHITECTURE §13 (`guests-sensitive-data-purge`); procedimento de ligar em `docs/operacao/implantacao.md`. O que um agente erra:

- O `guests` não conhece o fuso do hotel: o prazo é calculado em **instantes** (último check-out por `GuestStayHistory`, ou `sensitive_data_recorded_at`, ou `created_at` nos perfis anteriores à coluna).
- Modo `OFF | SIMULATE | PURGE` (`zeny.guests.sensitive-data-purge.mode`): o profile `local` roda `PURGE`; o `prod` lê `ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE` com padrão `SIMULATE`. Expurgo é irreversível: em produção só se liga `PURGE` depois de revisar a simulação.
- O expurgo trava o perfil (`FOR UPDATE`, mesma ordem da anonimização) enquanto consulta as portas. Um `PUT /{id}/sensitive-data` concorrente termina recusado (`409`/`412`) ou com o valor novo preservado, nunca com perda silenciosa (`src/test/kotlin/com/zeny/hotel/guests/GuestSensitiveDataPurgeAttackTest.kt:203`).
- Depois do expurgo, a validação local da FNRH acusa `REQUIRED` para raça e descrição de gênero do hóspede que volta; não há erro de decifragem.

## Empresas (RF-HOS-06)

- **CNPJ único sempre**, inclusive contra uma desativada (`company_cnpj_uk`, `409 CNPJ_ALREADY_IN_USE`; reative a antiga). Limite de crédito nulo = sem crédito. Sem view `report_*` de empresas (decisão do usuário).

## API pública (`GuestsApi`)

- Sem checar permissão. **Toda leitura relê o perfil do banco** (`GuestsStore.freshGuest` com `refresh`, `infrastructure/GuestsPersistence.kt:42`), para quem trava e relê ver mesclagem ou anonimização confirmada no meio. Nunca a chame numa transação que alterou o perfil.
- Num mesclado, `restrictionAlert`, `isMinorOn`, `preferences`, `identification` e `fnrhData` seguem a cadeia até o sobrevivente; `guest(id)` devolve o próprio absorvido com `status` `MERGED` e `mergedInto`.
- `identification` devolve documentos mascarados (nada decifrado) e o endereço do perfil corrente; consumida pelo `frontdesk` (regra mínima do check-in, ficha) e pelo `fnrh`. `company(id)` serve ao `billing` (pagador da conta).

## Trilha e view

- Retratos **sem dado pessoal em claro** (ARCHITECTURE §8.3): do perfil, só `status`, `mergedInto`, `vip`, `restricted`, `companyId`, `hasSensitiveData` e documentos com id, tipo e país; nas edições, `changedFields` com os nomes. A anonimização não deixa nada do titular na trilha.
- `guests.report_guests`: uma linha por perfil, sem nome, contato, documento, rua, nascimento, gênero, texto livre, empresa nem dado sensível. Só `SELECT` para o papel da aplicação.

## Lacunas conhecidas com a FNRH

- Hóspede `OTHER` sem `genderDescription`, ou com raça/gênero não coletados, falha a validação local da FNRH com `REQUIRED`; o mapeamento não falseia o dado.
- Menor brasileiro só com RG não é aceito pela FNRH (a API aceita CPF ou passaporte): o hotel precisa colher o CPF. Sem alternativa técnica.

## Testes

- `GuestsTestSupport` gera CPF e CNPJ válidos. O anel de testes tem duas chaves (`TestEncryptionKeys`, ativa e anterior), como depois de uma rotação.
- `@IntegrationTest` adia o job de rotação (`GUESTS_REKEY_DEFERRED`, `src/test/kotlin/com/zeny/hotel/testsupport/IntegrationTest.kt:79`); os testes chamam `rekeyStale()` direto.
- `GuestSensitiveDataPurgeTest` zera o dado sensível de todos os perfis do banco de teste no `@BeforeEach`: não dependa de dado sensível deixado por outro teste.
