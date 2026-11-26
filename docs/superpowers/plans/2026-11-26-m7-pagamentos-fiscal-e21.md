# E21 do M7 — Guarda de PAN nos DTOs e no log: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** recusar com `400 CARD_NUMBER_NOT_ACCEPTED` qualquer propriedade de texto de DTO de request de `billing.web` e `payments.web` com sequência que pareça número de cartão, e mascarar essa sequência no log, no texto e no ECS, inclusive na exceção, com um teste de arquitetura que acusa DTO novo sem a guarda.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E21", H15, "Restrições e invariantes" (PCI-DSS: "DTOs e logs rejeitam/mascaram qualquer campo parecido com PAN"). SPEC RNF-10. ARCHITECTURE §7 (erros RFC 9457, entrada estrita), §8 (PCI), §16 (logs). A revisão de arquitetura do plano da E03 (rodadas 0 e 1, achados I1 a I5 e m5, no ledger `.superpowers/sdd/2026-11-26-m7-pagamentos-fiscal-e03/progress.md` e na D1 de `docs/superpowers/plans/2026-11-26-m7-pagamentos-fiscal-e03.md`), de onde esta etapa saiu. Brain: `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Docker, observabilidade e CI` (ECS no `prod`), `ZenyHotelManager - Arquitetura e estrutura de módulos` (API pública na raiz do pacote), `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)` (regras de cartão do manual). Código-modelo: `shared` (raiz: `ExtensibleEnum`; `shared/web/ApiExceptionHandler.kt` `validationProblem` e `FieldViolations`; `shared/infrastructure/scheduling/ShedLockLogFilterInstaller.kt` e o teste `shared/ShedLockLogFilterStructuredOutputTest.kt`); `src/main/resources/application.yaml` (`logging.structured.format.console: ecs` no `prod`); os testes do pacote `architecture`.

**Architecture:** tudo no `shared` (detecção e anotação na raiz, tratamento do erro em `shared/web`, máscara em `shared/infrastructure/logging`); os DTOs de `billing.web` e `payments.web` só ganham a anotação. Nenhuma aresta nova.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (log estruturado), Jakarta Validation, Logback, ArchUnit.

