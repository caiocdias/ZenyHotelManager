# E01 do M7 — Porta de pagamentos e provedor falso: plano de implementação

> **Para agentes:** execução por `superpowers:subagent-driven-development` com as souls (`desenvolvedor`, `testador`, `revisor-seguranca`), uma fatia por vez. Cada `### Task` é uma fatia vertical. O plano diz o quê e onde, não o código.

**Goal:** estender o `payments` do M3 com o ciclo de vida completo do `PaymentIntent` (confirmação posterior idempotente, falha, expiração, devolução como linha), a porta neutra `PaymentProvider` por capacidades, a configuração cifrada por provedor e a infraestrutura de integração do padrão do M5: pedido idempotente enviado por job, retry com backoff, resultado incerto, registro *append-only*, status, métricas e alerta. Tudo provado por um adaptador falso com cliente HTTP real contra WireMock.

**Spec:** `docs/roadmaps/roadmap-m7-pagamentos-fiscal.md`: a seção "E01", a H1, a H2 (decidida: regra de três, nada vai para `shared` nesta etapa), a H3 (decidida: webhook como gatilho, confirmação pela consulta), "Restrições e invariantes", "Contexto confirmado" e o handoff da E13 (padrão de métricas). SPEC §5.11 (RF-PAG-01 a 06), §8.2.8 (`PaymentIntent`: `expiresAt`, `markSucceeded(result)`, `markFailed(reason)`, `refund(amount)`) e §8.3 (`PaymentSucceeded`). ARCHITECTURE §3.1 (`payments` → `shared`, `notifications`), §7, §8.2, §8.3, §11, §12, §13 e §16. Handoffs: M3 E08 ("Notas para o marco M7") e M5 E07/E08. Brain: `ZenyHotelManager - Módulo fnrh`, `ZenyHotelManager - Módulo billing (caixa, pagamentos, caução e encerramento)`, `ZenyHotelManager - Eventos e jobs`, `ZenyHotelManager - Convenções de API`, `ZenyHotelManager - Segurança, autenticação e autorização`, `ZenyHotelManager - Auditoria`, `ZenyHotelManager - Tipos do kernel`. Código-modelo: o `fnrh` (`FnrhSettings`, `FnrhSettingsService`, `FnrhConnectionSource`, `FnrhProperties`, `FnrhPermissions`/`FnrhPermissionsConfiguration`, `SerproFnrhGateway`/`SerproFnrhSupport`/`SerproFnrhWire`, `FnrhSubmissionFailures`, `FnrhRetryPolicy`, `FnrhSubmissionSender`, `FnrhSubmissionJob`/`FnrhSubmissionConfiguration`, `FnrhSubmissionPersistence`, `JdbcFnrhIntegrationLog`, `FnrhMetrics`, `FnrhMessageSanitizer`, `FnrhStatusService`/`FnrhStatusController`).

**Architecture:** tudo no `payments` (H2: o `fnrh` é referência e não é tocado).
- O domínio ganha a expiração e uma tabela de devoluções (linhas novas, RN-03). O estado "devolvida" é derivado da soma das devoluções confirmadas; a intenção `SUCCEEDED` não muda.
- A confirmação posterior é um caso de uso único (`PaymentConfirmations`). Ele trava a intenção pela chave de confirmação do provedor integrado e é idempotente pelo `endToEndId`. A E02 vai usá-lo pelo webhook e pelo polling (H3), a partir de uma conversão única da resposta do provedor.
- Toda escrita no provedor vira um `PaymentProviderRequest`: um pedido idempotente, com a referência que o servidor escolhe e repete em toda tentativa. Um executor o envia fora de transação. Esse executor é chamado pelo job com ShedLock e, na E02, logo depois do commit. A tomada do envio é atômica. A marca de escrita em curso leva à conciliação pela consulta antes de qualquer repetição.
- As leituras vão direto pela porta.
- Configuração e credencial ficam numa tabela cifrada por provedor, com a ação de limpar credencial da §12.
- Status por endpoint e por `MeterBinder`, sem `HealthIndicator`.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.1 (`RestClient`), Spring Modulith 2.1, Hibernate 7.4, Flyway 12, ShedLock 7, Micrometer, WireMock (testes), Testcontainers.

**Riscos:**
- **migração ou escrita destrutiva de dados:** a Task 1 altera os `CHECK` de `payments.payment_intent`, uma tabela com dados (intenções `MANUAL` `PENDING`/`SUCCEEDED`/`FAILED`, com referências repetidas), e cria índice único parcial. A migração é testada sobre linhas preexistentes.
- **dado pessoal ou segredo:** a credencial do provedor é cifrada e nunca aparece na trilha, no log nem na resposta (só `secretSet`). O log e o registro de integração não levam credencial nem dado pessoal, e a mensagem do provedor é saneada (Tasks 2, 3 e 4).
- **cálculo de valor monetário:** a soma das devoluções nunca passa do confirmado, inclusive com devoluções simultâneas; só se usa `Money` (Task 1).
- **concorrência:** confirmação repetida ou simultânea (um só `PaymentSucceeded`), envio direto e job no mesmo pedido (uma só chamada HTTP), ShedLock (Tasks 1 e 4).
- **parsing de entrada externa não confiável:** as respostas do provedor (status, valores, ids) são lidas por um adaptador que falha fechado em ambiguidade e por padrões estritos de identificador (Tasks 1 e 3).
- **autenticação ou autorização:** permissões novas da configuração e do status (Tasks 2 e 3).

## Global Constraints

