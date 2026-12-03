# Convenções de API

Como escrever um endpoint do servidor e manter o contrato `api/openapi.yaml`. A infraestrutura é do `shared`: a API pública na raiz (`ApiV1Controller.kt`, `DomainErrors.kt`, `Pagination.kt`, `Concurrency.kt`, `Idempotency.kt`, `ExtensibleEnum.kt`, `NoCardNumber.kt`) e a implementação em `src/main/kotlin/com/zeny/hotel/shared/web/`. As regras de contrato (versão, recursos, `required`, erros, idempotência, concorrência, paginação, enums que crescem, `oneOf` por permissão, datas e valores, documentos impressos) estão em `docs/ARCHITECTURE.md` §7; este documento traz a receita e o que o §7 não diz.

## Controller

- Fica em `<módulo>/web/`, anotado com `@ApiV1Controller` (no lugar de `@RestController`) e `@RequestMapping("/<recurso>")`; o prefixo `/api/v1` é aplicado pelo `shared`. O `ApiSecurityTest` barra controller da aplicação fora de `/api/v1`.
- Cada operação tem `@Operation(operationId = "...")` **único** no contrato (o teste do contrato de produção barra repetidos) e o controller tem `@Tag` com o nome do módulo.
- O controller converte DTO em comando, chama `application` e traduz o resultado. Autorização, escopo e escolha do corpo de resposta são do caso de uso, nunca do controller.
- **DTOs** são `data class`:
  - `Instant` para instantes (saem em UTC com `Z`), `LocalDate` para datas de negócio, `LocalTime` para horário do dia;
  - `Money`/`Percent` para valores (string decimal), `Cpf`/`Cnpj`/`DocumentNumber` para esses textos;
  - nunca `OffsetDateTime`, `LocalDateTime`, `Double` ou número para dinheiro.
- **Validação de formato** com Bean Validation no alvo `@field:` (`@field:NotBlank`, `@field:Size`…) e `@Valid` no `@RequestBody`.
  - Lista de objetos validados é `List<@Valid T>`; nunca `@field:Valid` no `List` (obsoleto, o Hibernate Validator avisa `HV000271`). Funciona porque o compilador grava a anotação de uso de tipo (`-Xemit-jvm-type-annotations`, `build.gradle.kts:59`); o `ListCascadeValidationTest` prende as duas coisas.
  - Objeto aninhado que carrega campos validados também leva `@Valid` (sem ele a validação não desce).
- **Campo opcional** num request é anulável sem anotação ou tem valor padrão; o resto sai `required` no contrato (regra única em `src/main/kotlin/com/zeny/hotel/shared/web/RequiredRequestProperties.kt`, presa pelo `RequiredRequestPropertiesContractTest`). Num DTO **só de alteração ou substituição**, não dê valor padrão a um campo que, ausente, sobrescreveria o gravado: deixe-o obrigatório.
- **Corpos de pagamento e conta:** toda propriedade de texto (e coleção de texto) dos requests de `billing.web`, `payments.web` e dos tipos listados de `frontdesk.web` e `reservations.web` leva `@NoCardNumber` e `@Valid` em cascata. O `CardNumberGuardArchitectureTest` acusa o DTO novo que esquecer; um tipo novo de `frontdesk.web` com dado de cartão entra na lista constante do teste.
- **Documento gerado** (PDF, impressão): subrecurso `GET …/<documento>/pdf` e `POST …/<documento>/print` (`docs/ARCHITECTURE.md` §7, "Documentos impressos"); o modelo de resposta binária é o do `FilesController`.
- **Configuração singleton** (`PUT` de configuração, como a do hotel) também usa `ETag`/`If-Match`: `428` sem o cabeçalho, `412` com ETag velho.

## Erros

