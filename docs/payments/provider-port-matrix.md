# Matriz da porta de provedores de pagamento

Este documento é a referência da porta por capacidades do `payments` (D8 da E01 do M7, ARCHITECTURE §12.1). Ele cruza cada operação da porta com a API Pix do Banco Central e com a API pública de um adquirente Smart POS. Também traz o protocolo mínimo do provedor falso `FAKE_PSP` (D9) e os formatos de identificador que o registro de integração aceita (D10).

Fontes consultadas em 2026-11-23:

- API Pix do BCB: o repositório oficial [bacen/pix-api](https://github.com/bacen/pix-api), arquivo [`openapi.yaml`](https://github.com/bacen/pix-api/blob/master/openapi.yaml) na versão `2.11.0-rc1` do `master`, e a página publicada em [bacen.github.io/pix-api](https://bacen.github.io/pix-api/). Os padrões citados abaixo foram lidos desse arquivo.
- Estrutura do `EndToEndId` e do `rtrId`: o [Manual de Padrões para Iniciação do Pix](https://www.bcb.gov.br/estabilidadefinanceira/pix) do BCB. Este documento não foi baixado nesta etapa. A estrutura foi conferida contra os exemplos da `openapi.yaml`; veja "Formatos".
- Adquirente Smart POS: a API Orders do Mercado Pago Point (pagamento presencial em terminal, em nuvem), escolhida como exemplo de API pública. A escolha do adquirente real é a Q-13, e a E03 confere contra ele. Páginas lidas em 2026-11-23:
  - [Criar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/create-order/post);
  - [Obter order por ID](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/get-order/get);
  - [Cancelar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/cancel-order/post);
  - [Reembolsar order](https://www.mercadopago.com.br/developers/pt/reference/in-person-payments/point/orders/refund-order/post);
  - [Pesquisar pagamentos](https://www.mercadopago.com.br/developers/pt/reference/online-payments/checkout-api-payments/search-payments/get).

  Duas URLs deram 404: `…/developers/pt/reference/integrations_api/_point_integration-api_devices_deviceid_payment-intents/post` (a API Point antiga, de payment intents) e `…/developers/pt/reference/payments/_payments_search/get`.

## Operações

| Porta (capacidade · operação) | API Pix do BCB | Smart POS (adquirente) | `FAKE_PSP` (D9) | `remote_ref` gravado |
|---|---|---|---|---|
| `PixChargeProvider.createCharge` | `PUT /cob/{txid}` (escopo `cob.write`), resposta `201` `CobGerada` | — | `PUT /cob/{txid}` com `{"calendario":{"expiracao":s},"valor":{"original":"0.00"}}`, sem devedor | o `txid` |
| `PixChargeProvider.charge` | `GET /cob/{txid}` (`cob.read`), `CobCompleta` com `status` e `pix[]` | — | `GET /cob/{txid}` | o `txid` |
| `RefundProvider.refund` | `PUT /pix/{e2eid}/devolucao/{id}` (`pix.write`), corpo `{"valor":"0.00"}`, resposta `201` com `id`, `rtrId`, `valor`, `status` | `POST /v1/orders/{order_id}/refund` com `X-Idempotency-Key`, corpo vazio (reembolso total), só com a order `processed`, até 90 dias; resposta `201` | `PUT /pix/{e2eid}/devolucao/{id}` com `{"valor":"0.00"}` | o `rtrId` (na falha, o id da devolução) |
| `RefundProvider.refundStatus` | `GET /pix/{e2eid}/devolucao/{id}` (`pix.read`) | `GET /v1/orders/{order_id}`, em `transactions.refunds[]` (`id`, `transaction_id`, `amount`, `status`) | `GET /pix/{e2eid}/devolucao/{id}` | o `rtrId` (na falha, o id da devolução) |
| `TerminalProvider.startOperation` | — | `POST https://api.mercadopago.com/v1/orders` com `Authorization: Bearer`, `X-Idempotency-Key` (obrigatório; repetido em outro pedido em 24 h dá `409`), `type: point`, `external_reference` (até 64, letras, dígitos, `-` e `_`), uma transação com `payments[].amount` em texto (`"50.00"`) e `config.point.terminal_id`; resposta `201` com o `id` da order (`ORD…`) e `status` `created` | E03 | E03 |
| `TerminalProvider.operation` | — | `GET /v1/orders/{order_id}` (order dos últimos 3 meses): `status`/`status_detail` da order e de `transactions.payments[]` (`id`, `amount`, `paid_amount`, `refunded_amount`) | E03 | E03 |
| (cancelar, sem operação na porta ainda) | `PATCH /cob/{txid}` para `REMOVIDA_PELO_USUARIO_RECEBEDOR` | `POST /v1/orders/{order_id}/cancel` com `X-Idempotency-Key`, só com `created` (`200`) ou `at_terminal` (`202`, com `x-allow-cancelable-status: at_terminal`; vale depois da notificação); fora disso, `409` | — | — |
| `TransactionSource.transactions` | `GET /pix?inicio=…&fim=…` (`pix.read`), os Pix recebidos no período | `GET /v1/payments/search` com `range` (`date_created`, `date_approved`…), `begin_date`/`end_date`, `sort`/`criteria` e `paging` (intervalo abaixo de 365 dias; só os últimos 12 meses) | E05 | E05 |

Leitura da resposta (a mesma no falso e, na E09 e na E10, nos adaptadores reais):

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

### Onde a porta casa com o Smart POS e o que a E03 e a E05 ajustam

Casa:

- `startOperation`/`operation` têm o par criar/consultar da API Orders.
- O id gerado pelo servidor (`[a-z]{32}`) cabe no `external_reference` (até 64 caracteres) e serve de `X-Idempotency-Key`, que é a mesma referência idempotente da D4.
- O valor vai em texto com duas casas, como no Pix.
- `transactions(from, to)` casa com a pesquisa de pagamentos por período.

A E03 e a E05 terão de ajustar (notas, sem mudança na porta nesta etapa):

- O id remoto da order (`ORD` + dígitos) não está entre os quatro formatos do `CHECK` do `remote_ref` (ele só casaria com o ramo do `txid` se tivesse de 26 a 35 caracteres): a E03 acrescenta o formato da order, ou grava `NULL`.
- `TerminalOperationState` (`PENDING`, `APPROVED`, `DECLINED`, `CANCELED`) é um esboço. A order tem `created`, `at_terminal`, `processed`, `canceled` e `refunded`, entre outras, e a página não lista todas. A E03 fecha o mapeamento contra a API real e trata situação desconhecida como `UNKNOWN_OUTCOME`.
- `NewTerminalOperation` precisa do `terminal_id` do adquirente (`config.point.terminal_id`); o formato dele é da E03.
- A devolução de cartão é pelo id da order, não por `endToEndId`. A API documenta só o reembolso total (corpo vazio), e o reembolso parcial pode ser recusado (`unsupported_partially_refunds`). O `RefundProvider` de hoje é do Pix (`NewProviderRefund` com `endToEndId`): a E03/E04 decide entre uma variante para cartão e uma capacidade própria.
- Cancelar a order (`created` ou `at_terminal`) não tem operação na porta: entra na E03/E04, junto com a captura e a renovação da pré-autorização.
- A resposta traz `card.first_digits` e `card.last_digits`. Pela RNF-10, o adaptador nunca grava nem registra esses campos (só a referência curta).
- A confirmação de cartão pede a variante de `Paid` com o id do pagamento e o terminal (nota da E03 no plano). O TEF da E03 não usa essa variante: não há provedor a consultar, e a confirmação vem do reporte do cliente (`PaymentsApi.reportCardResult`), fora do `ProviderObservations` do Pix (evita o falso `DIFFERENT_END_TO_END_ID`); a variante de `Paid` fica para o Smart POS da E18. A pesquisa de pagamentos devolve campos de conciliação (`transaction_amount`, `transaction_amount_refunded`, `date_approved`, `external_reference`) que a E05 mapeia em `ProviderTransaction`.

## Formatos

| Identificador | Padrão usado no servidor | Padrão na `openapi.yaml` do BCB | Situação |
|---|---|---|---|
| `txid` de cobrança imediata | gerado pelo servidor: `[a-z]{32}`; aceito do provedor: `[a-zA-Z0-9]{26,35}` | `TxId`: `[a-zA-Z0-9]{26,35}` | Confirmado. |
| id da devolução | gerado pelo servidor: `[a-z]{32}` | `DevolucaoId`: `[a-zA-Z0-9]{1,35}` | Confirmado: o do servidor cabe no do BCB. |
| `endToEndId` | `^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$` (`E`, ISPB, data e hora `AAAAMMDDHHmm`, 11 caracteres) | `EndToEndId`: `[a-zA-Z0-9]{32}` | Estrutura mais estrita que a da `openapi.yaml`. Todos os exemplos de 32 caracteres do arquivo casam com ela; dois exemplos têm 34 caracteres e violam o próprio `maxLength` do BCB. A estrutura vem do manual de iniciação, não baixado nesta etapa. A E09 confirma na homologação do PSP escolhido. |
| `rtrId` | `^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$` | `rtrId`: `[a-zA-Z0-9]{32}` | Mesma observação do `endToEndId`. Todos os exemplos do arquivo casam com a estrutura. |

O padrão adotado para o `endToEndId` e o `rtrId` não é o tipo da `openapi.yaml`. O arquivo do BCB (`bacen/pix-api`) tipa `EndToEndId` e `rtrId` como `[a-zA-Z0-9]{32}`. O servidor segue a estrutura do Manual de Padrões para Iniciação do Pix (`E` ou `D`, ISPB, `yyyyMMddHHmm` e 11 caracteres), mais estrita, por causa da RNF-10: um identificador que entra numa coluna própria e numa confirmação tem formato fechado. A estrutura é confirmada com o PSP real na E09; até lá, um identificador fora dela falha fechado.

O `CHECK` de `payments.integration_call.remote_ref` lista os quatro formatos. Na prática, ele aceita qualquer alfanumérico de 26 a 35 caracteres, porque o ramo do `txid` (`[a-zA-Z0-9]{26,35}`) engloba os outros três. O adaptador só grava um `remote_ref` que passe num dos quatro formatos; fora deles, vai `NULL`. Um `endToEndId` ou `rtrId` fora da estrutura estrita na resposta do provedor é `UNKNOWN_OUTCOME`, nunca uma confirmação.

## Autenticação

- **API Pix real:** OAuth2 com credenciais do cliente (`clientCredentials`, com escopos como `cob.write`, `cob.read`, `pix.write` e `pix.read`) sobre mTLS com o certificado emitido pelo PSP. A credencial da D6 ainda não guarda certificado: isso entra na E09.
- **Smart POS (Mercado Pago):** o *access token* do painel do desenvolvedor em `Authorization: Bearer`, mais `X-Idempotency-Key` em toda escrita (criar, cancelar e reembolsar). Isso cabe no `clientId`/segredo da D6 se a E03 guardar o token como segredo.
- **`FAKE_PSP`:** `Authorization: Bearer` + Base64 URL-safe sem preenchimento de `clientId:clientSecret`, sem fluxo OAuth. É o que o WireMock do gate (E12) deve conferir.

## TEF (M7 E03)

O TEF não é um provedor integrado: não está em nenhuma coluna da matriz acima, não tem linha em `payments.provider_settings` nem credencial, e nenhuma operação da porta o atende (`RefundProvider`, `TerminalProvider` e `TransactionSource` não o implementam; `refundSupport` do TEF é `NOT_SUPPORTED` até a E19). Ele é o provedor `TEF` de `PaymentProviderCode`, ligado por `zeny.payments.tef.enabled`: o cliente executa a venda no terminal e a reporta por `PaymentsApi.reportCardResult` (ARCHITECTURE §12.2, "Cartão TEF (M7 E03)").

## O que entra depois

- Cancelar ou remover uma cobrança (`PATCH /cob/{txid}` com `status` `REMOVIDA_PELO_USUARIO_RECEBEDOR`) e a cobrança com vencimento (`cobv`): quando houver chamador.
- Captura, cancelamento e renovação de pré-autorização de cartão: E03 e E04.
- Cobrança sobre token de cartão (RF-PAG-04): depois da E03.
- OAuth2 com credenciais do cliente e mTLS com certificado, que a API Pix real exige: E09.
- Terminal (`TerminalProvider`) e transações do período (`TransactionSource`) no `FAKE_PSP`: E03 e E05.
- Webhook da API Pix (`PUT /webhook/{chave}`, callback com mTLS): E02. Pela H3 do M7, o corpo do webhook é só um aviso, e o pagamento só é registrado depois da consulta pela porta.
