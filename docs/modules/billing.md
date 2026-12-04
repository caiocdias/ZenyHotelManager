# billing

Contas do hotel: códigos de lançamento, contas e lançamentos, correções, roteamento, transferência e divisão, taxa de serviço, caixa, recebimentos e reembolsos (manuais e, do lado da conta, os integrados), caução, encerramento, extrato e views de relatório. Código em `src/main/kotlin/com/zeny/hotel/billing`, migrações em `src/main/resources/db/migration/billing`. Requisitos: RF-CTA-01 a 15, RN-01 a RN-03, RN-06, RN-10 e RN-11 (`docs/SPEC.md`). A integração com provedores mora no módulo `payments` ([payments.md](payments.md)) e no desenho da `docs/ARCHITECTURE.md` §12.1 e §12.2.

## Fronteiras

- Camada Financeiro; depende de `shared`, `hotel`, `guests`, `notifications`, `payments` e `printing` (`src/main/kotlin/com/zeny/hotel/billing/BillingModule.kt:27`), só pelas APIs públicas. O `fiscal` que a ARCHITECTURE §3.1 lista ainda não existe no código. Nunca `iam` nem `reservations`.
- **O dono da conta é opaco**: `FolioOwner(type, id)`; só `COMPANY` é conferido (pela `GuestsApi.company`). Para descrever o dono (extrato), o dono implementa a porta `FolioOwnerDescriber` (`src/main/kotlin/com/zeny/hotel/billing/BillingDocuments.kt:12`; decisão do usuário: é o padrão). Hoje só `RESERVATION` tem descritor (`src/main/kotlin/com/zeny/hotel/reservations/application/ReservationFolioOwnerDescriber.kt:24`); os outros tipos mostram só o tipo. Dois descritores para o mesmo tipo recusam a partida; descritor que lança derruba o extrato.
- O `payments` **nunca chama o `billing`** (ARCHITECTURE §3.1): o `billing` lê o resultado pelos eventos (`PaymentSucceeded`, `PaymentRefunded`, `PaymentRefundFailed`) e pela `PaymentsApi`.
- `BillingApi` (`src/main/kotlin/com/zeny/hotel/billing/BillingApi.kt`) **não confere permissão**: audita em nome do ator corrente ou do sistema. Quem chama é responsável pela permissão. Consumidores hoje: `reservations` (diárias, no-show, descritor), `frontdesk` (check-in, check-out, acerto da caução), `endofday`, `housekeeping` (cobrança de dano, sem passar por `billing.postings.create`; risco aceito, limitado pela trilha) e `rates`.
- JPA para `TransactionCode`, `Folio`, `RoutingRule`, `CashPoint` e `CashierShift`; `JdbcClient` para lançamentos, pagamentos, movimentos, contagens, cauções e pedidos.

## Códigos de lançamento

- `kind` e `revenueGroup` são **fixos desde a criação**: para outra natureza, crie outro código e desative este. `RevenueGroup` é lista fixa (grupo novo exige migração). `CREDIT` lança valor negativo.
- `serviceChargeApplies` só em `CHARGE`; `serviceChargeRate` nulo cai no padrão do hotel (`HotelApi.taxSettings()`).
- Os códigos padrão (`DIARIA`, `MULTA-CANC`, `MULTA-NOSHOW`, `TX-SERVICO`, `AB`, `LAVANDERIA`, `TX-TURISMO`, `AVULSO`) vêm da migração, são editáveis e desativáveis. **Outro módulo acha um código pela chave `TransactionCodeKey`** (`BillingApi.transactionCode(key)`, sempre existe), nunca pelo código curto, que o usuário pode trocar.

## Contas

- Número `C-<ano da data operacional>-<sequência>` (`src/main/kotlin/com/zeny/hotel/billing/application/BillingOperations.kt:246`). Limite de crédito não bloqueia lançamento: a resposta só traz `creditLimitExceeded`.
- `balance` é calculado: lançamentos − recebimentos + reembolsos; negativo = conta credora.
- **Todo lançamento ou pagamento avança a versão da conta** (`PESSIMISTIC_FORCE_INCREMENT`, `src/main/kotlin/com/zeny/hotel/billing/infrastructure/BillingPersistence.kt:109`): o `ETag` muda com o saldo. A caução não mexe no saldo nem na versão.
- Nada se apaga (trigger `billing.refuse_delete`). `BillingApi.balanceOf(owner)` (RN-06, check-out): `settled` só se **todas** as contas têm saldo zero (uma devedora e uma credora que se anulam não estão quitadas).