- PCI-DSS (RNF-10): o servidor nunca recebe nem grava número de cartão ou CVV.
  - A regra do M3 para a referência informada por quem opera continua (até 40 caracteres `[A-Za-z0-9._-]`, menos de 13 dígitos).
  - Os identificadores que o servidor gera para o provedor (`txid`, id da devolução, id do pedido de terminal) usam só letras minúsculas (`[a-z]{32}`), o que cabe na regra do M3 e no padrão `[a-zA-Z0-9]{26,35}` do `txid` do BCB.
  - O `endToEndId` do BCB fica em coluna própria, com `CHECK` estrito `^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$`; nunca em `provider_reference`.
- RN-03: intenções, devoluções, pedidos, divergências e registros de integração não são apagados; correção é linha nova. A intenção em estado final não volta (trigger), e as colunas fixas e as transições das linhas novas também são forçadas por trigger.
- Grafo §3.1: `payments` depende só de `shared` e `notifications` (`PaymentsModule.allowedDependencies` e `ModularityTest` com a lista exata); `payments` não chama `billing`, `frontdesk`, `pos` nem `hotel`.
- Idempotência:
  - a confirmação é idempotente pelo `endToEndId`: uma intenção nunca publica dois `PaymentSucceeded`;
  - todo POST com efeito financeiro ou externo exige `Idempotency-Key` (§7);
  - a limpeza de credencial segue a §12: `If-Match`, sem `Idempotency-Key`.
- Resultado incerto (§12): um timeout de leitura numa escrita nunca é reenviado às cegas. Reenvio só com a mesma referência idempotente ou depois de conciliar pela consulta, e a conciliação ambígua falha fechado. A marca de escrita em curso é tomada por compare-and-set em transação própria antes da chamada e só some quando o id remoto é gravado.
- O registro de integração é *append-only* e sem texto livre do provedor. A mensagem saneada vai só ao log e à exceção, sem causa encadeada. Toda chamada ao provedor acontece fora de transação do banco. Motivo de falha persistido é **código estável**, nunca texto do provedor.
- Credencial cifrada (`FieldCipher`/`EncryptedStringConverter`), nunca devolvida (só `secretSet`) e fora da trilha e do log; nem o `clientId` vai à trilha ou ao log.
  - O ambiente (`HOMOLOGATION`/`PRODUCTION`) fica na configuração e as URLs em propriedade; trocar de ambiente exige segredo novo.
  - `POST …/settings/clear-credentials` com `If-Match`: apaga a credencial e desliga. Repetir dá `200` com o mesmo `ETag` e sem trilha.
- Alerta de falha: chamada direta a `NotificationsApi.notify` com `notifications.integration-failure`, sem dado pessoal, depois do commit e em transação própria. O resultado fica gravado mesmo se o alerta falhar.
- Saúde: status por endpoint e métricas por `MeterBinder`; nenhum `HealthIndicator`; `ActuatorExposureTest` intacto. As métricas do `payments` não dependem do hotel (padrão da M7 E13 não se aplica; o `payments` não depende do `hotel`).
- Contrato: enum de resposta que cresce sai como `x-extensible-enum` (`@ExtensibleEnum`); `pattern` em ECMA-262; sem `DELETE`. O `api/openapi.yaml` é regenerado por `./gradlew updateOpenApi`, e o `.github/scripts/check-api-breaking.sh` não pode dar `ERR`.
- Arredondamento só pela função única de `Money`.
- Migrações na pasta `payments`, com versão posterior a `V2026_11_20_1002`. Toda tabela *append-only* revoga `UPDATE`/`DELETE` do papel da aplicação na própria migração e entra no `PaymentsAppendOnlyTablesConfiguration`.
- Código em inglês; KDoc e commits em pt-BR; commits com `Soul:` e `Co-Authored-By` no mesmo bloco final.
- Um Gradle por vez; `timeout` em todo comando (`LOCALDOMAIN=" " RES_OPTIONS="timeout:1 attempts:1" timeout 1800 ./gradlew … --no-daemon`); sem laço de espera; nunca `./gradlew --stop`.

## Review Focus

1. **Confirmação que chega duas vezes ao mesmo tempo** (webhook e polling na E02): uma só transição e um só `PaymentSucceeded`; a segunda não falha com `500`. Teste concorrente na Task 1.
2. **Confirmação com valor ou `endToEndId` diferente, ou para intenção expirada ou recusada:** não confirma, não publica, e grava a divergência para a conciliação (E05), sem exceção ao chamador. Teste na Task 1.
3. **Referência repetida no `MANUAL`** (duas capturas parciais da mesma caução sem NSU novo; dois recebimentos com a mesma autorização) continua funcionando depois da migração. Teste na Task 1.
4. **Envio direto e job no mesmo pedido ao mesmo tempo, ou queda entre a resposta do provedor e a gravação do id remoto:** uma só chamada HTTP de criação. A tentativa seguinte concilia pela consulta, e a resposta ambígua falha fechado. Testes na Task 4 (WireMock com atraso, `verify` por contagem).
5. **Credencial ou corpo do provedor no log, na trilha, na resposta ou no registro de integração**, inclusive na mensagem de erro do `RestClient`: nunca. Testes nas Tasks 2 e 3.

## Decisões do plano

