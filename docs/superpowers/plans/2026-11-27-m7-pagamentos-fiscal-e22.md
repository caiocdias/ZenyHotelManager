# E22 do M7 — Smart POS: webhook do terminal e recebimento na conta: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** receber o aviso do adquirente sobre a operação de terminal por webhook (credencial de serviço da H3; o corpo só como aviso e a confirmação pela consulta da E18) e levar o Smart POS à conta pelo pedido de recebimento neutro da E15, com o pagamento registrado uma única vez no turno da H4; e fechar os dois resíduos da E18 na verificação.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: seção "E22", H3, H4, H17, "Restrições e invariantes" e os handoffs da E02 (padrão do webhook), E15 (pedido de recebimento), E03 (cartão na conta, `card-result`) e **E18** (notas para a E22). SPEC §5.11 (RF-PAG-02), §5.10 (RF-CTA-06, RF-CTA-10), RNF-02, RNF-10. ARCHITECTURE §3.1, §7, §8.1 (realms), §12, §12.2 ("Cartão Smart POS (M7 E18)", "Recebimento integrado na conta (M7 E15)", "Cartão TEF (M7 E03)" e o webhook Pix da E02). Plano da E18 (`docs/superpowers/plans/2026-11-27-m7-pagamentos-fiscal-e18.md`, "Notas para as próximas etapas"). Brain: `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Segurança, autenticação e autorização` e as capturas pendentes do M7 (E02, E15, E03, E18). Código-modelo: `payments` (`PixWebhooks`, `PixWebhookController` com `StrictJsonString` e `PixWebhookBodyLimit`, `PixWebhookRealm`, `TerminalOperationChecks`, `TerminalOperationStore.markRequested`, `TerminalOperations`); `billing` (`ReceiptRequestService`, `ReceiptRequestCharges`, `web/ReceiptRequestDtos.kt` com `CardRequest`/`CardResponse` e o corpo estrito, `ReceiptRequestsController`, `PaymentService.cardOf`, `Payments.kt` `CardMode`/`CardVerification`/`ReceiptChargeSending`).

**Architecture:** o webhook do terminal no `payments`, no realm `payments-webhook` já existente (o prefixo `/api/v1/payments/webhooks/` cobre o caminho novo), que só marca e despacha a verificação da E18; o `billing` ganha o modo `SMART_POS` no pedido de recebimento por cartão, sobre a `PaymentsApi` da E18. Nenhuma aresta nova; nenhum realm novo; nenhuma migração.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1, Spring Security 7 (`ServiceCredentialRealm`), Jakarta Validation, springdoc, WireMock, Testcontainers.

**Riscos:**
- **autenticação ou autorização:** webhook chamado por terceiro (segredo ausente, trocado ou de outro provedor); quem pede o recebimento Smart POS e quem lista os terminais (`billing.payments.receive`) (Tasks 1 e 2).
- **dado pessoal ou segredo:** o apelido do terminal no corpo do pedido com a guarda de PAN; o corpo do webhook fora do log e da trilha (Tasks 1 e 2).
- **parsing de entrada externa não confiável:** corpo do webhook (tamanho, `data.id` estrito, lixo); corpo estrito do pedido de recebimento (Tasks 1 e 2).
- **concorrência:** webhook × polling na mesma operação aprovada; aviso repetido enquanto a verificação está no ar (Tasks 1 e 2).
- **cálculo de valor monetário:** o valor do pedido é o da intenção e o pagamento na conta é o da venda confirmada (Task 2).

## Global Constraints