## Lançamentos e correções

- `businessDate` é sempre a data operacional, **nunca a do relógio** (RN-01), carimbada por `BillingOperations.stamp()` sob `HotelApi.lockBusinessDate()` (`FOR SHARE`, `src/main/kotlin/com/zeny/hotel/billing/application/BillingOperations.kt:226`): nenhum lançamento, pagamento, devolução, caução, movimento ou fechamento de caixa cai numa data já fechada (ARCHITECTURE §11). Valor = quantidade × unitário pela regra de `Money` (RN-02).
- **Imutável** (RN-03): o papel da aplicação só tem `SELECT, INSERT` em `billing.posting` (conferido na partida pelo `AppendOnlyTables`, `src/main/kotlin/com/zeny/hotel/billing/infrastructure/JdbcPostingLedger.kt:286`) e o trigger `posting_immutable` recusa `UPDATE`/`DELETE` até do dono.
- Só um `REGULAR` ou uma entrada de transferência (`TRANSFER_IN`) se corrige. **Ajuste**: lançamento novo, mesmo código, sinal oposto ao original, parcial até o que resta. **Estorno**: inverte tudo o que resta (original + ajustes), um só por original (`posting_reversal_uk`); depois dele, nenhum ajuste. A soma das correções nunca passa do original.
- Estorno e ajuste exigem **antes** `billing.folios.read` (sem ela, `403 PERMISSION_DENIED` antes de ler a conta: quem não acessa o `billing` não descobre se a conta existe). Depois, são **sensíveis** com limite `maxAmount` **cumulativo sobre toda a linhagem** (`CorrectionLimit.cumulative`, `src/main/kotlin/com/zeny/hotel/billing/domain/Posting.kt:481`): o normal de origem, as entradas de transferência que descendem dele em qualquer conta, as correções de cada uma e as taxas vinculadas, de **qualquer usuário**. Fracionar, dividir ou transferir antes de estornar não passa o teto. Saídas e entradas de transferência não contam.
- A regra da correção é conferida **antes** do step-up (o valor depende dela). A repetição com `X-Approval-Token` usa **outra** `Idempotency-Key` (a primeira guardou a recusa). Gerente e Financeiro sem teto; Recepcionista e Caixa A&B sempre pedem aprovação.
- Estorno e ajuste não estão na `BillingApi` (são de quem opera).

## Lançamento idempotente por `sourceReference`

- `NewPosting.sourceReference` (`src/main/kotlin/com/zeny/hotel/billing/BillingApi.kt:625`; `^[A-Za-z0-9._:-]{1,200}$`, índice único parcial `posting_source_reference_uk`): com uma chave já gravada, `BillingApi.post` devolve o lançamento existente, **sem gravar nem auditar, mesmo com a conta encerrada e mesmo se o valor pedido for outro**. Quem chama confere o valor (o `frontdesk` faz isso no late check-out por `BillingApi.lateCheckOutRemaining`).
- A chave leva só ids, datas e o tipo da cobrança. Chaves em uso: `reservations.reservation:<id>:<noite>:room|package:<packageId>|tourism-fee` (check-out e fechamento do dia usam a mesma e não duplicam), `…:<data>:no-show`, `housekeeping.damage:<id>`, `frontdesk:late-check-out:<reservationId>`.
- Hospedagem e pacotes inclusos lançam **sem taxa de serviço** (`serviceChargeRate` zero, RN-11); a cobrança de dano também.

## Roteamento, transferência e divisão (RF-CTA-04 e 05)

