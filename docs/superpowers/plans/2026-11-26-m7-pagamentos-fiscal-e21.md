# E21 do M7 — Guarda de PAN nos DTOs e no log: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** recusar com `400 CARD_NUMBER_NOT_ACCEPTED` qualquer propriedade de texto de DTO de request de `billing.web` e `payments.web` e do tipo de pagamento do `frontdesk.web` (`CheckInPreAuthorizationRequest`) com sequência que pareça número de cartão, e mascarar essa sequência no log, no texto e no ECS, inclusive na exceção, com um teste de arquitetura que acusa DTO novo sem a guarda.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E21", H15, "Restrições e invariantes" (PCI-DSS: "DTOs e logs rejeitam/mascaram qualquer campo parecido com PAN"). SPEC RNF-10. ARCHITECTURE §7 (erros RFC 9457, entrada estrita), §8 (PCI), §16 (logs). A revisão de arquitetura do plano da E03 (rodadas 0 e 1, achados I1 a I5 e m5, no ledger `.superpowers/sdd/2026-11-26-m7-pagamentos-fiscal-e03/progress.md` e na D1 de `docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e03.md`), de onde esta etapa saiu. Brain: `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Docker, observabilidade e CI` (ECS no `prod`), `ZenyHotelManager - Arquitetura e estrutura de módulos` (API pública na raiz do pacote), `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (regras de cartão do manual). Código-modelo: `shared` (raiz: `ExtensibleEnum`; `shared/web/ApiExceptionHandler.kt` `validationProblem` e `FieldViolations`; `shared/infrastructure/scheduling/ShedLockLogFilterInstaller.kt` e o teste `shared/ShedLockLogFilterStructuredOutputTest.kt`); `src/main/resources/application.yaml` (`logging.structured.format.console: ecs` no `prod`); os testes do pacote `architecture`.

**Architecture:** tudo no `shared` (detecção e anotação na raiz, tratamento do erro em `shared/web`, máscara em `shared/infrastructure/logging`); os DTOs de `billing.web` e `payments.web` e o `CheckInPreAuthorizationRequest` do `frontdesk.web` só ganham a anotação. Nenhuma aresta nova.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (log estruturado), Jakarta Validation, Logback, ArchUnit.