- **D1 — estados e expiração.**
  - `PaymentIntentStatus` passa a ter `PENDING`, `SUCCEEDED`, `FAILED` e `EXPIRED`.
  - Transições: `PENDING → SUCCEEDED | FAILED | EXPIRED`. Nenhuma sai de `SUCCEEDED`, `FAILED` ou `EXPIRED`; o trigger `payment_intent_settled_immutable` continua com esse sentido e passa a cobrir `EXPIRED`.
  - Transição inválida: `PaymentIntentTransitionException` com `code` estável `PAYMENT_INTENT_INVALID_TRANSITION`.
  - `expiresAt` é opcional e vem de quem cria a intenção (`NewPaymentIntent.expiresAt`; nulo no `MANUAL`), nunca do provedor: a validade de uma cobrança Pix é escolhida por quem a cria.
  - `expire(now)` só vale com `now ≥ expiresAt`. Quem a dispara é a E02, que consulta o provedor antes de expirar.
  - Falha persistida: `failure_reason` passa a guardar só código estável (`[A-Z][A-Z0-9_]{0,39}`), como `PROVIDER_REJECTED` ou `EXPIRED_AT_PROVIDER`, por um `CHECK … NOT VALID`, que não reescreve nem recusa as linhas antigas. Na Task 1, `ProviderOutcome.Failed(reason)` do caminho `start` passa a `Failed(code)`; o `MANUAL` nunca devolve `Failed`.
- **D2 — confirmação posterior.**
  - Chave de confirmação: `provider_reference` dos provedores integrados, com **índice único parcial** `WHERE provider <> 'MANUAL' AND provider_reference IS NOT NULL`. O `MANUAL` repete referência por desenho (caução capturada em partes, autorização de 6 dígitos).
  - `PaymentConfirmations.confirm(provider, providerReference, observation)`, em transação própria, com `SELECT … FOR UPDATE`.
  - Observação `Paid(amount, paidAt, endToEndId)` com o mesmo valor → `markSucceeded`, grava `end_to_end_id` e põe `PaymentSucceeded` no outbox.
  - Já `SUCCEEDED` com o mesmo `endToEndId` (a "mesma prova") → nada, `AlreadyConfirmed`.
  - `Failed(code)` → `markFailed(code)` e `PaymentFailed`.
  - `StillPending` → nada.
  - Observação que não casa grava uma linha em `payments.confirmation_discrepancy` e devolve `Discrepancy`. São os casos: valor diferente; `endToEndId` diferente numa intenção já `SUCCEEDED`; pago numa intenção `EXPIRED` ou `FAILED`.
  - A tabela `payments.confirmation_discrepancy` é *append-only* e sem texto livre: intenção, `kind` (`AMOUNT_MISMATCH`, `PAID_AFTER_EXPIRY`, `PAID_AFTER_FAILURE`, `DIFFERENT_END_TO_END_ID`; `CHECK` por padrão, extensível pela E05), valor observado, `endToEndId` observado e instante.
  - Referência sem intenção → `Unknown`, sem gravar nada.
  - A conversão da resposta do provedor em `ProviderObservation` é uma função única no `application` (Task 3), usada pelo webhook e pelo polling da E02.
  - O `PaymentSucceededListener` do `billing` não muda nesta etapa.
  - A prova `endToEndId` é a do Pix. O cartão (E03) acrescenta uma variante de `Paid` com NSU e terminal; nota para a E03.
- **D3 — devolução como linha, estado derivado.**
  - `payments.refund`: id, intenção, valor, referência idempotente gerada pelo servidor (`[a-z]{32}`), situação `REQUESTED → SUCCEEDED | FAILED`, código de falha e instantes.
  - Triggers: as colunas fixas são imutáveis, só essas transições são aceitas, e a soma das `REQUESTED` com as `SUCCEEDED` de uma intenção nunca passa do valor confirmado.
  - `PaymentRefunds.request(intentId, amount)` só aceita intenção `SUCCEEDED`. Acima do disponível → `PAYMENT_REFUND_EXCEEDS_CONFIRMED`. Cria a linha `REQUESTED`. O pedido ao provedor fica com a Task 4 e com a E02.
  - `confirm(refundId, now)` → `SUCCEEDED` e `PaymentRefunded`. `fail(refundId, code, now)` → `FAILED`.
  - O resumo da intenção (`PaymentIntentSummary`) ganha `refundedAmount` (soma das `SUCCEEDED`). "Devolvida parcial ou total" é derivado na leitura.
  - Alternativa descartada: gravar `PARTIALLY_REFUNDED`/`REFUNDED` na intenção. Isso criaria uma segunda fonte da verdade ao lado das linhas, mudaria o sentido de `SUCCEEDED` para o `billing` e para a E05 e divergiria do `MANUAL`, cujo reembolso não passa pelo `payments`.
  - A `PaymentsApi.refund` pública fica para a E02/E04, que têm o chamador.
- **D4 — pedido ao provedor.**
  - Tabela `payments.provider_request`:
    - operação: `CREATE_PIX_CHARGE`, `REFUND` ou `START_TERMINAL_OPERATION`; `CHECK` por padrão;
    - provedor, intenção e devolução (opcional);
    - referência idempotente, repetida em toda tentativa; única por `(provider, operation, idempotency_reference)`;
    - situação `PENDING → SENT | FAILED | DISMISSED`, e `FAILED → PENDING` pelo `retry`;
    - tentativas, `next_attempt_at`, `in_flight`, `remote_ref` e `last_failure` (código).
  - Quem enfileira é o `application` (`PaymentRequests.enqueue`), nunca o adaptador.
  - `PaymentRequestSender.send(id)`, que a E02 chama logo depois do commit para devolver o QR sem esperar o job, e `sendDue()`, do job `payments-requests-send` com ShedLock.
    - Propriedades `zeny.payments.requests.*`, com os padrões da FNRH: `interval` `PT1M`, `initial-delay` `PT1M`, `batch-size` 50, `max-attempts` 8, `initial-backoff` `PT1M`, `max-backoff` `PT1H`.
  - **Tomada atômica:** `UPDATE … SET in_flight = true … WHERE id = :id AND status = 'PENDING' AND in_flight = false`, em transação própria, antes da chamada. Quem não toma não chama. Uma marca já presente (queda anterior) leva à conciliação pela consulta, também tomada por compare-and-set com prazo: `reconciling_until` (agora + 2 × `read-timeout`), com tomada `WHERE reconciling_until IS NULL OR reconciling_until < :now`. Uma conciliação abandonada por queda é retomada depois do prazo.
  - O id remoto e `SENT` são gravados juntos, limpando a marca.
  - `retry(id)` e `dismiss(id)` (domínio e serviço, com trilha) ficam prontos nesta etapa. Os endpoints ficam para a E02, primeira etapa com pedido real; registrado no handoff.
  - A ordem causal por recurso vale por construção: a devolução só nasce de intenção `SUCCEEDED`, e cada pedido age sobre o estado atual.
