# Matriz da porta de provedores de pagamento

Este documento é a referência da porta por capacidades do `payments` (D8 da E01 do M7, ARCHITECTURE §12.1). Ele cruza cada operação da porta com a API Pix do Banco Central e com a API pública de um adquirente Smart POS. Também traz o protocolo mínimo do provedor falso `FAKE_PSP` (D9) e os formatos de identificador que o registro de integração aceita (D10).

Fontes consultadas em 2026-11-23:

- API Pix do BCB: o repositório oficial [bacen/pix-api](https://github.com/bacen/pix-api), arquivo [`openapi.yaml`](https://github.com/bacen/pix-api/blob/master/openapi.yaml) na versão `2.11.0-rc1` do `master`, e a página publicada em [bacen.github.io/pix-api](https://bacen.github.io/pix-api/). Os padrões citados abaixo foram lidos desse arquivo.
- Estrutura do `EndToEndId` e do `rtrId`: o [Manual de Padrões para Iniciação do Pix](https://www.bcb.gov.br/estabilidadefinanceira/pix) do BCB. Este documento não foi baixado nesta etapa. A estrutura foi conferida contra os exemplos da `openapi.yaml`; veja "Formatos".
- Adquirente Smart POS: a API Orders do Mercado Pago Point (pagamento presencial em terminal, em nuvem), escolhida como exemplo de API pública. A escolha do adquirente real é a Q-13, e a E10 confere contra ele. Páginas lidas em 2026-11-23:
  - [Criar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/create-order/post);
  - [Obter order por ID](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/get-order/get);
  - [Cancelar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/cancel-order/post);
  - [Reembolsar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/refund-order/post);
  - [Pesquisar pagamentos](https://www.mercadopago.com.br/developers/pt/reference/online-payments/checkout-api-payments/search-payments/get).

  Duas URLs deram 404: `…/developers/pt/reference/integrations_api/_point_integration-api_devices_deviceid_payment-intents/post` (a API Point antiga, de payment intents) e `…/developers/pt/reference/payments/_payments_search/get`.

## Operações

| Porta (capacidade · operação) | API Pix do BCB | Smart POS (adquirente) | `FAKE_PSP` (D9) | `ITAU` (E09) | `remote_ref` gravado |
|---|---|---|---|---|---|
| `PixChargeProvider.createCharge` | `PUT /cob/{txid}` (escopo `cob.write`), resposta `201` `CobGerada` | — | `PUT /cob/{txid}` com `{"calendario":{"expiracao":s},"valor":{"original":"0.00"}}`, sem devedor | `PUT /cob/{txid}` com o mesmo corpo do falso, sem devedor; aceita qualquer `2xx`; outro `txid` ou outro valor na resposta é `UNKNOWN_OUTCOME` | o `txid` |
| `PixChargeProvider.charge` | `GET /cob/{txid}` (`cob.read`), `CobCompleta` com `status` e `pix[]` | — | `GET /cob/{txid}` | `GET /cob/{txid}`; o `404` só é `NOT_FOUND` com o `type` `…/error/CobNaoEncontrado` | o `txid` |
| `RefundProvider.refund` | `PUT /pix/{e2eid}/devolucao/{id}` (`pix.write`), corpo `{"valor":"0.00"}`, resposta `201` com `id`, `rtrId`, `valor`, `status` | `POST /v1/orders/{order_id}/refund` com `X-Idempotency-Key`, corpo vazio (reembolso total), só com a order `processed`, até 90 dias; resposta `201` | `PUT /pix/{e2eid}/devolucao/{id}` com `{"valor":"0.00"}` | `PUT /pix/{e2eid}/devolucao/{id}` com `{"valor":"0.00"}`; um `404` nunca é `NOT_FOUND` (o BCB não tipa a ausência na escrita) | o `rtrId` (na falha, o id da devolução) |
| `RefundProvider.refundStatus` | `GET /pix/{e2eid}/devolucao/{id}` (`pix.read`) | `GET /v1/orders/{order_id}`, em `transactions.refunds[]` (`id`, `transaction_id`, `amount`, `status`) | `GET /pix/{e2eid}/devolucao/{id}` | `GET /pix/{e2eid}/devolucao/{id}`; o `404` só é `NOT_FOUND` com o `type` `…/error/PixDevolucaoNaoEncontrada` | o `rtrId` (na falha, o id da devolução) |
| `TerminalProvider.startOperation` | — | `POST https://api.mercadopago.com/v1/orders` com `Authorization: Bearer`, `X-Idempotency-Key` (obrigatório; repetido em outro pedido em 24 h dá `409`), `type: point`, `external_reference` (até 64, letras, dígitos, `-` e `_`), uma transação com `payments[].amount` em texto (`"50.00"`) e `config.point.terminal_id`; resposta `201` com o `id` da order (`ORD…`) e `status` `created` | `POST /v1/orders` com `X-Idempotency-Key` e `external_reference` iguais à referência do pedido (`[a-z]{32}`), `type: point`, `config.point.terminal_id` e `transactions.payments[0].amount` em texto; a resposta de outra referência, outro terminal ou outro valor é `UNKNOWN_OUTCOME` | — | o `operationId` (o id da order só entra se tiver de 26 a 35 caracteres) |
| `TerminalProvider.operation` | — | `GET /v1/orders/{order_id}` (order dos últimos 3 meses): `status`/`status_detail` da order e de `transactions.payments[]` (`id`, `amount`, `paid_amount`, `refunded_amount`) | `GET /v1/orders/{order_id}` | — | o id da order, se couber nos formatos |
| `TerminalProvider.startOperation` com `capture = MANUAL` (pré-autorização; M7 E23) | — | **A API Orders do Point não documenta pré-autorização nem captura manual** (conferido em 2026-12-01); as Orders online do mesmo adquirente documentam `capture_mode: "manual"` e a situação `action_required`/`waiting_capture`, e o falso segue esse padrão. A E10 confere no adquirente real; sem captura manual, o adaptador recusa `MANUAL` antes do HTTP (`CAPABILITY_MISSING`), nunca a envia como venda | `POST /v1/orders` igual ao da venda, mais `capture_mode: "manual"` (a venda `AUTOMATIC` não manda o campo); a resposta ecoa o `capture_mode` (ausente = `automatic`) | — | o id da order |
| `TerminalProvider.operationsByReference` | — | busca de orders pela referência: a conciliação do resultado incerto (a escrita pode ter sido gravada); o adquirente real tem de confirmar a consistência da busca (E10) | `GET /v1/orders?external_reference=` (no falso, `{"data":[…]}`); zero, uma ou mais | — | a referência buscada |
| `TerminalProvider.cancelOperation` (cancelar a order; M7 E24) | — | `POST /v1/orders/{order_id}/cancel` com `X-Idempotency-Key`, só com `created` (`200`) ou `at_terminal` (`202`, com `x-allow-cancelable-status: at_terminal`; vale depois da notificação); fora disso, `409` | — | — | — |
| `TerminalProvider.refundOperation` (reembolso total da order; M7 E24) | — | `POST /v1/orders/{order_id}/refund` com `X-Idempotency-Key`, corpo vazio, só com a order `processed`, até 90 dias; `201` com a order e o reembolso em `transactions.refunds[]`; a recusa é `409` | — | — | o id do reembolso (`^[A-Za-z0-9_-]{1,35}$`, nunca com cara de PAN); na recusa sem id, a referência da devolução |
| `TerminalProvider.cancelOperation` da order autorizada (liberar a pré-autorização; M7 E26) | — | **A API Orders do Point não documenta cancelamento da order em `action_required`/`waiting_capture`** (conferido em 2026-12-01; a documentada só cancela `created` e `at_terminal`, linha acima); as Orders online documentam o cancelamento da order autorizada, e o falso segue esse padrão. A E10 confere no adquirente real; um `409` do cancelamento termina o pedido `SENT` sem alerta (E23) | `POST /v1/orders/{order_id}/cancel` com `X-Idempotency-Key` = o `cancelId`; a order `action_required`/`waiting_capture` responde `200` com a order `canceled` | — | o id da order |
| `TerminalProvider.captureOperation` (captura total ou parcial da pré-autorização; M7 E26) | — | **A API Orders do Point não documenta captura** (conferido em 2026-12-01); as Orders online do mesmo adquirente documentam a captura manual (`capture_mode: "manual"`), só total, e o falso a estende à parcial (a E10 confere). **Custo sobre a D8:** só é alcançado com `capture = MANUAL`; o adaptador sem captura manual recusa com `CAPABILITY_MISSING` antes do HTTP | `POST /v1/orders/{order_id}/capture` com `X-Idempotency-Key` = o `captureId` e corpo `{"transactions":{"payments":[{"amount":"300.00"}]}}`; `200` com a order `processed`/`accredited`, `capture_mode: manual`, `total_amount` = o pré-autorizado e o pagamento único `processed` com `amount` = o capturado; `409` = não capturável (`NotCapturable`); outra order, outro valor capturado, captura automática ou outro status é `UNKNOWN_OUTCOME`; o `card.first_digits` nunca é lido | — | o id da order |
| `TransactionSource.transactions` | `GET /pix?inicio=…&fim=…` (`pix.read`), os Pix recebidos no período | `GET /v1/payments/search` com `range` (`date_created`, `date_approved`…), `begin_date`/`end_date`, `sort`/`criteria` e `paging` (intervalo abaixo de 365 dias; só os últimos 12 meses) | `GET /pix?inicio=&fim=&paginacao.paginaAtual=` e `GET /v1/payments/search?range=date_approved&begin_date=&end_date=&offset=&limit=` (E05, feito) | só `GET /pix?inicio=&fim=&paginacao.paginaAtual=&paginacao.itensPorPagina=100`, como o falso; o horário com qualquer offset | `NULL` (leitura sem referência remota; o `correlationRef` é o id da execução) |

Leitura da resposta (a mesma no falso, no `ITAU` e, na E10, no adquirente real; o fio comum está em `src/main/kotlin/com/zeny/hotel/payments/infrastructure/wire/PixApiWire.kt`):

- Situações da cobrança na API Pix: `ATIVA`, `CONCLUIDA`, `REMOVIDA_PELO_USUARIO_RECEBEDOR` e `REMOVIDA_PELO_PSP`. A porta usa `ACTIVE`, `COMPLETED`, `REMOVED_BY_RECEIVER` e `REMOVED_BY_PROVIDER`. O BCB diz que a situação é a do registro, não a da validade: uma cobrança vencida continua `ATIVA`. Quem expira a intenção é a E02, depois de consultar o provedor.
- `ProviderObservations.fromCharge` é a conversão única para a confirmação:
  - `COMPLETED` dá `Paid` (valor, horário e `endToEndId` do único item de `pix[]`);
  - `ACTIVE` dá `StillPending`;
  - as remoções dão `Failed`, com os códigos estáveis `CHARGE_REMOVED_BY_RECEIVER` e `CHARGE_REMOVED_BY_PROVIDER`.
- Situações da devolução: `EM_PROCESSAMENTO`, `DEVOLVIDO` e `NAO_REALIZADO`. O `motivo` da recusa é texto livre e nunca é lido.
- Falha fechado (`UNKNOWN_OUTCOME`), sem confirmar nada, quando:
  - falta um campo esperado;
  - o `txid` ou o `id` da resposta não é o pedido;
  - o valor é diferente do pedido numa escrita;
  - a situação é desconhecida;
  - uma cobrança `CONCLUIDA` não traz exatamente um item em `pix[]`, ou um item é de outro `txid`;
  - um `ATIVA` traz pagamento;
  - o `endToEndId` ou o `rtrId` está fora do padrão.
- O corpo de uma resposta de erro nunca é interpretado nem registrado: o `detail` e o `title` do RFC 7807 podem ecoar o cabeçalho `Authorization` ou o nome do pagador. A exceção e a linha de log levam só a falha estável, o status HTTP e a operação.

### O Itaú (`ITAU`, E09)

O PSP Pix do hotel (D1) fala a API Pix padrão do BCB: o adaptador (`src/main/kotlin/com/zeny/hotel/payments/infrastructure/itau/ItauPixProvider.kt`) usa o mesmo fio do `FAKE_PSP` e muda só o transporte e a autenticação. Fontes: o `openapi.yaml` do BCB (2.11.0-rc1, lido de novo em 2026-12-04) e o que é público do Itaú; o portal do Itaú (`devportal.itau.com.br`) não abriu (só com login e JavaScript, e `502` na leitura automática), e o usuário decidiu seguir pelo padrão do BCB, com a conferência na E36.

- **Transporte:** mTLS em toda chamada (token e API), com o certificado de cliente que o Itaú emite, pelo SSL bundle `zeny.payments.itau.ssl-bundle` (ADR 0028). Sem o bundle, `NOT_CONFIGURED` sem chamar nada.
- **Token:** `POST` na URL do token do ambiente (`zeny.payments.itau.*-token-url`) com `grant_type=client_credentials`, `client_id` e `client_secret` no corpo do formulário; a resposta precisa de `access_token`, `token_type` `Bearer` e `expires_in` de 1 s a 1 dia (senão `SERVER_ERROR`). `400` e `401` do token são `UNAUTHORIZED`, `403` é `FORBIDDEN`, o resto `SERVER_ERROR`; nenhuma falha do token é `UNKNOWN_OUTCOME`, porque nada foi gravado. O token fica em cache até 60 s antes de vencer e cai no `401` da API; cada pedido de token é uma linha `token` no registro de integração.
- **Prazo:** o token e a chamada à API cabem juntos em `connect-timeout + read-timeout`, corpo incluído (o contrato de tempo das escritas, §12.2). O prazo que acaba antes do envio é `UNAVAILABLE`, nunca `UNKNOWN_OUTCOME`.
- **`404`:** o servidor só aceita a ausência com o `type` do BCB do recurso (`CobNaoEncontrado`, `PixDevolucaoNaoEncontrada`); um `404` sem ele (rota, gateway, `NaoEncontrado` genérico) é `SERVER_ERROR`, para nunca liberar reenvio nem vencimento sem prova. O `type` é o único campo de um erro que o servidor lê, comparado com uma lista fixa e nunca registrado.
- **Webhook:** desligado (`acceptsWebhook` falso; decisão do usuário em 2026-12-04, ADR 0028). O BCB diz que o callback `{webhookUrl}/pix` é "protegido por uma camada de autenticação mTLS", e a cadeia do webhook do servidor não verifica certificado de cliente; o `ITAU` confirma só pelo job `payments-pix-checks`, com `zeny.payments.pix.min-check-delay` e `checks.interval` de 10 s. O segredo do webhook dele é `422 PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED`.
- **A conferir na E36** (homologação): os escopos (`cob.write`, `cob.read`, `pix.write`, `pix.read`) e se o Itaú os pede no formulário; cabeçalhos próprios (`x-itau-apikey`, `x-itau-correlationID`); as URLs da sandbox; o formato dos erros (o `type` do `404`); se um segundo `PUT /cob/{txid}` com a cobrança `ATIVA` é idempotente; a estrutura do `endToEndId` e do `rtrId`; o expurgo de cobranças antigas (`SENT` + `NOT_FOUND`); e o limite de consultas do `GET /cob/{txid}` com a cadência de 10 s. O extrato CSV do Itaú não foi mapeado: a fonte pela porta (`GET /pix`) basta para a conciliação.

### O terminal no `FAKE_PSP` (E18)

`PaymentProviders.terminals(code)` acha o adaptador de terminal pelo código do provedor da intenção, escolhido ou não (`card()` segue `zeny.payments.card-provider` e vale só para operações novas, como `pix()`).

Mapeamento fechado, **pela situação da order**:

| Situação da order | `TerminalOperationState` | Final |
|---|---|---|
| `created`, `at_terminal` | `PENDING` (uma recusa de pagamento dentro dela não decide nada) | não |
| `processed`, com exatamente um pagamento `processed` (tentativas `rejected` ou `failed` anteriores na mesma order não contam; qualquer outra situação de pagamento, como `in_process`, `refunded` ou `action_required`, torna a resposta `UNKNOWN_OUTCOME`) | `APPROVED`, com o `TerminalPayment` | sim |
| `failed` | `DECLINED` | sim |
| `canceled`, `expired` | `CANCELED` | sim |
| `refunded`, com exatamente um pagamento `processed` ou `refunded` e o reembolso único dele `processed`, do valor inteiro do pagamento (E24) | `REFUNDED`, com o `TerminalPayment` e o `TerminalRefund` | sim |
| `action_required` com `status_detail: waiting_capture`, `capture_mode: manual` ecoado e exatamente um pagamento `action_required`/`waiting_capture` (pré-autorização, E23) | `AUTHORIZED`, com o `TerminalPayment` | **não** (a order espera a captura ou o cancelamento) |
| qualquer outra (inclusive qualquer outro `action_required`) | `UNKNOWN_OUTCOME` | — |

Também é `UNKNOWN_OUTCOME`: campo fora do formato, `processed` sem pagamento `processed`, pagamento `processed` numa order não `processed`, id de order ou de pagamento com cara de número de cartão. Na busca por referência, uma order que não se entende faz a resposta inteira falhar. A bandeira (`payment_method.id`, em maiúsculas e com `_` virando espaço), os 4 últimos (`card.last_digits`) e a autorização (`authorization_code`, em maiúsculas) saem normalizados para os formatos do M3; fora deles, nulos, e nunca derrubam a confirmação. O `card.first_digits` e qualquer outro campo nunca são lidos. O valor do pagamento é o `amount`, nunca o `paid_amount`.

Pré-autorização (E23): `NewTerminalOperation.capture = MANUAL` manda `capture_mode: "manual"`; a resposta ecoa o `capture_mode` (ausente é `automatic`; outro valor é `UNKNOWN_OUTCOME`). Uma order de `capture_mode` diferente do pedido, na escrita, é `UNKNOWN_OUTCOME`, como outra referência, outro terminal ou outro valor; `action_required`/`waiting_capture` sem `capture_mode: manual`, com outro `status_detail` ou com dois pagamentos também. O `card.first_digits` continua nunca lido. A verificação da venda (`TerminalOperationChecks`) não aceita a order `MANUAL` ou `AUTHORIZED`: segura-a como `MISMATCH`.

O servidor grava o apelido do terminal (`zeny.payments.smart-pos.terminals`: apelido para id no adquirente, validado no boot); o id remoto é o `config.point.terminal_id`.

Casa e o que a E10 e a E05 conferem:

- `startOperation`/`operation` têm o par criar/consultar da API Orders. O id gerado pelo servidor (`[a-z]{32}`) cabe no `external_reference` (até 64 caracteres) e serve de `X-Idempotency-Key`, que é a mesma referência idempotente da D4. A semântica real do `X-Idempotency-Key` (repetir com a mesma chave devolve a mesma order?) e a consistência da busca por `external_reference` ficam para a E10, contra o adquirente real.
- O Smart POS tem caminho próprio de confirmação, como o TEF: não passa pelo `ProviderObservations.fromCharge` do Pix (evita o falso `DIFFERENT_END_TO_END_ID`); a confirmação é da consulta da operação (`TerminalOperationChecks`, E18), que grava a venda em `payments.card_transaction` (`SMART_POS`, `PROVIDER`, com o `id` do pagamento em `provider_payment_id`) só quando a order casa com a intenção (referência, terminal e valor da order e do pagamento); a que não casa segura a intenção (ARCHITECTURE §12.2, "Cartão Smart POS (M7 E18)").
- O valor vai em texto com duas casas, como no Pix. `transactions(from, to, correlationRef)` (E05) lê o Pix pela `GET /pix?inicio=&fim=` (paginada por `paginacao.paginaAtual`/`itensPorPagina`/`quantidadeDePaginas`; só o `endToEndId` é obrigatório no item, o `txid` pode faltar: Pix direto na chave) e o cartão pela pesquisa de pagamentos por período (`range=date_approved`, `begin_date`/`end_date`, `offset`/`limit`, `paging.total`), com os pagamentos aprovados no período em `approved`, `refunded` ou `charged_back` (os outros ficam fora), sempre com o `transaction_amount` original (o `transaction_amount_refunded` não é lido) e o `date_approved`; o `external_reference` vira `ourReference`. **A chave do cartão é o id do pagamento** (`results[].id`); a E10 confere se é o mesmo de `transactions.payments[].id` da order. Até 100 itens por página e 50 páginas por fonte; item fora do formato, mais de 50 páginas ou o prazo total `zeny.payments.reconciliation.read-deadline` estourado falham a leitura inteira, sem resultado parcial. O falso e os adaptadores reais seguem a mesma porta; o extrato CSV (`StatementCsvParser`) produz o mesmo `ProviderTransaction`.

Notas para as etapas seguintes:

- O id remoto da order (`ORD` + letras maiúsculas e dígitos) é um formato próprio do `CHECK` do `remote_ref` desde a `V2026_11_27_1300` (E18), nas duas tabelas; como os outros, nunca é gravado com cara de número de cartão.
- A devolução de cartão é pelo id da order, não por `endToEndId`. A API documenta só o reembolso total (corpo vazio), e o reembolso parcial pode ser recusado (`unsupported_partially_refunds`): **decidido na E24** pela porta do terminal (`TerminalProvider.refundOperation`, só total, uma devolução por venda), com a devolução da E16 (ARCHITECTURE §12.2, "Estorno Smart POS (M7 E24)"); descartadas uma capacidade própria e a extensão do `RefundProvider` pelo id da order.
- Os reembolsos da order (`transactions.refunds[]`, E24): nenhum ou um (`id`, `amount`, `status`: `processed` é devolvido; `in_process` e `pending`, em andamento; `failed` e `rejected`, não feito); mais de um, ou fora do formato, é `UNKNOWN_OUTCOME`; o `transaction_id` não é lido. Numa order `processed`, o reembolso só pode estar em andamento ou recusado. O pagamento `refunded` dentro da order `refunded` é situação conhecida desde a E24; a E10 confere o formato real (o pagamento reembolsado e o `refunded_amount`).
- Cancelar a order (`created` ou `at_terminal`) entrou na porta na E24 (`TerminalProvider.cancelOperation`); o cancelamento da pré-autorização Smart POS a reaproveita na E23.
- Vários pagamentos numa order (E05 e E10): o falso só entende o único `processed` com tentativas `rejected` ou `failed`; dois `processed`, ou um pagamento em outra situação, é `UNKNOWN_OUTCOME`, e a intenção (pendente, vencida ou confirmada) fica segura como `UNKNOWN_STATE` ao fim da janela. A E10 confere o formato real de vários pagamentos numa order (segundo cartão, pagamento parcial) e a E05 concilia as seguras.
- `date_approved` (E10): o falso só lê o instante com `Z`; um offset (`-03:00`) cai em `UNKNOWN_OUTCOME`. A E10 confere o formato do adquirente real.
- Limite de dígitos (E10): o `CHECK` aceita o id do pagamento (`^[A-Z0-9]{1,40}$`) e o da order (`^ORD[0-9A-Z]{1,32}$`) sem limite de dígitos, e o servidor só recusa o que tem cara de número de cartão; a E10 decide se o formato real pede um limite (como os 12 dígitos do NSU), sem mudar o `CHECK` agora.
- Volume de consultas (E10): a verificação consulta cada order pela cadência (30 s a 30 min) e segue consultando a intenção confirmada a cada 30 min por 1 dia (cerca de 48 consultas por venda, inclusive com `polling-enabled=false`), além do aprovado tardio da vencida; a cota e o limite de taxa do `GET /v1/orders/{id}` no adquirente real ficam para a E10 conferir.

## Formatos

| Identificador | Padrão usado no servidor | Padrão na `openapi.yaml` do BCB | Situação |
|---|---|---|---|
| `txid` de cobrança imediata | gerado pelo servidor: `[a-z]{32}`; aceito do provedor: `[a-zA-Z0-9]{26,35}` | `TxId`: `[a-zA-Z0-9]{26,35}` | Confirmado. |
| id da devolução | gerado pelo servidor: `[a-z]{32}` | `DevolucaoId`: `[a-zA-Z0-9]{1,35}` | Confirmado: o do servidor cabe no do BCB. |
| `endToEndId` | `^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$` (`E`, ISPB, data e hora `AAAAMMDDHHmm`, 11 caracteres) | `EndToEndId`: `[a-zA-Z0-9]{32}` | Estrutura mais estrita que a da `openapi.yaml`. Todos os exemplos de 32 caracteres do arquivo casam com ela; dois exemplos têm 34 caracteres e violam o próprio `maxLength` do BCB. A estrutura vem do manual de iniciação, não baixado nesta etapa. A E09 confirma na homologação do PSP escolhido. |
| id da order | `^ORD[0-9A-Z]{1,32}$` (`ProviderIds.isOrderId`), nunca com cara de número de cartão | `id` da order do adquirente (`ORD…`) | Formato do adquirente de referência; a E10 confere com o real. |
| id do pagamento | `^[A-Z0-9]{1,40}$`, nunca com cara de número de cartão | `transactions.payments[].id` | Idem. |
| id do terminal no adquirente | `^[A-Za-z0-9_-]{1,64}$` | `config.point.terminal_id` | Pode passar de 32 caracteres e de 12 dígitos; o apelido (`^[A-Z0-9_-]{1,32}$`, até 12 dígitos) é o que vai para a venda. |
| `rtrId` | `^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$` | `rtrId`: `[a-zA-Z0-9]{32}` | Mesma observação do `endToEndId`. Todos os exemplos do arquivo casam com a estrutura. |

O padrão adotado para o `endToEndId` e o `rtrId` não é o tipo da `openapi.yaml`. O arquivo do BCB (`bacen/pix-api`) tipa `EndToEndId` e `rtrId` como `[a-zA-Z0-9]{32}`. O servidor segue a estrutura do Manual de Padrões para Iniciação do Pix (`E` ou `D`, ISPB, `yyyyMMddHHmm` e 11 caracteres), mais estrita, por causa da RNF-10: um identificador que entra numa coluna própria e numa confirmação tem formato fechado. A estrutura é confirmada com o PSP real na homologação do Itaú (E36: a E09 não teve acesso ao portal); até lá, um identificador fora dela falha fechado.

O `CHECK` de `payments.integration_call.remote_ref` lista os quatro formatos. Na prática, ele aceita qualquer alfanumérico de 26 a 35 caracteres, porque o ramo do `txid` (`[a-zA-Z0-9]{26,35}`) engloba os outros três. O adaptador só grava um `remote_ref` que passe num dos quatro formatos; fora deles, vai `NULL`. Um `endToEndId` ou `rtrId` fora da estrutura estrita na resposta do provedor é `UNKNOWN_OUTCOME`, nunca uma confirmação.

## Autenticação

- **API Pix real:** OAuth2 com credenciais do cliente (`clientCredentials`, com escopos como `cob.write`, `cob.read`, `pix.write` e `pix.read`) sobre mTLS com o certificado emitido pelo PSP. No `ITAU` (E09), o `clientId` e o segredo ficam na credencial da D6 (cifrada no banco) e o certificado com a chave no SSL bundle do Spring, de um Docker secret (ADR 0028).
- **Smart POS (Mercado Pago):** o *access token* do painel do desenvolvedor em `Authorization: Bearer`, mais `X-Idempotency-Key` em toda escrita (criar, cancelar e reembolsar). Isso cabe no `clientId`/segredo da D6 se a E03 guardar o token como segredo.
- **`FAKE_PSP`:** `Authorization: Bearer` + Base64 URL-safe sem preenchimento de `clientId:clientSecret`, sem fluxo OAuth. É o que o WireMock do gate (E12) deve conferir.

## TEF (M7 E03)

O TEF não é um provedor integrado: não está em nenhuma coluna da matriz acima, não tem linha em `payments.provider_settings` nem credencial, e nenhuma operação da porta o atende (`RefundProvider`, `TerminalProvider` e `TransactionSource` não o implementam; o estorno do TEF não tem linha na matriz: é a devolução da E16 sem provedor, com `refundSupport` `SUPPORTED` na venda e na captura confirmadas desde a E25). Ele é o provedor `TEF` de `PaymentProviderCode`, ligado por `zeny.payments.tef.enabled`: o cliente executa a venda no terminal e a reporta por `PaymentsApi.reportCardResult` (ARCHITECTURE §12.2, "Cartão TEF (M7 E03)"); o estorno é feito no terminal e reportado por `PaymentsApi.reportCardRefundResult`, no prazo `zeny.payments.tef.intent-validity` (ARCHITECTURE §12.2, "Estorno TEF (M7 E25)").

## O que entra depois

- Cancelar ou remover uma cobrança (`PATCH /cob/{txid}` com `status` `REMOVIDA_PELO_USUARIO_RECEBEDOR`) e a cobrança com vencimento (`cobv`): quando houver chamador.
- Captura, cancelamento e renovação de pré-autorização de cartão: a captura e a liberação no TEF entraram na E19 (ARCHITECTURE §12.2, "Pré-autorização TEF (M7 E19)"), e a renovação no TEF é uma pré-autorização nova reportada pelo cliente mais a liberação da antiga; a pré-autorização no Smart POS entra na E23; o cancelamento, na E24.
- Cobrança sobre token de cartão (RF-PAG-04): depois da E03.
- OAuth2 com credenciais do cliente e mTLS com certificado, que a API Pix real exige: feito na E09 (`ITAU`).
- Transações do período (`TransactionSource`) no `FAKE_PSP`: feito na E05 (Task 1).
- Webhook da API Pix (`PUT /webhook/{chave}`, callback com mTLS): E02. Pela H3 do M7, o corpo do webhook é só um aviso, e o pagamento só é registrado depois da consulta pela porta.
- Webhook do terminal (`POST /api/v1/payments/webhooks/{code}/terminal`, notificação de order com `data.id`): E22. Mesmo segredo do webhook Pix e mesma regra da H3: o corpo é só um aviso, e a operação só é confirmada pela consulta da order (`TerminalProvider.operation`). O esquema de autenticação do adquirente real (assinatura do corpo, segredo no cabeçalho ou lista de IPs) e o formato exato da notificação ficam a conferir na E10 (Q-13); o `FAKE_PSP` não assina nada. O `data.id` do aviso passa pela guarda de PAN (`@NoCardNumber`): um id de order com uma sequência de dígitos com cara de número de cartão recebe `400 CARD_NUMBER_NOT_ACCEPTED`, e o provedor real pode ler o `400` como falha e desativar o webhook; a E10 confere o formato real dos ids.

## Token de cartão para garantia (E20)

O `payments` guarda o token reutilizável que o componente do provedor gera para garantia de reserva (ARCHITECTURE §12.2, "Token de cartão para garantia (M7 E20)"); a porta não tem operação de tokenização nem de cobrança sobre o token (a E04 e o M8 acrescentam uma capacidade nova), e o servidor **não chama o provedor** ao registrar. O que a E10 confere contra o adquirente real:

- O **tipo de token**: o token de uso único (o de um pagamento) não serve para garantia; é preciso o token reutilizável (cartão salvo / cliente) e que o adquirente real o ofereça.
- O **formato real do token** contra a regra de PAN do `NewCardToken`: o token com `_`, `.` ou `:` trocados por espaço que passa no Luhn, ou com 13 ou mais dígitos contíguos, é recusado como número de cartão (`400 CARD_NUMBER_NOT_ACCEPTED`). A regra **falha fechada**: se o formato do provedor tiver uma sequência longa de dígitos, a regra muda na E10 com o formato à vista, nunca no escuro. O formato aceito hoje é `^[A-Za-z0-9_.:-]{8,255}$`.
- A **validação do token no provedor** (o cartão salvo existe e está ativo) e a **origem do provedor** do token: hoje é o de `zeny.payments.card-provider` com conexão, e só o `FAKE_PSP` emite token; um hotel só com TEF não guarda token. A E10 decide entre o código do provedor vindo no corpo e conferido, e uma seleção própria de tokenização.
- O ambiente (homologação ou produção) fica gravado com o token: um token de homologação não serve em produção.