**Riscos:**
- **dado pessoal ou segredo:** PAN e CVV nunca gravados nem logados em claro (RNF-10) (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** todo texto livre dos DTOs de request de pagamento, de conta e do check-in com caução, e o corpo do webhook (Tasks 1 e 2).

## Global Constraints

- Detecção (`CardNumbers`, raiz do `shared`): candidato = sequência de dígitos delimitada por não dígito, contígua ou em grupos separados por um espaço ou um hífen. **Recusa nos DTOs:** é PAN se a sequência inteira, ou um prefixo dela formado por grupos inteiros, tem de 13 a 19 dígitos e passa no Luhn (pega o PAN seguido de CVV ou validade); sequência contígua acima de 19 dígitos não é janelada (um `endToEndId` ou um `txid` passam). **Máscara no log:** a mesma regra mais janelas de 13 a 19 dígitos dentro de sequências com grupos e dentro de sequências contíguas de 13 a 19 dígitos; sequência contígua acima de 19 dígitos não é janelada (o `endToEndId` sai legível no log); a máscara deixa só os 4 últimos. Custos aceitos — **na recusa:** o PAN seguido de CVV ou validade sem separador (um só grupo de 16 a 23 dígitos) só é recusado quando a sequência inteira de até 19 passa no Luhn (cerca de 1 em 10), porque janelar prefixos contíguos daria falso positivo em CNPJ; **no log:** a janela em contíguas de 13 a 19 pega o PAN seguido de CVV em até 19 dígitos (o controle que compensa a recusa) e pode esconder dígitos de um CNPJ sem máscara; o PAN seguido da validade sem separador (20 a 23 dígitos contíguos) sai em claro, como o `endToEndId` sai legível.
- Erro: entre as violações de validação (corpo e parâmetros, nos dois caminhos do Spring), `400` com `code = CARD_NUMBER_NOT_ACCEPTED` no nível do problema sempre que houver uma violação da guarda, vencendo as demais; no campo, o mesmo código; o valor nunca vai ao problema. O erro de leitura do corpo (Jackson: `Money` inválido, enum desconhecido, data estrita, obrigatório ausente, desserializador estrito) vem antes e segue `VALIDATION_FAILED`: nada é gravado.
- Coerência com o M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$` — a guarda não afrouxa essas regras (só antecipa o código quando o valor é um PAN).
- Campo desconhecido no corpo segue ignorado pelo Jackson, como hoje (não é gravado nem logado).
- Logs: sem `logback-spring.xml` (perderia o ECS do Boot); instalação programática ou por propriedade do Boot.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN em campo livre e com sufixo:** "4111 1111 1111 1111 123" no motivo de um estorno → `400`; o mesmo no check-in com caução. Task 2.
2. **Falsos positivos:** um `endToEndId`, um código de reserva que falha no Luhn, um CNPJ com máscara e um telefone formatado passam. Task 1.
3. **Precedência do erro:** um corpo com o PAN num campo e outra violação noutro → o problema sai com `CARD_NUMBER_NOT_ACCEPTED`. Task 1.
4. **Log no `prod`:** o PAN numa mensagem formatada, num membro do MDC e na mensagem e na pilha de uma exceção sai mascarado no ECS, com o customizador registrado como a aplicação o registra. Task 1.
5. **DTO novo sem a guarda:** o teste de arquitetura falha. Task 2.

## Decisões do plano

- **D1 — detecção e anotação:** `CardNumbers.looksLikeCardNumber(text: String): Boolean` (regra da recusa), `CardNumbers.mask(text: String): String` (regra do log) e `@NoCardNumber` com o validador (aceita `String?` e coleções de `String`), todos na raiz do `shared`, ao lado de `ExtensibleEnum`. Custo aceito: cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são cartão (CNPJ sem máscara, telefone com DDI) é recusada num texto livre. Uma só mensagem para todos os campos: "O valor parece um número de cartão, que o servidor não aceita; se não for, separe os dígitos de outro modo."
- **D2 — erro:** o código `CARD_NUMBER_NOT_ACCEPTED` no `ErrorCodes` (`shared/DomainErrors.kt`); a regra vive em `validationProblem` do `ApiExceptionHandler`, o ponto comum ao `MethodArgumentNotValidException` e ao `HandlerMethodValidationException` (o `PixWebhookController` valida pelo segundo); o `FieldViolations` mapeia a violação da guarda para o código `CARD_NUMBER_NOT_ACCEPTED` no campo (e não `NO_CARD_NUMBER`), sem o valor rejeitado. *Alternativa descartada:* `VALIDATION_FAILED` no problema e o código só no campo, que segue a convenção da §7 sem precedência; descartada porque o M3 já dava um código específico no problema para o PAN (`PAYMENT_INVALID`) e o roadmap pede `code` estável (ruling no ledger).
- **D3 — log:** no ECS, um customizador dos membros JSON do log estruturado do Boot que passa **todo membro de texto do JSON** (mensagem, MDC — o ator de `ActorLogging` —, `error.message`, `error.stack_trace`) por `CardNumbers.mask`, registrado na seção padrão do `application.yaml` (vale para qualquer formato estruturado, não só o `prod`); no texto, conversores de mensagem e de exceção instalados programaticamente (molde do `ShedLockLogFilterInstaller`). O desenvolvedor confere os pontos de extensão do Boot 4.1 e relata se algum não existir; *alternativa descartada:* `TurboFilter` (só aceita ou recusa, não reescreve).
- **D4 — cobertura:** a anotação em toda propriedade `String` (e coleção de `String`) dos tipos alcançáveis pelos `@RequestBody` dos controllers dos pacotes de uma lista explícita, constantes do `CardNumberGuardArchitectureTest` (que também falha quando um tipo de request do `frontdesk.web` fora da lista tem campo de cartão: `nsu`, `authorizationCode`, `cardBrand`, `cardLast4`): os pacotes `billing.web` e `payments.web` inteiros e, no `frontdesk.web`, só os tipos de pagamento listados (hoje o `CheckInPreAuthorizationRequest` da caução no check-in, alcançável pelo `CheckInRequest` e pelo `WalkInRequest`, com NSU, autorização, bandeira e 4 últimos); o texto livre da recepção (recados, pedidos especiais, motivo da viagem) fica fora até a decisão do usuário (m6). O M8 acrescenta `pos.web`. Nas credenciais do provedor (`clientId`, `clientSecret`) e no corpo do webhook Pix a guarda fica (fronteira de confiança), com a mesma mensagem de todos os campos (uma só, D1); custo aceito: um `txid` alheio que passe no Luhn derruba o aviso do webhook, e o polling cobre (RNF-02). Testes existentes que mudam de propósito (sem trailer, do M3), **caso a caso**: no `PaymentsApiTest` (~654-665), os valores que passam no Luhn (~655, 658, 659, 660) passam a esperar `CARD_NUMBER_NOT_ACCEPTED`, e os que falham (~656 `4111111111111`, ~657 `A4111111111111B`) seguem `PAYMENT_INVALID`; no `CardPreAuthorizationsApiTest` (~142-163), ~159, ~160 e ~163 passam a `CARD_NUMBER_NOT_ACCEPTED` e ~161 (`12345678901234`) segue `PRE_AUTHORIZATION_INVALID`. O desenvolvedor parametriza o código esperado no laço e no helper (mudança mínima) e a revisora justifica o apontamento.
- **D5 — documentação e contrato:** ARCHITECTURE §7 (linha "Erros": a guarda, a precedência entre violações de validação e a alternativa descartada), §8 (PCI) e §16 (a máscara no log); as descrições publicadas que hoje prometem `PAYMENT_INVALID`/`PRE_AUTHORIZATION_INVALID` para 13 a 19 dígitos (`REFERENCE_DESCRIPTION` em `billing/web/PaymentDtos.kt`, `TERMINAL_REFERENCE` em `billing/web/CardPreAuthorizationDtos.kt`, o KDoc de `PAYMENT_INVALID` em `billing/BillingErrorCodes.kt`) passam a dizer os dois códigos, separados pelo Luhn; `api/openapi.yaml` regenerado.

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 2 (`revisor-arquitetura`, modelo opus). Obrigatória: a etapa muda o contrato de erros publicado (`CARD_NUMBER_NOT_ACCEPTED` vence outros códigos) e traz regra transversal no `shared`.
- **Rodada 0:** bloqueado, 6 Importantes: troca "só do código" nos testes do M3 impossível (casos que falham no Luhn seguem o código do M3); precedência sem valer para erro de leitura do corpo; descrições publicadas desatualizadas; alternativa (b) do erro sem registro; teste da máscara sem provar a instalação; caução do check-in (`frontdesk.web`) fora da cobertura. Mais 6 Menores. Corrigidos.
- **Rodada 1:** bloqueado por 1 Importante novo (cobrir o `frontdesk.web` inteiro anteciparia a decisão de escopo do usuário); corrigido para os tipos de pagamento listados.
- **Rodada 2:** aprovado com notas; 1 Menor incorporado (o teste de arquitetura também falha quando um tipo de request do `frontdesk.web` fora da lista tem campo de cartão — `nsu`, `authorizationCode`, `cardBrand` ou `cardLast4` —, e a E04 acrescenta à lista os tipos de pagamento novos).
- **Notas:** sem ADRs. Não verificado pelo revisor: os pontos de extensão do Boot 4.1 e do Logback (o desenvolvedor confere). Para o usuário no fim do lote: estender a recusa ao texto livre de `reservations`, `guests` e da recepção (m6).

---

### Task 1: Detecção, erro e máscara no log

**Objetivo:** implementar D1, D2 e D3.

**Áreas tocadas:**
- novos `shared/CardNumbers.kt`, `shared/NoCardNumber.kt`, `shared/infrastructure/logging/CardNumberLogMasking.kt` (customizador do ECS, conversores do texto e o instalador, registrado em `META-INF/spring.factories` como o do ShedLock);
- `shared/DomainErrors.kt` (`ErrorCodes`), `shared/web/ApiExceptionHandler.kt` (`validationProblem`), `shared/web/FieldViolations.kt`, `src/main/resources/application.yaml` (registro do customizador na seção padrão), `src/main/resources/META-INF/spring.factories` (instalador do texto);
- testes.

**Tamanho:** ~55 min; 8 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces:**
- Produz: `CardNumbers.looksLikeCardNumber(text: String): Boolean`, `CardNumbers.mask(text: String): String`, `@NoCardNumber`, `ErrorCodes.CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- `CardNumbers`: positivos — números de teste de bandeiras (13, 15, 16 e 19 dígitos), com espaços, com hífens, seguidos de CVV e de validade; negativos — 16 dígitos que falham no Luhn, 12 e 20 dígitos contíguos, um `endToEndId`, um CNPJ com máscara, um telefone formatado; `mask` deixa só os 4 últimos e pega janelas dentro de grupos (Review Focus 2). Teste: `CardNumbersTest` (unitário).
- `CardNumbers`: o PAN seguido de CVV sem separador que falha no Luhn em 19 dígitos passa na recusa (custo aceito) e sai mascarado pelo `mask`; um `endToEndId` sai legível do `mask`. Teste no `CardNumbersTest`.
- Um DTO de teste com `@NoCardNumber` num campo e outra violação noutro → `400` com `code = CARD_NUMBER_NOT_ACCEPTED` no problema e no campo, sem o valor no corpo; o mesmo por `HandlerMethodValidationException`; um erro de leitura do corpo segue `VALIDATION_FAILED` (Review Focus 3). Teste: `CardNumberGuardValidationTest` (no molde de `shared/web/ApiConventionsTest.kt`).
- ECS: o teste monta o encoder com o registro do customizador **lido do `application.yaml`** (o mesmo que a aplicação usa), não fixado no teste, e afirma a máscara na mensagem, no MDC e na mensagem e na pilha da exceção (Review Focus 4). Texto: a máscara é provada no logging real da aplicação (contexto Spring, `CapturedOutput`), depois do `LoggingApplicationListener`. Teste: `CardNumberLogMaskingTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Cobertura dos DTOs de request e teste de arquitetura

**Objetivo:** implementar D4 e D5.

**Áreas tocadas:**
- os arquivos de DTO de request de `billing/web` (`BillingDtos.kt`, `FolioStatementDtos.kt`, `CashierDtos.kt`, `PaymentDtos.kt` com a `REFERENCE_DESCRIPTION`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt` com a `TERMINAL_REFERENCE`, e os de códigos de lançamento e roteamento, onde estiverem), de `payments/web` (`PaymentProviderSettingsController.kt`, `PixWebhookController.kt` ou os arquivos dos DTOs deles) e de `frontdesk/web` (só o `CheckInPreAuthorizationRequest` em `StayDtos.kt`); `billing/BillingErrorCodes.kt` (KDoc de `PAYMENT_INVALID`);
- `docs/ARCHITECTURE.md` §7, §8 e §16; `api/openapi.yaml` (regenerado, se a anotação publicar algo);
- testes (o novo teste de arquitetura e a troca do código esperado nos dois testes do M3, D4).