- Regra: origem fixa, destino, critério **por códigos ou por grupo de receita** (nunca os dois) e período em datas de negócio. Sem sobreposição no mesmo nível; código × grupo não é sobreposição: **a regra por código prevalece**. Sem ciclo (`422 ROUTING_RULE_CYCLE`): a busca é conservadora (pode recusar regra que nunca formaria ciclo, nunca aceita uma que forme).
- No lançamento, a cadeia de regras vigentes na data operacional segue até a conta sem regra aplicável; o lançamento fica na conta final com `routed_from_folio_id` e `routing_rule_id`. Nenhum lançamento já feito muda com a regra. Destino encerrado `409 ROUTING_TARGET_CLOSED`; as regras que apontam para conta encerrada ficam (o lançamento roteado é recusado até desativá-las ou reabrir a conta).
- **Transferência** e **divisão** movem só o que ainda resta, tudo ou nada, como **par novo**: `TRANSFER_OUT` na origem (`corrects_id` = o lançamento, que **nunca muda**) e `TRANSFER_IN` no destino. A entrada vale como lançamento normal (estorna, ajusta, transfere de novo; para desfazer, transfere-se de volta); a saída não se corrige. A transferência vai exatamente ao destino (o roteamento dele não se aplica). A divisão soma **exatamente** o que restava (`Money.allocate`, maior resto).
- O banco amarra o par: `posting_transfer_in_matches_out` e o *constraint trigger* adiado `posting_transfer_out_has_in` (saída sem entrada é recusada no commit).

## Taxa de serviço (RF-CTA-14, RN-10)

- Lançamento **separado** de tipo `SERVICE_CHARGE` no `TX-SERVICO`, na mesma transação e na **mesma conta final do item** (o item roteado leva a taxa, sem rotear de novo). **O código decide** se há taxa; o percentual vem de `NewPosting.serviceChargeRate` (o PDV informará o do ponto de venda), senão do código, senão do hotel, e fica gravado no lançamento (o extrato e o relatório nunca recalculam). Arredondou a zero: sem taxa.
- `TX-SERVICO` desativado **recusa o item** (`422 TRANSACTION_CODE_INACTIVE`), nunca o lança sem taxa, salvo quando a taxa é zero (decisão do usuário).
- **A taxa acompanha o item** e nunca se corrige à parte (`422 SERVICE_CHARGE_FOLLOWS_ITEM`): estorno, ajuste (`ServiceCharge.followingAdjustment`, sem deriva de centavos), transferência e divisão do item levam a taxa (`triggered_by_id`). A única exceção é a remoção a pedido do cliente (`…/remove-service-charge`, motivo fixo `ServiceCharge.REMOVAL_REASON`, `src/main/kotlin/com/zeny/hotel/billing/domain/ServiceCharge.kt:21`), que **não é sensível** nem tem limite, mas trava a linhagem.
- No limite `maxAmount`, item e taxa são uma unidade: estornar item de 100 com taxa de 10 confere 110, em qualquer ordem e sem contar em dobro.
- `RevenueGroup.passThrough` só no grupo `SERVICE_CHARGE`: a taxa é repasse aos empregados, não receita.

## Travas e concorrência

- Conta: `folioForUpdate` faz `find` e depois `refresh(PESSIMISTIC_WRITE)` (`src/main/kotlin/com/zeny/hotel/billing/infrastructure/BillingPersistence.kt:84`): uma consulta com trava que trouxesse outra versão de uma entidade já carregada seria recusada pelo Hibernate 7. Várias contas: `foliosForUpdate`, **em ordem do texto do UUID** (`:98`).
- Regras de roteamento: escrita toma `pg_advisory_xact_lock` exclusivo (`lockRoutingRules`, `:113`), lançamento o compartilhado (`:117`); lançamentos não se bloqueiam entre si, e um lançamento segue a regra como ela foi confirmada.
- Correção e remoção de taxa: depois da conta, `lockLineage` (trava consultiva pelo id do normal de origem, `src/main/kotlin/com/zeny/hotel/billing/infrastructure/JdbcPostingLedger.kt:206`), para correções em contas diferentes da mesma linhagem conferirem o teto em fila.
- **Ordem global**: pedido (de recebimento, reembolso ou caução) → turno de caixa → conta(s) → caução/linhagem → data operacional. **O turno nunca é travado depois da conta.** No check-in com Pix e no acerto da caução: reserva → turno → conta → UH.

## Caixa (RF-CTA-09 e 10)