- Lance uma subclasse de `DomainException` (sem Spring; pode sair de `domain` ou `application`) com `ErrorCode` estável e mensagem em pt-BR para o usuário final: `throw ConflictException(ErrorCode("ROOM_NOT_READY"), "A UH 12 ainda não está pronta.")`. O `ApiExceptionHandler` converte em `application/problem+json`.
- Famílias (`src/main/kotlin/com/zeny/hotel/shared/DomainErrors.kt`): `InvalidInputException` 400 (aceita `violations`), `UnauthenticatedException` 401, `PermissionDeniedException` 403, `NotFoundException` 404, `ConflictException` 409, `PreconditionFailedException` 412, `BusinessRuleException` 422, `PreconditionRequiredException` 428, `BadGatewayException` 502 (o provedor externo recusou) e `ServiceUnavailableException` 503 (provedor fora ou instável; vale tentar de novo).
- `ErrorCode` é `UPPER_SNAKE_CASE` (regex em `DomainErrors.kt:19`). Declare os códigos do módulo na API pública dele (raiz). **Um código publicado não muda de nome nem de sentido.**
- A mensagem não leva dado pessoal nem o valor recebido. Num erro de campo, nunca devolva o valor; os códigos por campo são os de `FieldViolationCodes` (`REQUIRED`, `INVALID_FORMAT`, `INVALID_VALUE`, e o nome da restrição em `UPPER_SNAKE_CASE`: `NOT_BLANK`, `SIZE`, `MIN`…). Um módulo pode ter códigos de campo próprios quando nenhum serve (`FnrhFieldCodes`: `NOT_IN_DOMAIN`, `INCONSISTENT`).
- Referência inexistente no corpo: `400 …_UNKNOWN_…`; existente que viola regra: `422` (com a exceção da escala, `docs/ARCHITECTURE.md` §7, "Erros").
- Catálogo comum em `ErrorCodes` (`DomainErrors.kt:27`): `VALIDATION_FAILED`, `MALFORMED_REQUEST`, `CARD_NUMBER_NOT_ACCEPTED`, `INVALID_CURSOR`, `UNKNOWN_STREAM_TOPIC`, `UNAUTHENTICATED` (o cliente tenta o refresh), `ACCESS_DENIED`, `APPROVAL_REQUIRED` (com `action`, `permission`, `resourceRef` e `limit` no problema), `PASSWORD_CHANGE_REQUIRED`, `NOT_FOUND`, `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `CONFLICT`, `CONCURRENT_UPDATE`, `PRECONDITION_FAILED`, `PAYLOAD_TOO_LARGE`, `UNSUPPORTED_MEDIA_TYPE`, `BUSINESS_RULE_VIOLATED`, `PRECONDITION_REQUIRED`, os quatro `IDEMPOTENCY_KEY_*`, `REQUEST_REJECTED` (outro 4xx), `INTERNAL_ERROR` e `SERVICE_UNAVAILABLE`. Reuse antes de criar.
- Exceção inesperada vira `500 INTERNAL_ERROR` genérico, com a causa só no log. Mensagens de validação em pt-BR (`spring.web.locale=pt_BR` com resolvedor fixo).
- **Precedência:** erro de leitura do corpo (Jackson) vem antes de tudo e é `VALIDATION_FAILED`; entre as violações de Bean Validation, a do `@NoCardNumber` vence e dá `CARD_NUMBER_NOT_ACCEPTED` no problema.
- **Deadlock e `lock_timeout`:** um `40P01` ou `55P03` que escapa de um caso de uso vira `409 CONCURRENT_UPDATE` sem código local (`docs/ARCHITECTURE.md` §7, "Concorrência"). `40001` (serialização), `57014` (`statement_timeout`) e a `UnexpectedRollbackException` sem causa continuam `500`: se um caso de uso pode gerá-los, trate-os no módulo.

## Paginação

```kotlin
fun list(@Valid page: PageParams): CursorPage<XDto> {
    val after = page.decodedCursor()          // null na primeira página; chaves: uuid(i), instant(i), localDate(i), long(i), string(i)
    val rows = query(after, page.limit + 1)   // ordem total e estável, terminando pelo id (UUIDv7)
    return CursorPage.fromRows(rows, page.limit) { PageCursor.of(it.createdAt.toString(), it.id.toString()) }.map(::toDto)
}
```

- `?cursor=…&limit=…`, limite padrão 50 e máximo 200 (`src/main/kotlin/com/zeny/hotel/shared/Pagination.kt:44`). JSON `{"items": [...], "nextCursor": "..."}`, `nextCursor` nulo na última página.
- As chaves do cursor são entrada não confiável (opaco, não assinado). Leia-as só pelos métodos do `PageCursor`: ilegível, de tipo errado, texto com NUL (`Pagination.kt:99`) ou data/instante fora do `StorableRange` dá `400 INVALID_CURSOR`. Não valide de novo na consulta.
- A ordem precisa terminar pelo id: sem desempate, linhas com a mesma chave somem ou repetem entre páginas.
- Um valor gravado fora do `StorableRange` (ex.: data `+999999999-12-31` aceita antes da leitura estrita) gera um próximo cursor que o `PageCursor` recusa, e o resto da lista fica inalcançável. Por isso o corpo também recusa o fora da faixa; não afrouxe o cursor.

## Concorrência

```kotlin
// leitura
ResponseEntity.ok().eTag(ETags.of(entity.version)).body(dto)
// alteração
@RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?
val expected = ETags.expectedVersion(ifMatch)      // ausente: 428; fraca, `*` ou lista: 412
// no caso de uso:
requireCurrentVersion(expected, entity.version)    // diferente: 412
```

- O `If-Match` é declarado `required = false` de propósito: a ausência vira `428 PRECONDITION_REQUIRED` com código estável, e não o 400 genérico do Spring.
- Conflito de lock otimista do JPA no commit também vira `412`.

## Idempotência

Marque com `@Idempotent` (`src/main/kotlin/com/zeny/hotel/shared/Idempotency.kt:37`) o método do controller cujo efeito não pode acontecer em dobro (pagamento, lançamento, emissão fiscal, chamada externa, impressão). O contrato ganha o cabeçalho `Idempotency-Key` e as respostas 409/422 sozinho. O que o §7 não diz (`src/main/kotlin/com/zeny/hotel/shared/web/IdempotencyFilter.kt`):

- O filtro roda depois do Spring Security e antes do MVC. A chave tem 1 a 255 caracteres ASCII visíveis; o cliente gera um UUID por operação e **gera outra** para tentar de novo depois de uma resposta definitiva (inclusive erro).
- **Escopo:** o id estável do usuário do access token (`user:<id>`), sem o dispositivo: a mesma chave em dois aparelhos do mesmo usuário repete a resposta. Autenticação sem id de usuário (`@WithMockUser`) recebe `401` num endpoint marcado.
- **Mesma requisição** = método, caminho, query, `If-Match` e corpo, byte a byte. Repetição devolve a guardada com `Idempotent-Replayed: true`; outra requisição com a mesma chave, `422 IDEMPOTENCY_KEY_REUSED`; a mesma ainda em execução, `409 IDEMPOTENCY_KEY_IN_USE` (reserva atômica no banco).
- Guarda status, corpo e cabeçalhos (`Content-Type`, `Location`, `ETag`…) por 24h em `shared.idempotency_key`, corpo e cabeçalhos cifrados pelo `FieldCipher` (podem ter dado pessoal). Configuração em `zeny.idempotency` (`src/main/resources/application.yaml:217`); o `IdempotencyKeyPurgeJob` apaga as vencidas a cada hora, e chave vencida não é repetida mesmo antes do expurgo.
- Recusa de segurança dentro do handler e o `409 CONCURRENT_UPDATE` liberam a chave; outra exceção que escape do MVC guarda um `500` (o efeito pode ter acontecido). Chave presa em andamento (queda do processo) responde 409 até vencer, nunca reexecuta.
- **O handler marcado precisa ser síncrono e receber JSON:** o filtro lê o corpo antes do MVC, então formulário e multipart dão `415`, e corpo acima de `max-request-body-size` (1 MB) dá `413`.
- Não serve para comandos offline, que têm idempotência própria por `commandId` (`docs/ARCHITECTURE.md` §9). O exemplo de teste é `POST /api/v1/examples/{id}/payments` do `ExampleItemsController` (`src/test/kotlin/apiexample/`, fora do pacote base e do contrato).

## Entrada estrita

A regra está em `docs/ARCHITECTURE.md` §7 ("Datas e valores") e mora em dois lugares que precisam mudar juntos: o mapeador JSON (`src/main/kotlin/com/zeny/hotel/shared/infrastructure/json/StrictDateTimeJson.kt`, o mesmo da API e dos payloads offline) e os conversores de query e caminho (`src/main/kotlin/com/zeny/hotel/shared/web/StrictParameterFormats.kt`). Armadilhas:

- "Sem valor" é campo ausente ou `null`. `""` em data, instante, UUID, inteiro ou booleano é `400 INVALID_FORMAT`, não `null`. Um cliente que manda `""` para limpar um campo recebe 400.
- Num query param opcional, `?param=` vazio segue "ausente"; num obrigatório, `400 REQUIRED`.
- `String` não está na leitura estrita: um número num campo de texto é aceito pela coerção do Jackson (`12` vira `"12"`), e o inteiro em texto (`"7"`) num campo inteiro também.
- Primitivo Kotlin ausente ou `null` dá `REQUIRED`. O reconhecimento depende do texto "Missing required creator property" do Jackson (`src/main/kotlin/com/zeny/hotel/shared/web/FieldViolations.kt:34`), preso pelo `RequiredRequestPropertiesApiTest`: ao atualizar o Jackson, rode esse teste.
- Não use `@DateTimeFormat`: os conversores do `shared` valem para todo `@RequestParam` e `@PathVariable` de `LocalDate` e `Instant`.
- DTO compartilhado entre criação e alteração mantém o valor padrão, e num `PUT` o campo omitido é sobrescrito por ele (casos conhecidos: `CashPointRequest.blindClose`, `RoomTypeRequest`/`RoomRequest.featureIds`, `displayOrder`, `PackageRequest.includedInRate`, `GuestProfileRequest.vip`, `ChecklistRoutineRequest.weekdays`). Num recurso novo, separe o DTO de alteração.

## Contrato OpenAPI

- `api/openapi.yaml` (OpenAPI 3.0, chaves ordenadas) é gerado do código pelo teste `OpenApiContractExport` (tag `openapi-contract`, fora do `test`), que sobe o contexto de produção num PostgreSQL do Testcontainers. `./gradlew checkOpenApi` (no `build`) falha com "api/openapi.yaml está desatualizado"; `./gradlew updateOpenApi` regrava. Versione o arquivo na mesma mudança da API e nunca o edite à mão.
- O `OpenApiConfiguration` (`src/main/kotlin/com/zeny/hotel/shared/web/OpenApiConfiguration.kt`) acrescenta sozinho: a resposta `default` com o schema `Problem` em toda operação; `Money`, `Percent`, `Cpf`, `Cnpj` e `DocumentNumber` como `string` com `pattern`; o cabeçalho `Idempotency-Key` e as respostas dele nos `@Idempotent`; o `X-Approval-Token` onde o controller o recebe; o esquema de segurança de cada realm de serviço.
- **Todo `pattern` precisa ser válido em ECMA-262** (sem `(?s)`, quantificador possessivo ou outro recurso que só o Java aceita): os SDKs dos clientes são gerados do contrato, e uma regex inválida em ECMAScript quebra os geradores. O `Cpf` aceita só dígitos ou a forma pontuada (`OpenApiConfiguration.kt:398`).
- **Enum de resposta que cresce:** marque o campo com `@field:ExtensibleEnum` além do `@field:Schema` com a descrição; o `extensibleEnumCustomizer` (`OpenApiConfiguration.kt:96`) troca o `enum` por `x-extensible-enum` com as constantes na ordem. Diga na descrição que o cliente trata valor desconhecido sem falhar. Numa `List<E>`, a marca vale para os itens. O `ExtensibleEnumContractTest` confere a lista exata. Decida na criação: trocar um `enum` já publicado exige decisão registrada.
- **Resposta que varia com a permissão** (`oneOf`, regra no §7): no springdoc, `@ApiResponse(content = [Content(mediaType = APPLICATION_JSON_VALUE, schema = Schema(oneOf = [Completo::class, Reduzido::class]))])` e retorno `ResponseEntity<Any>`; o caso de uso decide por `Authorization.grantOrNull`. Modelo: `src/main/kotlin/com/zeny/hotel/guests/web/GuestsController.kt:151` e `Guest.writeResult` em `src/main/kotlin/com/zeny/hotel/guests/application/GuestsSupport.kt:150`. Com o gerador dos clientes (ogen), essas operações saem como `JsonElement`.
- **Breaking change:** `.github/scripts/check-api-breaking.sh [ref]` (oasdiff do `api/openapi.yaml` do merge-base com a árvore de trabalho) falha em `ERR` sob `/api/v1`. Rode antes de cada push. Avisos (`warning`, como o do `oneOf`) não bloqueiam. Mudanças comuns que são `ERR`: valor novo num `enum` de resposta sem `x-extensible-enum`, campo de request que passa a `required`, tirar `required` ou `nullable` de schema alcançado por resposta, trocar o media type de sucesso.

## Realms de serviço

- Cliente máquina-a-máquina (agente de impressão, webhook de provedor) autentica por token opaco próprio num prefixo exclusivo sob `/api/v1/`, por um `ServiceCredentialRealm` implementado pelo módulo dono (`src/main/kotlin/com/zeny/hotel/shared/ServiceCredentials.kt:12`). Realms atuais: `/api/v1/print-agents/me/` (`printing`) e `/api/v1/payments/webhooks/` (`payments`, webhook Pix e do terminal).
- Todo handler sob o prefixo pertence ao realm e nenhuma rota de usuário ou pública cai nele (`ApiSecurityTest`). Um endpoint novo num realm existente só entra no conjunto do teste; um prefixo novo é decisão de segurança (`docs/ARCHITECTURE.md` §8.1).
- `authenticate` nunca lança por token inválido nem o loga; falha de infraestrutura propaga como `500`, para o cliente não tomar indisponibilidade por credencial recusada.