- H3: o corpo do webhook é só um aviso; só a consulta ao provedor (a `TerminalOperationChecks` da E18) confirma; sem segredo válido, `401`; segredo de outro provedor, `403`; `204` sem revelar se a operação existe.
- RNF-02: o polling da E18 continua confirmando sozinho; o webhook só antecipa a verificação.
- PCI-DSS (RNF-10): nenhum dado de cartão entra; todo texto de DTO de request novo em `billing.web`/`payments.web` leva `@NoCardNumber` e `@Valid` em cascata (teste de arquitetura da E21); o apelido segue `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos.
- `payments` não chama `billing`; o `billing` registra o pagamento pelo `PaymentSucceeded`, no turno da H4 ou "a alocar" (E15).
- Provedor nunca chamado dentro de transação do banco; o envio da operação só depois de o método transacional retornar (nunca num `afterCommit`); nenhum `500` fica guardado pela `Idempotency-Key` depois de a operação existir (o padrão do `ReceiptRequestCharges`).
- Idempotência: `POST` com efeito financeiro exige `Idempotency-Key`.
- API: entrada estrita; enum de resposta que cresce como `x-extensible-enum`; `pattern` em ECMA-262; sem `DELETE`; sem *breaking change*; `api/openapi.yaml` por `./gradlew updateOpenApi`.
- Nenhum texto livre do provedor ou do corpo do webhook em log, trilha ou evento.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final de trailers.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`. Toda verificação de fatia inclui `com.zeny.hotel.architecture.*` e `com.zeny.hotel.ModularityTest`.

## Review Focus

1. **Webhook e polling ao mesmo tempo na mesma operação aprovada:** um pagamento na conta, um `PaymentSucceeded`, nenhum `500`. Task 2 (e no `payments`, um evento, na Task 1).
2. **Webhook forjado ou de outro provedor:** sem segredo, segredo anterior à troca, segredo do provedor A no caminho do B → `401`/`403`, nenhuma consulta no WireMock e nada marcado. Task 1.
3. **Corpo hostil no webhook:** JSON malformado, `data.id` numérico, booleano ou objeto, corpo acima de 16 KiB → `400`/`413` sem eco; id desconhecido, de outro provedor ou de operação segura → `204` sem consulta. Task 1.
4. **`card-result` num pedido Smart POS** → `409 RECEIPT_REQUEST_NOT_TEF`, sem chamar o `payments`; pedido Smart POS com apelido desconhecido, sem terminal, ou TEF com terminal → recusado sem gravar nada. Task 2.
5. **O envio que falha depois de criada a intenção** (provedor fora do ar, timeout) não vira `500` nem libera a chave: a resposta sai com `requestStatus` pendente e o job da E14 envia depois. Task 2.

## Decisões do plano