**Tamanho:** ~55 min; até 11 arquivos de produção (anotação e descrições), mais o documento e o contrato.

**Depende de:** Task 1 (`@NoCardNumber`).

**Interfaces:**
- Consome: `@NoCardNumber`, `CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- PAN no `reason` de estorno, ajuste, transferência, divisão, reabertura de conta, movimento de caixa, reembolso manual e pedido de reembolso, no NSU e na autorização do recebimento manual, da pré-autorização e do check-in com caução, num corpo de `payments.web` (credencial do provedor ou webhook), e PAN com sufixo de CVV → `400 CARD_NUMBER_NOT_ACCEPTED`, nada gravado nem logado (`CapturedOutput` numa requisição que gera log com o valor, como o DEBUG da leitura do corpo) (Review Focus 1). Teste: `CardNumberGuardApiTest` (`@IntegrationTest`).
- Toda propriedade `String` (e coleção de `String`) dos tipos alcançáveis pelos `@RequestBody` dos controllers dos pacotes e tipos da lista explícita (`billing.web`, `payments.web` e o `CheckInPreAuthorizationRequest` do `frontdesk.web`) tem `@NoCardNumber` (Review Focus 5). Teste: `CardNumberGuardArchitectureTest` (pacote `architecture`).
- `PaymentsApiTest` e `CardPreAuthorizationsApiTest` verdes com o código esperado parametrizado caso a caso (D4).
- Contrato: `grep -n CARD_NUMBER_NOT_ACCEPTED api/openapi.yaml` devolve linhas.
- ARCHITECTURE escrita (D5): `grep -n "CARD_NUMBER_NOT_ACCEPTED" docs/ARCHITECTURE.md` devolve linhas.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.frontdesk.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E03, E18, E19, E20 e o PDV do M8:** todo DTO de request novo nos pacotes da lista leva `@NoCardNumber` (o teste de arquitetura acusa); o M8 acrescenta `pos.web`; os tipos de domínio de cartão chamam `CardNumbers.looksLikeCardNumber` no `init` (defesa no domínio).
- **E04:** a caução ampliada no check-in acrescenta os tipos de pagamento novos do `frontdesk.web` à lista do `CardNumberGuardArchitectureTest` (o teste falha se um tipo fora da lista tiver campo de cartão).
- Outros módulos com texto livre (`reservations`, `guests`, recados do `frontdesk`) ficam fora da recusa (a máscara do log vale para todos): estender é decisão de escopo do usuário, levada ao fim do lote.