**Riscos:**
- **dado pessoal ou segredo:** PAN e CVV nunca gravados nem logados em claro (RNF-10) (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** todo texto livre dos DTOs de request de pagamento e de conta (Tasks 1 e 2).

## Global Constraints

- Detecção (`CardNumbers`, raiz do `shared`): candidato = sequência de dígitos delimitada por não dígito, contígua ou em grupos separados por um espaço ou um hífen. **Recusa nos DTOs:** é PAN se a sequência inteira, ou um prefixo dela formado por grupos inteiros, tem de 13 a 19 dígitos e passa no Luhn (pega o PAN seguido de CVV ou validade); sequência contígua acima de 19 dígitos não é janelada (um `endToEndId` ou um `txid` passam). **Máscara no log:** a mesma regra mais janelas de 13 a 19 dígitos dentro de grupos; a máscara deixa só os 4 últimos.
- Erro: `400` com `code = CARD_NUMBER_NOT_ACCEPTED` no nível do problema sempre que houver uma violação da guarda, vencendo as demais; no campo, o mesmo código; o valor nunca vai ao problema.
- Coerência com o M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos `^[0-9]{4}$` — a guarda não afrouxa essas regras (só antecipa o código quando o valor é um PAN).
- Campo desconhecido no corpo segue ignorado pelo Jackson, como hoje (não é gravado nem logado).
- Logs: sem `logback-spring.xml` (perderia o ECS do Boot); instalação programática ou por propriedade do Boot.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **PAN em campo livre e com sufixo:** "4111 1111 1111 1111 123" no motivo de um estorno → `400`. Task 2.
2. **Falsos positivos:** um `endToEndId`, um código de reserva que falha no Luhn, um CNPJ com máscara e um telefone formatado passam. Task 1.
3. **Precedência do erro:** um corpo com o PAN num campo e outra violação noutro → o problema sai com `CARD_NUMBER_NOT_ACCEPTED`. Task 1.
4. **Log no `prod`:** o PAN numa mensagem, num argumento estruturado e na mensagem de uma exceção sai mascarado no ECS. Task 1.
5. **DTO novo sem a guarda:** o teste de arquitetura falha. Task 2.

## Decisões do plano

- **D1 — detecção e anotação:** `CardNumbers.looksLikeCardNumber(text: String): Boolean` (regra da recusa), `CardNumbers.mask(text: String): String` (regra do log) e `@NoCardNumber` com o validador (aceita `String?` e coleções de `String`), todos na raiz do `shared`, ao lado de `ExtensibleEnum`. Custo aceito: cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são cartão (CNPJ sem máscara, telefone com DDI) é recusada num texto livre; a mensagem diz para separar ou mascarar.
- **D2 — erro:** o código `CARD_NUMBER_NOT_ACCEPTED` no `ErrorCodes` do `shared`; o `ApiExceptionHandler` põe esse código no problema quando houver violação da guarda, e o campo leva o mesmo código, sem o valor rejeitado.
- **D3 — log:** no ECS, um customizador dos membros JSON do log estruturado do Boot que passa os valores de texto (mensagem, argumentos estruturados, `error.message`, `error.stack_trace`) por `CardNumbers.mask`; no texto, conversores de mensagem e de exceção instalados programaticamente (molde do `ShedLockLogFilterInstaller`). O desenvolvedor confere os pontos de extensão do Boot 4.1 e relata se algum não existir; *alternativa descartada:* `TurboFilter` (só aceita ou recusa, não reescreve).
- **D4 — cobertura:** a anotação em toda propriedade `String` (e coleção de `String`) dos tipos alcançáveis pelos `@RequestBody` dos controllers de `billing.web` e `payments.web`; o teste de arquitetura usa esse mesmo critério. Testes existentes que mudam de propósito (sem trailer, do M3): `PaymentsApiTest` (~648-666, `4111111111111111` em `nsu`, `cardLast4`, `cardBrand`) e `CardPreAuthorizationsApiTest` (~159-163) passam a esperar `CARD_NUMBER_NOT_ACCEPTED`; o desenvolvedor troca só o código esperado e a revisora justifica o apontamento.
- **D5 — documentação:** ARCHITECTURE §7 (linha "Erros": a guarda e a precedência) e §8 (PCI: a recusa e a máscara), e §16 (a máscara no log).

## Revisão de arquitetura

(a preencher pelo orquestrador depois do `revisor-arquitetura`)

---

### Task 1: Detecção, erro e máscara no log

**Objetivo:** implementar D1, D2 e D3.

**Áreas tocadas:**
- novos `shared/CardNumbers.kt`, `shared/NoCardNumber.kt`, `shared/infrastructure/logging/CardNumberLogMasking.kt` (customizador do ECS, conversores do texto e o instalador);
- `shared/ErrorCodes.kt` (ou onde o `ErrorCodes` vive), `shared/web/ApiExceptionHandler.kt`, `src/main/resources/application.yaml` (registro do customizador, se for por propriedade);
- testes.

**Tamanho:** ~50 min; 6 arquivos de produção.

**Depende de:** nenhuma.

**Interfaces:**
- Produz: `CardNumbers.looksLikeCardNumber(text: String): Boolean`, `CardNumbers.mask(text: String): String`, `@NoCardNumber`, `ErrorCodes.CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- `CardNumbers`: positivos — números de teste de bandeiras (13, 15, 16 e 19 dígitos), com espaços, com hífens, seguidos de CVV e de validade; negativos — 16 dígitos que falham no Luhn, 12 e 20 dígitos contíguos, um `endToEndId`, um CNPJ com máscara, um telefone formatado; `mask` deixa só os 4 últimos e pega janelas dentro de grupos (Review Focus 2). Teste: `CardNumbersTest` (unitário).
- Um DTO de teste com `@NoCardNumber` num campo e outra violação noutro → `400` com `code = CARD_NUMBER_NOT_ACCEPTED` no problema e no campo, sem o valor no corpo (Review Focus 3). Teste: `CardNumberGuardValidationTest` (fatia web do `shared`, no molde dos testes do `ApiExceptionHandler`).
- Mensagem, argumento estruturado e exceção com PAN saem mascarados no ECS e no texto (Review Focus 4). Teste: `CardNumberLogMaskingTest` (no molde do `ShedLockLogFilterStructuredOutputTest`).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

### Task 2: Cobertura dos DTOs de request e teste de arquitetura

**Objetivo:** implementar D4 e D5.

**Áreas tocadas:**
- os arquivos de DTO de request de `billing/web` (`BillingDtos.kt`, `FolioStatementDtos.kt`, `CashierDtos.kt`, `PaymentDtos.kt`, `RefundRequestDtos.kt`, `CardPreAuthorizationDtos.kt` e os de códigos de lançamento e roteamento, onde estiverem) e de `payments/web` (`PaymentProviderSettingsController.kt`, `PixWebhookController.kt` ou os arquivos dos DTOs deles);
- `docs/ARCHITECTURE.md` §7, §8 e §16; `api/openapi.yaml` (regenerado, se a anotação publicar algo);
- testes (o novo teste de arquitetura e a troca do código esperado nos dois testes do M3, D4).

**Tamanho:** ~45 min; até 10 arquivos de produção (só anotação), mais o documento.

**Depende de:** Task 1 (`@NoCardNumber`).

**Interfaces:**
- Consome: `@NoCardNumber`, `CARD_NUMBER_NOT_ACCEPTED`.

**Critérios de aceite:**
- PAN no `reason` de estorno, ajuste, transferência, divisão, reabertura de conta, movimento de caixa, reembolso manual e pedido de reembolso, no NSU e na autorização do recebimento manual e da pré-autorização, e PAN com sufixo de CVV → `400 CARD_NUMBER_NOT_ACCEPTED`, nada gravado (Review Focus 1). Teste: `CardNumberGuardApiTest` (`@IntegrationTest`).
- Toda propriedade `String` (e coleção de `String`) dos tipos alcançáveis pelos `@RequestBody` dos controllers de `billing.web` e `payments.web` tem `@NoCardNumber` (Review Focus 5). Teste: `CardNumberGuardArchitectureTest` (pacote `architecture`).
- `PaymentsApiTest` e `CardPreAuthorizationsApiTest` verdes com só o código esperado trocado (D4).
- ARCHITECTURE escrita (D5): `grep -n "CARD_NUMBER_NOT_ACCEPTED" docs/ARCHITECTURE.md` devolve linhas.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.shared.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon` e `.github/scripts/check-api-breaking.sh` sem `ERR`.

## Notas para as próximas etapas

- **E03, E18, E19, E20 e o PDV do M8:** todo DTO de request novo em `billing.web` e `payments.web` leva `@NoCardNumber` (o teste de arquitetura acusa); os tipos de domínio de cartão chamam `CardNumbers.looksLikeCardNumber` no `init` (defesa no domínio).
- Outros módulos com texto livre (`reservations`, `guests`) ficam fora da regra; estender se o PCI exigir.