- **D1 — webhook do terminal:** `POST /api/v1/payments/webhooks/{code}/terminal` (`receiveTerminalWebhook`), novo `TerminalWebhookController` no realm `payments-webhook` com o mesmo segredo do provedor do Pix; corpo no formato da notificação de order (`{"type": "...", "action": "...", "data": {"id": "ORD…"}}`), só `data.id` lido, como texto estrito (`StrictJsonString`, `^[A-Za-z0-9]{1,40}$`; fora do formato de order `ProviderIds.isOrderId` → ignorado; número, booleano ou objeto → `400`); limite de 16 KiB pelo `PixWebhookBodyLimit`, que passa a valer para os dois controllers; `204` com o corpo válido. `TerminalWebhooks.receive(principal, code, orderIds)`: confere a credencial do provedor do caminho como o `PixWebhooks` (a conferência sai para uma função comum do pacote, sem mudar o comportamento do Pix), marca numa transação própria (`TerminalOperationStore.markRequested`) e, depois que ela retorna, despacha cada intenção marcada ao executor `CHECKS_EXECUTOR` com um conjunto em voo próprio; com ele cheio, o job da E18 atende. O executor (2 threads, fila de 50) passa a servir os dois webhooks: uma rajada do terminal empurra o Pix para o job (registrado na §12.2, na §13 e no KDoc). `data` ausente ou `null`, ou `data.id` ausente, é ignorado com `204` (como o item Pix sem `txid`, para o provedor não desativar o webhook). O `markRequested` casa só pelo `remote_ref` gravado: o aviso de uma order cuja resposta de criação se perdeu é ignorado com `204` e quem a acha é a conciliação da E14 (custo aceito na §12.2). No `ApiSecurityTest`, o `TerminalWebhookController` entra no conjunto de donos do realm `payments-webhook` (o mesmo realm, não uma exceção nova). O corpo nunca vai a log nem trilha.
- **D2 — resíduos da E18 na verificação (`TerminalOperationChecks`):** (a) a zona em que a intenção vencida ou confirmada com resposta desconhecida fica segura (`UNKNOWN_STATE`) começa em `fim da janela − 2 × 30 min`, para pelo menos uma consulta cair nela com o job rodando; o custo aceito da §12.2 passa a ser só o job parado nesse trecho; (b) com o pedido esgotado (`FAILED` ou `DISMISSED` com a marca), a busca que acha duas orders ou uma que não casa segura a intenção com `ORDER_NOT_RECORDED` (o pedido esgotado não gravou order nenhuma; o KDoc do motivo passa a cobrir também a busca ambígua) em vez de seguir `StillPending` sem fim.
- **D3 — Smart POS no pedido de recebimento:** `billing.CardMode.SMART_POS`; `CardRequest` ganha `terminal: String?` (`@NoCardNumber`, `pattern` do apelido; obrigatório no `SMART_POS`, proibido no `TEF`: `400 VALIDATION_FAILED` com o campo); `ReceiptRequestService.request` repassa o modo e o apelido a `PaymentsApi.startCardIntent` (o `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED` do `payments` sobe como está; o apelido desconhecido passa a `400 CARD_TERMINAL_UNKNOWN` no `payments` (Task 1), uma `InvalidInputException` com o campo `terminal`, pela regra da §7 "Erros": referência inexistente no corpo é `400` com `…_UNKNOWN`; o `billing` traduz o campo para `card.terminal`, o mesmo caminho dos `400 VALIDATION_FAILED` do pedido; nada gravado); `ReceiptRequestCharges.send` chama `sendTerminalOperation` para o pedido Smart POS (pela `terminalOperation(intentId) != null`), com o mesmo tratamento de falha do Pix (nenhuma exceção escapa; a resposta relida).
- **D4 — `card-result` e leitura:** o `card-result` de um pedido cuja intenção tem operação de terminal → `409 RECEIPT_REQUEST_NOT_TEF`, sem chamar o `payments`. O `CardResponse` ganha `chargeStatus` (`ReceiptChargeStatus`, `x-extensible-enum`, como no Pix: a situação da intenção, preenchida também no TEF), para a recepção saber se espera ou abre outro pedido (recusa `SMART_POS_DECLINED`, cancelamento ou vencimento no terminal deixam o pedido `AWAITING_PAYMENT`, regra da E15). No Smart POS, `mode = SMART_POS`, `terminalId` = o apelido (já antes da venda, pela `terminalOperation`), `acquirer` = o código do provedor depois da venda e `verification = PROVIDER_CONFIRMED` (valor novo do `x-extensible-enum`: confirmado pela consulta ao adquirente; a E05 acrescenta o conferido do TEF). **Só na leitura do pedido de recebimento** (nulos no `PaymentResponse`, que compartilha o `CardResponse`): `requestStatus` (a situação do envio da order, `ReceiptChargeSending`, o mesmo nome do Pix; nulo no TEF) e `held` (a intenção segura; nulo no TEF), com o sentido escrito no contrato por combinação com `chargeStatus`: `PENDING` + `held` → não cobre de novo, espere a conciliação; `EXPIRED`/`FAILED` + `held` → o dinheiro pode ter saído, um novo pedido só depois de conferir; `SUCCEEDED` + `held` → o pagamento vale, e a conciliação confere o que o adquirente mostrou depois. Registrado na §12.2. O registro na conta continua pelo `PaymentSucceededListener` (H4), com as referências da venda `RECORDED` (autorização, bandeira e 4 últimos; NSU nulo). As listas de pedidos e de pagamentos ganham uma chamada `terminalOperation` por linha (nota para a E05, junto do N+1 já aceito).
- **D5 — terminais para o cliente:** `GET /api/v1/card-terminals` (`listCardTerminals`, `billing.payments.receive`), num controller próprio do `billing` (`CardTerminalsController`), que responde a lista de objetos `CardTerminalResponse { terminal }` (o apelido, nunca o id remoto; objeto para poder crescer, como a lista de impressoras), só dos terminais Smart POS (os do TEF não são cadastrados no servidor), pela `PaymentsApi.cardTerminals(): List<CardTerminalView>`; com o provedor de cartão desligado ou sem conexão, lista vazia. O `billing` serve o recurso porque é o mesmo caso de uso e a mesma permissão de quem pede o recebimento, sobre a aresta `billing → payments` que já existe. *Alternativa descartada* (registrada na §12.2): no `payments.web` com uma permissão nova de `payments`, que daria à recepção uma permissão a mais.
- **D6 — documentação:** ARCHITECTURE §12.2 (o webhook do terminal e o Smart POS na conta, completando a subseção da E18; o custo (D2 a) atualizado), a §12.2 da E03 (o `card-result` só do TEF) e a matriz da porta (o webhook do terminal; o esquema de autenticação do adquirente real a conferir na E10).