- **D5 — classificação de falhas.**
  - `ProviderFailure` com `temporary`, a mesma tabela da FNRH:
    - `4xx` → `VALIDATION`, permanente; `401` é `UNAUTHORIZED`, `403` é `FORBIDDEN` e `404` é `NOT_FOUND`, também permanentes;
    - `429`, `3xx` e `5xx` → `SERVER_ERROR`;
    - conexão recusada ou timeout de conexão → `UNAVAILABLE`;
    - timeout de leitura em `GET` → `UNAVAILABLE`;
    - timeout de leitura em escrita → `UNKNOWN_OUTCOME`;
    - sem configuração → `NOT_CONFIGURED` (sem chamada e sem gastar tentativa);
    - outra exceção → `INTERNAL_ERROR`, temporária.
  - `PaymentProviderException(failure, httpStatus, sanitizedMessage)`, sem causa.
  - `PaymentProviderMessageSanitizer` com as regras do `FnrhMessageSanitizer`.
- **D6 — configuração e credencial por provedor.**
  - Tabela `payments.provider_settings`: uma linha por código de provedor integrado, com ambiente, `enabled`, `client_id` e `client_secret` cifrados e `@Version`.
  - Um inicializador idempotente cria, no boot, a linha (versão 0, desligada, `HOMOLOGATION`) de cada adaptador integrado registrado. A migração não semeia nada.
  - API:
    - `GET` e `PUT /api/v1/payment-providers/{code}/settings`, com `ETag`/`If-Match`. `clientSecret` nulo mantém o atual. Ligar sem credencial → `422 PAYMENT_PROVIDER_SETTINGS_INCOMPLETE`. Trocar de ambiente sem segredo novo → `422 PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE`. A resposta traz `environment` (`@ExtensibleEnum`), `enabled`, `clientId` e `secretSet`, como o `username` da FNRH.
    - `POST /api/v1/payment-providers/{code}/settings/clear-credentials`.
    - O `{code}` tem `pattern` `^[A-Z][A-Z0-9_]{0,29}$`. Código sem adaptador integrado, inclusive o `MANUAL` → `404 PAYMENT_PROVIDER_NOT_FOUND`.
  - URLs e timeouts em `PaymentsProperties`: `zeny.payments.providers.<code>.homologation-url` e `production-url`, `connect-timeout` 5 s e `read-timeout` 20 s.
  - `PaymentProviderConnectionSource.current(code)` relê a cada chamada e devolve `null` sem configuração ou desligado.
  - Alternativa descartada: a configuração singleton da FNRH. Pagamentos tem dois provedores ao mesmo tempo (PSP e adquirente, Q-05/Q-13).
- **D7 — permissões.**
  - `payments.settings.manage`: configuração e credencial; **não sensível** (`require`, sem aprovação), sem modelo sugerido (só a role de sistema), como `fnrh.settings.manage`.
  - `payments.integration.manage`: status, destinatários do alerta e o `retry`/`dismiss` da E02; modelos Gerente e Financeiro.
  - Trilha: `payments.provider-settings.update`, `payments.provider-settings.clear-credentials`, `payments.request.send` (ator sistema; retrato só com id, operação, situação, tentativas e falha), `payments.request.retry` e `payments.request.dismiss`.
- **D8 — porta por capacidades.**
  - `PaymentProvider` mantém `start(intent, reference)` (o `MANUAL` não muda) e ganha interfaces de capacidade, que o adaptador implementa conforme o fornecedor:
    - `PixChargeProvider` (`createCharge`, `charge`);
    - `RefundProvider` (`refund`, `refundStatus`);
    - `TerminalProvider` (`startOperation`, `operation`);
    - `TransactionSource` (`transactions(from, to)`).
  - Tipos neutros: `Money`, `Instant` e ids validados pelos padrões da Global Constraints.
  - **Os adaptadores reais ficam sempre registrados.** A seleção por propriedade (`zeny.payments.pix-provider` e `zeny.payments.card-provider`; vazias = capacidade desligada) vale só para **operações novas**. A consulta, a devolução e a conciliação de uma intenção vão pelo `intent.provider` (RF-PAG-06: trocar de provedor não abandona as intenções pendentes do anterior).
  - O boot recusa uma seleção com código sem adaptador ou sem a capacidade.
  - Nesta etapa, o adaptador falso implementa só `PixChargeProvider` e `RefundProvider`. `TerminalProvider` e `TransactionSource` ficam definidos na porta e na matriz, e o falso os implementa na E03 e na E05.
  - Alternativa descartada: uma porta única com `UnsupportedOperationException` nas capacidades que o fornecedor não tem.