- **No máximo um turno aberto por usuário**, em qualquer ponto (índice único parcial `cashier_shift_open_operator_uk`; a violação vira o mesmo `409 CASHIER_SHIFT_ALREADY_OPEN`). Só o operador movimenta e fecha o próprio turno; o `403` vem antes de validar o corpo. Turno esquecido aberto aparece nas pendências do fechamento do dia.
- `BillingApi.requireOpenShift(user)`: devolve o turno travado até o fim da transação de quem chama (o fechamento simultâneo espera o recebimento); sem `@Transactional`, exige a transação de escrita de quem chama; sem turno, `422 CASHIER_SHIFT_REQUIRED`. Trave o turno **antes** da conta.
- Esperado: dinheiro = fundo + suprimentos − sangrias + recebimentos − reembolsos em dinheiro **registrados no turno**; demais formas, só recebimentos − reembolsos. O reembolso entra no turno de quem devolve.
- **Fechamento cego é do ponto** (`blindClose`, copiado para o turno na abertura). Num turno cego aberto, o esperado sai nulo em toda resposta; quem tem `billing.shifts.review` sempre o vê (`src/main/kotlin/com/zeny/hotel/billing/domain/Cashier.kt:189`). Por isso: a sangria **nunca** é conferida contra o esperado (a recusa o revelaria) e não há listagem de pagamentos por turno.
- Contagem por forma; fora do dinheiro o declarado pode ser negativo (o relatório da maquininha mostra o líquido; decisão do usuário). Grava uma linha por forma (as seis); turno fechado e contagem são imutáveis; não há reabertura de turno.
- Qualquer diferença ≠ 0 (sem tolerância) notifica `billing.cashier-shift-difference` a quem tem `billing.shifts.review`, **exceto o operador**, mesmo que ele tenha a permissão. O texto não tem dado pessoal, mas leva o **nome do ponto de caixa ao painel e ao push**: nunca use nome de pessoa no nome do ponto ("Bar da piscina", nunca "Caixa da Maria").

## Recebimentos e reembolso manuais

- Todo recebimento manual nasce de uma intenção `MANUAL` do `payments` (finalidade `billing.folio-payment`, `billing.folio-deposit` ou `billing.folio-capture`; destino `billing.folio`), gravada na mesma transação. Ordem: permissão, formato, **turno**, **conta**, intenção, pagamento.
- `CITY_LEDGER` é aceito no contrato e recusado (`422 PAYMENT_METHOD_NOT_AVAILABLE`) até haver contas a receber (`src/main/kotlin/com/zeny/hotel/billing/domain/Payment.kt:182`).
- O recebimento pode passar do saldo (conta credora). Troco só no dinheiro; o turno soma só o aplicado. `deposit` é **marcação explícita de quem opera**, não derivada do dono da conta; o razão de depósitos (`BillingApi.netDeposits`, `report_payments` filtrada) lê por ela.
- PCI (RNF-10): não há campo de número de cartão nem CVV; NSU e autorização com no máximo 12 dígitos (13 a 19 têm cara de cartão); `cardLast4` e bandeira só em cartão. O banco repete em `CHECK`; a trilha leva só `hasNsu`/`hasCardData`.
- **Reembolso manual** (`…/payments/{id}/refund`): sempre na forma do recebimento; dinheiro sai da gaveta de quem devolve. Ordem: `billing.folios.read`, turno, conta, recebimento, **regra do integrado** (abaixo), reembolsável, e só então o step-up `billing.payment.refund` com `maxAmount` sobre o **total reembolsado do recebimento** (os anteriores, de qualquer usuário, mais este; decisão do usuário).
- **Reembolso manual de recebimento integrado** (H14 c, decisão do usuário): só passa sem pedido integrado em andamento e se o `payments` provar que não devolve por ele (`refundSupport` `NOT_SUPPORTED` ou `PROVIDER_NOT_CONFIGURED`) ou, desde a E32 do M7, com a **prova da recusa** em `refundRequestId`: o pedido de reembolso integrado deste recebimento `FAILED` com a recusa que o `payments` prova (`PaymentsApi.refundRefusalProven`: `PROVIDER_NOT_DONE`, `TEF_REFUND_DECLINED` ou `REQUEST_DISMISSED`, sem a divergência `REFUNDED_AFTER_FAILURE`) e valor até o dele. Sem prova, `422 REFUND_REQUIRES_PROVIDER`; prova de outro recebimento ou inexistente, `400 UNKNOWN_REFUND_REQUEST` (campo `refundRequestId`, antes das regras); prova que não prova, `422 REFUND_REFUSAL_NOT_PROVEN`. Tudo antes do limite e da aprovação, que seguem os do manual (`src/main/kotlin/com/zeny/hotel/billing/application/PaymentService.kt:245`). A prova cobre só o valor recusado: a soma dos manuais lançados desde o pedido recusado (as linhas de reembolso que nenhum pedido integrado registrou, `RefundRequestStore.manualRefundedSince`) mais o novo vai até o valor dele; como nenhum manual passa com o pedido em andamento, "desde o pedido" é "depois da recusa", no relógio do `billing`.
- **Pedidos parados (E32 do M7)**: não há estado novo no `billing`. O `AWAITING_REFUND` cujo pedido ao provedor ficou `FAILED` sai pelo `dismiss` do `payments` (`payments.integration.manage`, trilha `payments.request.dismiss`) e pela verificação da devolução, que a recusa com `REQUEST_DISMISSED`: o `PaymentRefundFailed` encerra o pedido `FAILED` com o código (o motivo), devolve o valor ao reembolsável e solta o acerto; depois, o reembolso manual com a prova acima (`ManualRefundAfterRefusalTest`). O pedido de recebimento de cartão com a intenção vencida sai pelo vencimento do `payments` (trilha `payments.payment-intent.expire`): segue `AWAITING_PAYMENT`, mostra `card.chargeStatus = EXPIRED` e não segura o acerto (`StuckCardReceiptExitTest`).
- `refundableAmount` = pago − reembolsado − **pedidos integrados em andamento** (`AWAITING_REFUND`, `UNALLOCATED`; `src/main/kotlin/com/zeny/hotel/billing/application/PaymentService.kt:395`); `refundedAmount` conta só as linhas registradas.