## Revisão de arquitetura

- **Veredito:** aprovado com notas, na rodada 1 (`revisor-arquitetura`, modelo opus).
- **Rodada 0:** bloqueado, 4 Importantes de contrato, corrigidos pelas opções recomendadas do revisor: a leitura do cartão sem a situação da intenção (agora `chargeStatus`); `held` com dois sentidos (agora só no pedido, com o sentido por combinação com `chargeStatus`); `/card-terminals` no controller errado e sem formato (agora controller próprio, lista de objetos, vazia sem provedor); `422 CARD_TERMINAL_UNKNOWN` contra a §7 (agora `400`, sem exceção nova). Os 9 Menores entraram.
- **Notas (Menores) aplicadas depois da rodada 1:** os textos que ainda diziam `422` (KDoc de `startCardIntent` e a §12.2) e o nome do campo no erro (`card.terminal`, traduzido pelo `billing`).
- **Decisões do usuário:** nenhuma; os pontos de contrato seguiram as opções recomendadas, com as alternativas registradas.
- **Não verificado pelo revisor:** as notas do brain; o esquema real do webhook do adquirente (E10).

### Task 1: Webhook do terminal e os resíduos da E18

**Objetivo:** implementar D1 e D2 no `payments`.

**Áreas tocadas:**
- novo `payments/web/TerminalWebhookController.kt`, novo `payments/application/TerminalWebhooks.kt`, `payments/web/PixWebhookController.kt` (o limite de corpo para os dois), `payments/application/PixWebhooks.kt` (a conferência da credencial numa função comum), `payments/application/TerminalOperationChecks.kt` (D2), `payments/application/TerminalOperations.kt` (`cardTerminals()` e o `400 CARD_TERMINAL_UNKNOWN`), `payments/PaymentsApi.kt` (`cardTerminals()`, `CardTerminalView`), `payments/application/PaymentIntentService.kt` (delegação), `payments/PaymentsErrorCodes.kt` se o código mudar de lugar; o KDoc de `PaymentsApi.startCardIntent` e o trecho "apelido desconhecido, `422 CARD_TERMINAL_UNKNOWN`" da ARCHITECTURE §12.2 "Cartão Smart POS (M7 E18)" passam a dizer `400`;
- `api/openapi.yaml` (por `updateOpenApi`), `docs/ARCHITECTURE.md` §12.2, `docs/payments/provider-port-matrix.md`;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais o contrato e os documentos.