- **D9 — provedor falso, com trava.**
  - O `FAKE_PSP` (`payments/infrastructure/fake/`) usa `RestClient` real e fala um protocolo mínimo inspirado na API Pix do BCB:
    - `PUT /cob/{txid}` e `GET /cob/{txid}`;
    - `PUT /pix/{e2eid}/devolucao/{id}` e `GET /pix/{e2eid}/devolucao/{id}`;
    - `Authorization: Bearer` montado com `client_id`/`client_secret`, sem fluxo OAuth.
  - **Trava:** o bean só existe com `zeny.payments.allow-fake-provider=true`. Os perfis `local` e `prod` trazem `false`, e só o env do gate e os testes ligam. Com a trava ligada, o `PUT` da configuração do `FAKE_PSP` recusa `PRODUCTION` (`422 PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED`). A regra é genérica e nasce na Task 2: `IntegratedPaymentProvider.allowsProduction`; o `FAKE_PSP` devolve `false`.
  - Serve aos testes e ao gate do M7 (E12), que o liga contra o WireMock do compose. Os adaptadores reais (E09, E10) seguem a mesma porta.
  - Alternativa descartada: deixar o falso só em `src/test`. O gate de ponta a ponta do M7 roda a imagem de produção.
- **D10 — registro de integração.**
  - Tabela `payments.integration_call`, *append-only* e sem texto livre: `provider`, `operation`, `environment`, `outcome`, `http_status`, `duration_ms`, `correlation_ref` (id do pedido ou da intenção), `remote_ref` e `occurred_at`. O `CHECK` do `remote_ref` aceita só os formatos que a matriz lista por operação: o `txid` (`[a-zA-Z0-9]{26,35}`), o `endToEndId`, o id de devolução do servidor (`[a-z]{32}`) e o `rtrId` do BCB (`^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$`, confirmado na matriz).
  - Uma linha por chamada HTTP, em transação própria.
- **D11 — documentação.**
  - A matriz `docs/payments/provider-port-matrix.md` cruza cada operação da porta com a API Pix do Banco Central e com a API pública de um adquirente Smart POS, com links. Ela confirma os formatos de `txid`, `e2eid` e id de devolução e lista o que entra depois: cancelar ou remover cobrança; captura, cancelamento e renovação de pré-autorização (E03, E04); cobrança sobre token (RF-PAG-04); OAuth2 com credenciais do cliente e mTLS com certificado, que a API Pix real exige (E09; a credencial da D6 ainda não guarda certificado).
  - A ARCHITECTURE §12 registra a D6, a D8 e a D9 com as alternativas descartadas. A §13 ganha o job `payments-requests-send`. A §8.3 põe a credencial do PSP na lista de valores cifrados sem job de recifragem (pendência da M8 E15).

## Revisão de arquitetura

(preenchida depois da revisão)

---

### Task 1: Ciclo de vida do `PaymentIntent`, confirmação idempotente, devoluções e divergências

**Objetivo:** implementar D1, D2 (sem a conversão da resposta do provedor) e D3, os eventos `PaymentFailed` e `PaymentRefunded` e a migração sobre a tabela com dados.

**Áreas tocadas:**
- `payments/domain/PaymentIntent.kt`;
- novos em `payments/domain/`: `PaymentRefund.kt` e `ConfirmationDiscrepancy.kt`;
- `payments/PaymentsApi.kt`: `EXPIRED`, `expiresAt` em `NewPaymentIntent` e no resumo, e `refundedAmount`;
- `payments/PaymentsEvents.kt`;
- `payments/PaymentsErrorCodes.kt`;
- novos em `payments/application/`: `PaymentConfirmations.kt` e `PaymentRefunds.kt`;
- novo `payments/domain/PaymentIdentifiers.kt`;
- `payments/application/PaymentProviders.kt`: só `ProviderOutcome.Failed(code)`;
- `payments/application/PaymentIntentService.kt`: `expiresAt` de quem cria;
- `payments/infrastructure/PaymentsPersistence.kt`;
- novo `payments/infrastructure/PaymentsAppendOnlyTablesConfiguration.kt`;
- migração nova;
- `docs/SPEC.md` §8.3: linhas de `PaymentFailed` e `PaymentRefunded`, "sem consumidor ainda";
- testes em `src/test/kotlin/com/zeny/hotel/payments/`.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração.

**Depende de:** nenhuma.

**Interfaces:**
- Produz:
  - `PaymentConfirmations.confirm(provider: PaymentProviderCode, providerReference: String, observation: ProviderObservation): ConfirmationOutcome`;
  - `sealed interface ProviderObservation { Paid(amount: Money, paidAt: Instant, endToEndId: String); Failed(code: String); StillPending }`;
  - `sealed interface ConfirmationOutcome { Confirmed; AlreadyConfirmed; Failed; Discrepancy(kind); Unknown }`;
  - `PaymentIntent.expire(now: Instant)`;
  - `PaymentRefunds.request(intentId: PaymentIntentId, amount: Money): PaymentRefund`, `PaymentRefunds.confirm(refundId: UUID, now: Instant)` e `PaymentRefunds.fail(refundId: UUID, code: String, now: Instant)`;
  - `PaymentIdentifiers.newServerReference(): String` (`[a-z]{32}`) e `PaymentIdentifiers.isEndToEndId(value: String): Boolean`;
  - os eventos `PaymentFailed(intentId, purpose, target, code)` e `PaymentRefunded(intentId, refundId, purpose, target, amount, refundedTotal)`.