## Caução manual (RF-CTA-08, recorte manual)

- Registrar e liberar não exigem turno; **capturar exige** (cada captura é um recebimento `CREDIT_CARD`). A caução nunca é pagamento até ser capturada: não mexe no saldo nem no `ETag` da conta.
- `EXPIRED` é **calculado na leitura** pelo `Clock` (`CardPreAuthorization.statusAt`), nunca gravado, sem job. Validade de até 90 dias.
- Capturas parciais até o autorizado; reembolsar o recebimento de captura **não reduz** o capturado. Liberar vale com a conta encerrada e depois da validade (decisão do usuário).
- O banco confere tudo no commit (triggers adiados `card_pre_authorization_facts`, `payment_capture_facts`, `card_pre_authorization_release_facts`): `captured_amount` é a soma das capturas e `RELEASED` existe se e só se há a liberação.

## Recebimentos, reembolsos e caução integrados (lado da conta)

O desenho, as alternativas e os custos aceitos estão na ARCHITECTURE §12.2: "Recebimento integrado na conta" (E15), "Reembolso integrado na conta" (E17), "Cartão TEF" (E03), "Smart POS na conta" (E22), "Estorno Smart POS" (E24), "Estorno TEF" (E25), "Caução integrada na conta" (E04) e "Caução na recepção" (E27). O lado do provedor está em [payments.md](payments.md). Regras do `billing` que valem para todos:

- **`billing.payment` só ganha linha confirmada** (RN-03). O que espera o provedor vive em tabelas de fluxo do `billing`: `receipt_request` (`AWAITING_PAYMENT`, `UNALLOCATED`, `RECORDED`), `refund_request` (`AWAITING_REFUND`, `UNALLOCATED`, `RECORDED`, `FAILED`), mutáveis só pela situação, e `card_authorization_request` (imutável; só liga a conta à pré-autorização do `payments`, cuja situação é sempre lida de lá, nunca espelhada).
- **Regra do turno (H4)**: a linha nasce no turno guardado no pedido se ainda aberto, senão no turno aberto de quem pediu, senão o pedido fica **"a alocar"** (`UNALLOCATED`). A conta encerrada também deixa "a alocar". Turno fechado nunca muda. "A alocar" **não entra no saldo**; aparece na lista do pedido e nas pendências do fechamento do dia, e quem aloca precisa de turno e de conta aberta (reabra a conta se preciso).
- O `PaymentSucceededListener` (`src/main/kotlin/com/zeny/hotel/billing/application/PaymentService.kt:374`) ignora outros destinos; intenção da conta **sem pedido e sem pagamento**, ou com valor diferente do pedido, **falha de propósito** (anomalia visível no outbox); a do recebimento manual (pagamento já gravado) é ignorada. O registro usa `INSERT … ON CONFLICT` no índice da intenção (`addIfAbsent`). Valor diferente, pagamento da intenção já existente e cartão sem venda gravada são conferidos antes de qualquer escrita (`ReceiptRequestService.settle`), inclusive no caminho "a alocar".
- **Intenção paga sem pagamento na conta (M7 E34):** o evento abandonado no outbox (24 h) ou recusado deixa o pedido `AWAITING_PAYMENT` com a intenção `SUCCEEDED`. O `ReceiptRecoveryJob` (`billing-receipt-recovery`, a cada `zeny.billing.receipt-recovery.interval`, 15 min) chama `ReceiptRecoveries.run` (`src/main/kotlin/com/zeny/hotel/billing/application/ReceiptRecoveries.kt`): pagina os `AWAITING_PAYMENT`, lê as intenções em lote pela `PaymentsApi.intents` e, para cada `SUCCEEDED` há mais de `min-age` (10 min, para não correr com o evento a caminho), chama `ReceiptRequestService.recover` numa transação por intenção: mesmo `settle` do evento (turno da H4 ou "a alocar"), trilha `billing.receipt-request.recover`. O pedido travado decide a corrida com o evento atrasado: o segundo vê o pedido fora de `AWAITING_PAYMENT` e não muda nada. A recusa não lança: vai ao log `WARN` (ids e código) e a um alerta `notifications.integration-failure` a quem tem `billing.shifts.review`, só com a contagem por código, uma vez por pedido enquanto o processo vive (um reinício alerta de novo). A recusa não tem saída automática: o valor diferente pede devolução pelo provedor ou acerto manual.
- Envio ao provedor (cobrança Pix, order Smart POS, devolução) **só depois que a transação retorna**, nunca dentro nem em `afterCommit`; nenhuma exceção escapa (a resposta sai `201` com o envio pendente, e nenhum `500` fica guardado pela `Idempotency-Key`). Molde: `ReceiptRequestCharges`.
- Recebimento "a alocar" não é reembolsável direto: aloque antes. `paymentId` de outra conta no pedido de reembolso é `400 UNKNOWN_PAYMENT` (tratado como inexistente para não revelar recebimento alheio; exceção deliberada à regra de erros da ARCHITECTURE §7).
- Alocar reembolso exige `billing.payments.refund` (não `receive`), sem novo step-up. O `card-result` do estorno TEF aceita `billing.payments.refund` **ou** quem pediu aquele estorno.
- O motivo do reembolso (texto livre) vai à linha de reembolso, **nunca** à trilha, à view, ao log nem à resposta do pedido.
- Estorno de cartão (TEF e Smart POS) é só total, uma devolução por venda (`422 REFUND_PARTIAL_NOT_SUPPORTED`, antes da aprovação). As recusas do provedor também vêm antes da aprovação.
- **Caução Pix é recebimento Pix comum** (`BillingApi.requestPixDeposit` grava `deposit = false`): a sobra volta por pedido de reembolso, nunca por liberação.
- **Acerto da caução** (`BillingApi.settleFolioDeposits`, antes do check-out): trava a conta, captura só o devido, libera a sobra (TEF só listada, o cliente libera no terminal) e **só sugere** as devoluções Pix (`refundSuggestions`): o token de aprovação vale para um recebimento e um valor (ARCHITECTURE §8.2), então o cliente pede cada uma. Qualquer pedido de recebimento pendente ou "a alocar" (de qualquer forma) ou de reembolso em andamento segura o acerto (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS`), para não cobrar em dobro.

## Encerramento e reabertura (RF-CTA-11, RN-06)

- Encerrar trava a conta e **só então** lê saldo e cauções. Saldo ≠ 0, mesmo de um centavo, devedor ou credor: `409 FOLIO_BALANCE_NOT_ZERO` (sem tolerância). Caução manual ativa e não vencida, ou integrada `PENDING`/`AUTHORIZED` (ou Smart POS vencida sem liberação, porque a order ainda reserva o valor): `409 FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION`. Caução manual ou TEF vencida não impede (o emissor já liberou).
- Conta encerrada recusa lançamento, correção, transferência, pagamento, reembolso, caução e a troca de pagador e limite; o banco repete no `INSERT` (trigger `billing.require_open_folio`) e `CHECK folio_closing_ck` exige os dados do encerramento.
- Reabrir é **sensível sem limite** (`billing.folios.reopen`); motivo obrigatório; grava uma linha *append-only* em `billing.folio_reopening` com o encerramento desfeito. Sem `@Idempotent` (repetir dá `409 FOLIO_NOT_CLOSED`).

## Extrato (RF-CTA-12)

- Lido num só retrato (`REPEATABLE READ`, `src/main/kotlin/com/zeny/hotel/billing/application/FolioStatementService.kt:178`); a soma de `amount` de todas as linhas **é** o saldo (o serviço confere). `amount` é o efeito no saldo: recebimento negativo, reembolso positivo.
- `INTERNAL` (padrão do JSON) traz usuário, motivo, aprovação, NSU, turno e reaberturas; `GUEST` traz todas as linhas e totais sem nada interno. **O PDF e a impressão têm padrão `GUEST`** (decisão do usuário), ao contrário do JSON.
- O extrato só mostra as **cauções manuais**; as integradas ficam no recurso `card-authorization-requests`.

## Views de relatório

- `billing.report_folios`, `report_postings`, `report_payments`, `report_cashier_shifts`, `report_cashier_counts`, `report_receipt_requests` e `report_refund_requests` (contrato no comentário de cada migração; ARCHITECTURE §11). Nenhuma leva descrição, motivo, NSU nem autorização; nenhuma lê outro schema.
- O razão de depósitos é `report_payments` filtrada por `deposit`. O saldo se refaz pelas views: soma de `report_postings.amount` − soma de `report_payments.net_amount`.

## Permissões

Catálogo em `src/main/kotlin/com/zeny/hotel/billing/BillingPermissions.kt`; todas só `ALL`, salvo `billing.shifts.read` (`OWN` para Recepcionista e Caixa A&B, filtro `operator_id` na SQL; turno alheio responde `404`). Sensíveis: `billing.postings.reverse`, `billing.postings.adjust` e `billing.payments.refund` (com `maxAmount`; Gerente e Financeiro sem teto) e `billing.folios.reopen` (sem limite). Não sensíveis que surpreendem: `billing.servicecharge.remove` e `billing.postings.transfer`. Caução manual não tem permissão própria: registrar, capturar e liberar com `billing.payments.receive`, consultar com `billing.folios.read`.

## Testes

- `BillingTestSupport` chama a API com `Idempotency-Key`. Os testes do `billing` compartilham o contexto: quem move o `MutableClock`, troca a taxa do hotel ou desativa o `TX-SERVICO` devolve no fim (`finally`).
- Para encerrar conta por SQL: `SET status = 'CLOSED', closed_on = opened_on, closed_at = now()` (o `CHECK folio_closing_ck` recusa sem os dados).
- Vários testes deixam pedidos "a alocar" no banco compartilhado: quem afirma pendências do fechamento filtra pela própria referência.
- Listeners assíncronos são chamados sem o proxy (`AopTestUtils.getTargetObject`); concorrência se prova com ordens forçadas por `pg_blocking_pids`, não só com corrida.

## Pedidos em aberto dos clientes

- **PF-12** (desktop, prioridade baixa): uma leitura com `billing.payments.receive` que diga se Pix, cartão TEF e cartão Smart POS estão habilitados, sem credencial. Hoje só existe `GET /api/v1/card-terminals` (lista vazia sem Smart POS); o TEF desligado só aparece como `422 PAYMENT_TEF_NOT_ENABLED` ao pedir.
- **PF-14** (desktop, prioridade baixa): o `PaymentResponse` não diz se o recebimento entrou por provedor integrado (todo manual também tem `paymentIntentId`). Pedido: `provider` ou `providerRefundable`, legível com `billing.folios.read`. Até lá o desktop liga "Devolver pelo provedor" ao pagamento de um pedido de recebimento `RECORDED`.