**Depende de:** nenhuma.

**Interfaces:**
- Consome: `PixWebhooks.REALM`, `PaymentProviderSettingsStore.webhookCredential`, `CHECKS_EXECUTOR`, `TerminalOperationStore.markRequested(provider, orderId, now)`, `TerminalOperationChecks.check(intentId)`, `ProviderIds.isOrderId`.
- Produz: `POST /api/v1/payments/webhooks/{code}/terminal`; `TerminalWebhooks.receive(principal: ServicePrincipal, code: PaymentProviderCode, orderIds: List<String>)`; `PaymentsApi.cardTerminals(): List<CardTerminalView>` com `CardTerminalView(terminal: String)` (vazia com o provedor de cartão desligado ou sem conexão); `400 CARD_TERMINAL_UNKNOWN`.

**Critérios de aceite:**
- Webhook autenticado com o id de uma order aprovada → `204`, a verificação roda depois da resposta e confirma uma vez, com um `PaymentSucceeded`; aviso repetido enquanto a verificação está no ar não enfileira outra. Teste: `TerminalWebhookTest` (alvo de intenção que não é `billing.folio`).
- Webhook e job ao mesmo tempo na mesma operação aprovada (barreira) → uma venda, um evento, nenhum `500` (Review Focus 1, no `payments`). Teste: `TerminalWebhookConcurrencyTest`.
- Ataques (Review Focus 2 e 3): sem segredo, segredo trocado → `401`; de outro provedor → `403`; nenhuma consulta no WireMock e nada marcado; JSON malformado, `data.id` não texto → `400`; corpo acima de 16 KiB → `413`; id fora do formato de order, desconhecido, de outro provedor ou de intenção segura → `204` sem consulta; o corpo não aparece no log; o `ApiSecurityTest` segue verde sem exceção nova. Teste: `TerminalWebhookAttackTest`.
- Corpo: `data` ausente ou `null`, ou `data.id` ausente → `204` sem consulta. `cardTerminals()` lista os apelidos configurados (vazia sem provedor de cartão ou sem conexão); `startCardIntent` com apelido desconhecido → `400 CARD_TERMINAL_UNKNOWN` (o teste da E18 que esperava `422` muda de propósito). Teste: no `TerminalWebhookAttackTest` e no `SmartPosIntentTest`.
- D2: (a) com a cadência normal, a intenção confirmada com resposta desconhecida persistente fica segura antes do fim da janela, mesmo com a última consulta caindo a menos de 30 min dele; (b) pedido esgotado com busca de duas orders, ou de uma que não casa → `Held(ORDER_NOT_RECORDED)`. Teste: no `TerminalOperationExpiryTest` (casos novos).
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.ApiSecurityTest' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`; `timeout 900 .github/scripts/check-api-breaking.sh` sem `ERR`;
  - documentos: `grep -n "webhooks/{code}/terminal" docs/ARCHITECTURE.md docs/payments/provider-port-matrix.md` devolve as linhas.

### Task 2: Smart POS na conta

**Objetivo:** implementar D3 a D6 no `billing` e o fluxo ponta a ponta.

**Áreas tocadas:**
- `billing/Payments.kt` (`CardMode.SMART_POS`, `CardVerification.PROVIDER_CONFIRMED`), `billing/application/ReceiptRequestService.kt` (pedido, `card-result`, `cardOf`), `billing/application/ReceiptRequestCharges.kt`, `billing/application/PaymentService.kt` (`cardOf`), `billing/web/ReceiptRequestDtos.kt` (`CardRequest.terminal`, `CardResponse.chargeStatus`/`requestStatus`/`held`, `CardTerminalResponse`, corpo estrito), `billing/web/ReceiptRequestsController.kt` (descrições), novo `billing/web/CardTerminalsController.kt` (`GET /card-terminals`), `billing/BillingErrorCodes.kt`;
- `api/openapi.yaml`, `docs/ARCHITECTURE.md` §12.2;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais o contrato e o documento.