**Critérios de aceite:**
- Todas as transições do D1 estão cobertas, as válidas e cada inválida, com `PAYMENT_INTENT_INVALID_TRANSITION`. A expiração só vale com `now ≥ expiresAt`. Teste: `PaymentIntentLifecycleTest`, de domínio, sem Spring.
- A migração aplica sobre linhas preexistentes `PENDING`, `SUCCEEDED` e `FAILED` com motivo em texto e sobre referências `MANUAL` repetidas. O banco recusa transição fora do D1, `UPDATE` em coluna fixa da intenção e da devolução, transição inválida da devolução e soma de devoluções acima do confirmado, tanto pelo dono quanto pelo papel da aplicação. `payments.confirmation_discrepancy` e `payments.refund` (só as colunas fixas) seguem as regras *append-only*. Teste: `PaymentsMigrationTest` (`@IntegrationTest`, linhas inseridas antes pela versão anterior do schema ou por SQL direto, conforme o padrão do `persistence/DatabaseMigrationsTest`).
- O `MANUAL` com referência repetida continua funcionando: duas capturas parciais da mesma caução sem NSU novo e dois recebimentos com a mesma autorização. Teste: caso novo em `PaymentConfirmationsTest`, ou num teste do `billing`, pelos casos de uso.
- Confirmação repetida com o mesmo `endToEndId` não muda o estado nem publica um segundo `PaymentSucceeded`. Duas confirmações simultâneas da mesma intenção geram uma transição e um evento. Teste: `PaymentConfirmationsTest` (`@IntegrationTest`, publicações contadas, duas threads com barreira).
- Valor diferente, `endToEndId` diferente sobre `SUCCEEDED` e pago sobre `EXPIRED`/`FAILED` → `Discrepancy`, com uma linha e sem evento. Referência desconhecida → `Unknown`. Teste: `PaymentConfirmationsTest`.
- Devolução parcial e depois total: `refundedAmount` certo e `PaymentRefunded` publicado em cada uma. Acima do disponível → `PAYMENT_REFUND_EXCEEDS_CONFIRMED`. Duas simultâneas não passam do confirmado. Teste: `PaymentRefundsTest`.
- `PaymentsApiTest` e os testes de pagamento e caução do `billing` continuam verdes.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.billing.*Payment*' --tests 'com.zeny.hotel.billing.*CardPreAuthorization*' --tests 'com.zeny.hotel.persistence.*' --no-daemon`;
  - `timeout 900 ./gradlew lint --no-daemon`.

### Task 2: Configuração cifrada por provedor, permissões e endpoints de configuração

**Objetivo:** implementar D6 e D7 (configuração e credencial) e os endpoints de configuração e de limpeza, e regenerar o contrato.

**Áreas tocadas:**
- novos `payments/domain/PaymentProviderSettings.kt`, `payments/application/PaymentProviderSettingsService.kt` (com o inicializador do boot) e `payments/application/PaymentProviderConnectionSource.kt` (porta e implementação);
- novos `payments/infrastructure/PaymentProviderSettingsPersistence.kt` e `payments/infrastructure/PaymentsProperties.kt`;
- novo `payments/web/PaymentProviderSettingsController.kt`;
- novos `payments/PaymentsPermissions.kt` e `payments/application/PaymentsPermissionsConfiguration.kt`;
- `payments/application/PaymentsAudit.kt`: o objeto sai de `PaymentIntentService.kt`, onde está hoje, e ganha os códigos novos;
- `payments/PaymentsErrorCodes.kt`;
- migração nova;
- `application.yaml`: `zeny.payments.*`, `allow-fake-provider: false`;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 10 arquivos de produção, mais a migração e o contrato gerado.

**Depende de:** nenhuma. Edita `PaymentsErrorCodes.kt` depois da Task 1, em série.

**Interfaces:**
- Consome: `PaymentProviderCode`, que já existe.
- Produz:
  - `PaymentProviderConnectionSource.current(code: PaymentProviderCode): PaymentProviderConnection?`, com `environment`, `baseUrl`, `clientId`, `clientSecret`, `connectTimeout` e `readTimeout`;
  - `IntegratedPaymentProvider`, a interface-marca que diz quais adaptadores ganham linha de configuração (`code`, `allowsProduction: Boolean`; o `MANUAL` não a implementa);
  - `PaymentsPermissions.SETTINGS_MANAGE = "payments.settings.manage"` e `INTEGRATION_MANAGE = "payments.integration.manage"`;
  - `PaymentsProperties`.

**Critérios de aceite:**
- `client_id` e `client_secret` são cifrados no banco: a coluna lida em claro não contém o valor. `GET`/`PUT` nunca devolvem o segredo, só `secretSet`. A trilha do `PUT` e da limpeza não leva segredo nem `clientId`, e o log da aplicação também não. Teste: `PaymentProviderSettingsApiTest` (`@IntegrationTest`, com um adaptador integrado só de teste, leitura de `audit.audit_entry` e captura do log).
- Regras do D6:
  - ligar sem credencial → `422 PAYMENT_PROVIDER_SETTINGS_INCOMPLETE`;
  - trocar de ambiente sem segredo novo → `422 PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE`;
  - `If-Match` obrigatório (`428`/`412`);
  - `clear-credentials` apaga, desliga e mantém o ambiente; repetir dá `200` com o mesmo `ETag` e sem nova entrada na trilha;
  - código desconhecido e `MANUAL` → `404 PAYMENT_PROVIDER_NOT_FOUND`; código fora do `pattern` → `400`;
  - adaptador com `allowsProduction = false` e `PUT` com `PRODUCTION` → `422 PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED` (adaptador integrado só de teste);
  - sem `payments.settings.manage` → `403 PERMISSION_DENIED`, e a permissão não é sensível.
  Teste: `PaymentProviderSettingsApiTest`.
- O inicializador cria a linha de cada adaptador integrado registrado e é idempotente em dois boots. Teste: `PaymentProviderSettingsInitializerTest`.
- `connectionSource.current(code)` dá `null` desligado ou sem credencial e relê depois de um `PUT`. Teste no `PaymentProviderSettingsApiTest`.
- Contrato regenerado (`./gradlew updateOpenApi`), com `environment` como `x-extensible-enum`; `check-api-breaking.sh` sem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.iam.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.shared.web.*' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 3: Porta por capacidades, provedor falso contra WireMock, registro de integração, status e métricas

**Objetivo:** implementar D5, D8, D9, D10 e D11 (matriz e ARCHITECTURE §12), mais a conversão única da resposta em `ProviderObservation`, o status por endpoint e as métricas de chamada.

**Áreas tocadas:**
- `payments/application/PaymentProviders.kt`: capacidades e seleção por propriedade;
- novos em `payments/application/`: `ProviderFailures.kt` (falhas e exceção), `ProviderObservations.kt` (conversão), `PaymentIntegrationLog.kt` (porta) e `PaymentProviderStatusService.kt`;
- novos em `payments/infrastructure/`: `PaymentProviderMessageSanitizer.kt`, `JdbcPaymentIntegrationLog.kt`, `fake/FakePspPaymentProvider.kt`, `fake/FakePspWire.kt` e `PaymentsMetrics.kt`;
- novo `payments/web/PaymentProviderStatusController.kt`;
- `PaymentsAppendOnlyTablesConfiguration.kt`;
- migração nova (`integration_call`);
- `application.yaml`;
- `docs/payments/provider-port-matrix.md`;
- `docs/ARCHITECTURE.md` §12;
- `api/openapi.yaml`, gerado;
- testes.

**Tamanho:** ~60 min; 12 arquivos de produção, mais a migração, os documentos e o contrato.

**Depende de:** Task 1 (`ProviderObservation`, `PaymentIdentifiers`); Task 2 (`PaymentProviderConnectionSource`, `IntegratedPaymentProvider`, `PaymentsPermissions`, `PaymentsProperties`).

**Interfaces:**
- Consome: as da Task 1 e as da Task 2.
- Produz:
  - `PaymentProviders.pix(): PixChargeProvider?`, `card(): TerminalProvider?`, `refunds(code: PaymentProviderCode): RefundProvider?` e `transactions(code: PaymentProviderCode): TransactionSource?`;
  - `ProviderFailure`, `PaymentProviderException`;
  - `ProviderObservations.fromCharge(charge: PixChargeStatus): ProviderObservation`;
  - `PaymentIntegrationLog.record(call: PaymentIntegrationCall)`, `lastSuccessAt(code, environment)` e `lastFailure(code, environment)`;
  - `PaymentProviderStatusService.status(code)`.

**Critérios de aceite:**
- Pelo WireMock, as chamadas diretas `createCharge`/`charge`/`refund`/`refundStatus` do `FAKE_PSP` classificam todas as linhas do D5:
  - `200`/`201` → resultado;
  - `400`/`401`/`403`/`404` permanentes;
  - `429`/`503`;
  - conexão recusada;
  - `fixedDelay` acima do `read-timeout` num `PUT`, que dá `UNKNOWN_OUTCOME`, e num `GET`, que dá `UNAVAILABLE`;
  - resposta sem campo esperado ou com dois casamentos, que dá `UNKNOWN_OUTCOME`.
  Teste: `FakePspGatewayTest`.