**Depende de:** Task 1 (o webhook, para o critério ponta a ponta).

**Interfaces:**
- Consome: `PaymentsApi.startCardIntent` (com `CardIntentRequest.terminal`), `sendTerminalOperation`, `terminalOperation` (`TerminalOperationView(intentId, terminal, requestStatus, held)`), `cardTransactions`, `cardTerminals`; o webhook da Task 1.
- Produz: `card: { mode: SMART_POS, terminal }` no `POST /folios/{folioId}/receipt-requests`; `409 RECEIPT_REQUEST_NOT_TEF`; `CardVerification.PROVIDER_CONFIRMED`; `CardResponse.chargeStatus`, `CardResponse.requestStatus` e `CardResponse.held` (os dois últimos só no pedido); `GET /api/v1/card-terminals` com `CardTerminalResponse { terminal }`.

**Critérios de aceite:**
- Ponta a ponta pelo webhook: pedido de recebimento Smart POS → order no WireMock → webhook autenticado com o id da order → consulta → pagamento na conta uma única vez, no turno da H4, com `card.mode = SMART_POS`, `terminalId` = apelido e `verification = PROVIDER_CONFIRMED`. Teste: `SmartPosReceiptWebhookTest`.
- Ponta a ponta pelo polling, sem webhook: o mesmo resultado pelo job. Teste: `SmartPosReceiptPollingTest`.
- Webhook e polling simultâneos (barreira) → um pagamento na conta, um `PaymentSucceeded`, nenhum `500` (Review Focus 1). Teste: `SmartPosConfirmationConcurrencyTest`.
- Pedido: sem terminal no Smart POS, ou com terminal no TEF → `400 VALIDATION_FAILED`; apelido desconhecido → `400 CARD_TERMINAL_UNKNOWN` com o campo `card.terminal` em `errors[]`; PAN no apelido → `400 CARD_NUMBER_NOT_ACCEPTED`; nada gravado; o envio que falha depois de criada a intenção → `201` com `requestStatus` pendente, sem `500` (Review Focus 4 e 5). `card-result` num pedido Smart POS → `409 RECEIPT_REQUEST_NOT_TEF` sem chamar o `payments`. A leitura antes da venda mostra `mode`, `terminalId`, `chargeStatus`, `requestStatus` e `held`; a recusa no terminal (`chargeStatus = FAILED`) e o vencimento (`EXPIRED`) aparecem na leitura com o pedido `AWAITING_PAYMENT`; no pagamento registrado, `requestStatus` e `held` são nulos. Teste: `SmartPosReceiptRequestTest`.
- `GET /card-terminals` lista os apelidos como objetos, sem o id remoto, com `billing.payments.receive`; sem a permissão → `403`; sem provedor de cartão → lista vazia. Teste: `CardTerminalsApiTest`.
- Contrato: `./gradlew checkOpenApi` sem diff; `.github/scripts/check-api-breaking.sh` sem `ERR`; `grep -n "card-terminals" docs/ARCHITECTURE.md` devolve a linha.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*' --tests 'com.zeny.hotel.architecture.*' --tests 'com.zeny.hotel.ModularityTest' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.

## Notas para as próximas etapas

- **E19:** pré-autorização no terminal pelo mesmo pedido; cancelar a order no vencimento; o estorno faz o `refundSupport` virar `SUPPORTED`.
- **E04:** caução Smart POS no check-in pelo pedido de recebimento ou pela pré-autorização da E19.
- **E05:** as intenções seguras (três motivos) e o `PROVIDER_CONFIRMED` × `UNVERIFIED` × conferido.
- **E10:** o esquema de autenticação do webhook do adquirente real (o `Authorization: Bearer` é a hipótese frágil, ressalva da E02).