- `ProviderObservations.fromCharge`: cobrança paga dá `Paid` com o `endToEndId` validado; um `endToEndId` fora do padrão falha fechado. Teste no `FakePspGatewayTest` ou num teste de unidade.
- O log e o `payments.integration_call` não levam credencial, `Authorization`, corpo nem dado pessoal, e a mensagem do provedor sai saneada; a tabela é *append-only* e gravada mesmo com rollback do chamador. Teste: `FakePspLoggingTest`.
- Trava do falso: sem `zeny.payments.allow-fake-provider=true` não há bean `FAKE_PSP`, e uma seleção `pix-provider=FAKE_PSP` derruba o boot. Com a trava, o `FAKE_PSP` tem `allowsProduction = false`. A seleção vazia dá `pix()` nulo, e `refunds(code)` funciona para um código registrado mesmo fora da seleção. Teste: `PaymentProvidersSelectionTest` (`ApplicationContextRunner`) e um caso no `PaymentProviderSettingsApiTest`.
- `GET /api/v1/payment-providers/{code}/status` (`payments.integration.manage`) devolve `configured`, `enabled`, `environment`, `lastSuccessAt`, `lastFailureAt` e `lastFailureOutcome`, este como `x-extensible-enum`. Sem nenhuma chamada registrada, os instantes vêm `null`, sem `500`. Teste: `PaymentProviderStatusApiTest`.
- Métricas em `/actuator/prometheus`: `zeny_payments_provider_calls_total{provider,operation,outcome,environment}`, `zeny_payments_provider_configured{provider}`, `zeny_payments_provider_last_success_seconds{provider}` e `zeny_payments_provider_last_failure_seconds{provider}`, com `NaN` sem registro. Nenhum `HealthIndicator`, e nenhum `WARN` com o banco vazio. Teste: `PaymentsMetricsTest`, com o `com.zeny.hotel.shared.web.ActuatorExposureTest` verde.
- A matriz e a ARCHITECTURE §12 (D6, D8 e D9 com as alternativas) estão escritas, e o contrato regenerado não tem `ERR`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.shared.web.*' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.billing.*Payment*' --tests 'com.zeny.hotel.billing.*CardPreAuthorization*' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`;
  - `.github/scripts/check-api-breaking.sh`.

### Task 4: Pedidos ao provedor: envio, retry, resultado incerto, alerta e o job

**Objetivo:** implementar D4, com a tomada atômica, a conciliação, o `retry`/`dismiss` de domínio, o alerta por `notifications` (aresta nova no módulo e no `ModularityTest`), o job com ShedLock e a contagem de pedidos no status e na métrica.

**Áreas tocadas:**
- novos `payments/domain/PaymentProviderRequest.kt`, `payments/domain/PaymentRetryPolicy.kt` e `payments/infrastructure/PaymentProviderRequestPersistence.kt`;
- novos `payments/application/PaymentRequests.kt` (`enqueue`, `retry`, `dismiss`) e `payments/application/PaymentRequestSender.kt`;
- novos `payments/infrastructure/PaymentRequestJob.kt` e `payments/infrastructure/PaymentRequestsConfiguration.kt`;
- `payments/PaymentsModule.kt`;
- `PaymentProviderStatusService.kt` e `PaymentsMetrics.kt` (contagem por situação);
- migração nova (`provider_request`);
- `application.yaml`;
- `src/test/kotlin/com/zeny/hotel/ModularityTest.kt`: só o teste do `payments`;
- `docs/ARCHITECTURE.md` §13 (job) e §8.3 (credencial do PSP sem recifragem);
- `api/openapi.yaml`, se o status mudar;
- testes.

**Tamanho:** ~60 min; 9 arquivos de produção, mais a migração, os documentos e o teste de módulos.

**Depende de:** Task 1 (`PaymentRefunds`, `PaymentConfirmations`, `PaymentIdentifiers`); Task 2 (`PaymentProviderConnectionSource`, `PaymentsPermissions`); Task 3 (`PaymentProviders`, `ProviderFailure`, `PaymentIntegrationLog`, `FAKE_PSP`, `PaymentProviderStatusService`, `PaymentsMetrics`).

**Interfaces:**
- Consome: as das Tasks 1, 2 e 3.
- Produz:
  - `PaymentRequests.enqueue(operation: ProviderRequestOperation, provider: PaymentProviderCode, intentId: PaymentIntentId, refundId: UUID?): UUID`, que gera a referência pelo `PaymentIdentifiers`;
  - `PaymentRequests.retry(id: UUID)` e `PaymentRequests.dismiss(id: UUID)`;
  - `PaymentRequestSender.send(requestId: UUID): ProviderRequestStatus` e `sendDue()`.
  A E02 consome estas três.

**Critérios de aceite:**
- Pelo WireMock, com o `FAKE_PSP` e um `Clock` de teste:
  - sucesso grava o id remoto e `SENT`;
  - `503` e conexão recusada reagendam com `1 min × 2^(n−1)` até `1 h` e viram `FAILED` na 8ª tentativa;
  - `400` e `401` viram `FAILED` na hora;
  - cada passagem a `FAILED` chama `notify(INTEGRATION_FAILURE, …)` para `payments.integration.manage`, sem dado pessoal, depois do commit;
  - o resultado fica gravado se o `notifications` falhar.
  Teste: `PaymentRequestSenderTest` (`@IntegrationTest`).
- Resultado incerto:
  - um `fixedDelay` acima do `read-timeout` no `PUT /cob/{txid}` deixa a marca;
  - a tentativa seguinte faz `GET /cob/{txid}` antes de repetir;
  - com a cobrança presente, grava e não reenvia;
  - ausente, repete com o mesmo `txid`;
  - ambígua, dá `UNKNOWN_OUTCOME` sem envio.
  Teste: `PaymentRequestUncertainOutcomeTest`, com `verify` por contagem.
- Uma conciliação abandonada (`reconciling_until` no passado, `in_flight` ligado) é retomada pela tentativa seguinte, sem segunda criação. Teste: `PaymentRequestUncertainOutcomeTest`.
- `send(id)` e `sendDue()` ao mesmo tempo no mesmo pedido fazem uma única chamada de criação (`verify(1, putRequestedFor(...))`, duas threads com barreira). Teste: `PaymentRequestConcurrencyTest`.
- Sem configuração ou desligado, nada sai, nenhuma tentativa é gasta e o pedido fica `PENDING`. `retry` de `FAILED` volta a `PENDING` com a mesma referência. `dismiss` de `FAILED` → `DISMISSED`, com trilha. As transições inválidas têm `code` estável. Teste: `PaymentRequestSenderTest` e `PaymentProviderRequestTest`, de domínio.
- O status ganha a contagem de pedidos por situação, e a métrica ganha `zeny_payments_requests{provider,status}`. Teste: casos nos `PaymentProviderStatusApiTest` e `PaymentsMetricsTest`.
- `ApplicationModules.verify()` passa, com `payments` → `["shared", "notifications"]` exatos no `ModularityTest`.
- Verificação da fatia:
  - `timeout 1800 ./gradlew test --tests 'com.zeny.hotel.payments.*' --tests 'com.zeny.hotel.ModularityTest' --tests 'com.zeny.hotel.persistence.*' --tests 'com.zeny.hotel.billing.*Payment*' --no-daemon`;
  - `timeout 900 ./gradlew checkOpenApi lint --no-daemon`.
