# frontdesk

Recepção: orquestra, numa transação por pedido, check-in, walk-in, early check-in, desfazer check-in, troca de UH, acerto da caução, check-out e ficha de registro; o único estado próprio são os recados. Código em `src/main/kotlin/com/zeny/hotel/frontdesk`; as transições da reserva em si ficam no `reservations` (`src/main/kotlin/com/zeny/hotel/reservations/application/StayTransitions.kt`, regras em `src/main/kotlin/com/zeny/hotel/reservations/domain/StayTransitions.kt`).

Fluxo e ordem das travas do check-in: `docs/ARCHITECTURE.md` §6.1. Caução integrada no check-in e acerto antes do check-out: `docs/ARCHITECTURE.md` §12.2, "Caução na recepção (M7 E27)". Requisitos: `docs/SPEC.md` §5.8 (RF-REC-01 a 08), RN-05, RN-11, RN-24.

## Fronteira

- Dependências permitidas em `src/main/kotlin/com/zeny/hotel/frontdesk/FrontdeskModule.kt:36-38`, sempre pelas APIs públicas. O `ModularityTest` (`src/test/kotlin/com/zeny/hotel/ModularityTest.kt:537`) confere a lista exata e que do `rates` só entram `RatePlanId` e `GuaranteeType` (tipos que a `ReservationsApi` usa); nunca a `RatesApi`.
- **Nunca `fnrh` nem `iam`.** O `fnrh` fica numa camada acima e reage aos eventos do `reservations` (`GuestCheckedIn`, `GuestCheckInUndone`, `GuestCheckedOut`); o `frontdesk` não envia nada à FNRH.
- Quando o `frontdesk` precisa de algo do `fnrh` (rótulos de motivo de viagem e meio de transporte na ficha), a inversão é por porta definida aqui e implementada lá: `src/main/kotlin/com/zeny/hotel/frontdesk/RegistrationCardLabels.kt`, com exatamente uma implementação (`src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhRegistrationCardLabels.kt`). Mesmo padrão da `FolioOwnerDescriber` do `billing`. Não use `@NamedInterface`.
- Do `guests`, só `GuestsApi.identification` (perfil corrente, documentos mascarados pelo sufixo guardado em claro; **nunca decifra**) e `restrictionAlert`. **Nunca `GuestsApi.fnrhData`.**
- Sem tabela além de `frontdesk.trace`. Não acrescente estado de hospedagem aqui: ele mora no `reservations`, `rooms` e `billing`.

## Divisão com o `reservations`

- `ReservationsApi.assignRoom`, `checkIn`, `undoCheckIn`, `checkOut(id, expectedVersion)` e `moveRoom(id, move, expectedVersion)` **não conferem permissão**, são auditadas e travam a reserva antes do inventário e da UH. **Não** conferem RN-05, não mudam o status da UH, não mexem na conta nem cobram early/late: tudo isso é do `frontdesk`.
- Máquina de estados: `CHECK_IN` só de `CONFIRMED` (a pré-reserva é confirmada antes, como faz o walk-in); `UNDO_CHECK_IN`, `CHECK_OUT` e `MOVE_ROOM` só de `IN_HOUSE`; fora disso `409 RESERVATION_TRANSITION_NOT_ALLOWED` com a ação. A hospedada não é cancelada nem reativada; a encerrada não muda.
- Check-in no `reservations`: a data operacional dentro da estadia (chegada atrasada é aceita; antes `422 CHECK_IN_BEFORE_ARRIVAL`, depois do fim `422 RESERVATION_STAY_ENDED`); UH alocada, ativa e do tipo da reserva; a lista **completa** de hóspedes (1 até a ocupação, sem repetir, exatamente um principal). `travelReason` e `transportMode` são códigos opacos (`[A-Za-z0-9_.-]{1,40}`): só o `fnrh` os confere contra o catálogo, no envio.
- RN-24 no domínio do `reservations` (`MinorRules`, pela `GuestsApi.isMinorOn` na data operacional): data de nascimento obrigatória para todos; menor sem comprovação `422 MINOR_AUTHORIZATION_REQUIRED`; o responsável tem de ser hóspede **adulto da mesma estadia**, validade não vencida (`422 MINOR_AUTHORIZATION_INVALID`). `attachmentId` é obrigatório em `WRITTEN_AUTHORIZATION` e `COURT_ORDER` e ausente em `PARENT_PRESENT`; quem confere a finalidade do anexo é o `frontdesk`.
- Check-out (`CheckOutPlan`): no dia da saída a estadia não muda; antecipado, a saída passa à data operacional e as noites seguintes voltam ao inventário ou, no pick-up de um bloqueio ativo, ao bloqueio; no dia da chegada a estadia vira day use; atrasado sem extensão, fica. A alocação termina na mesma transação (motivo `CHECKED_OUT`).
- Gatilhos adiados da migração `src/main/resources/db/migration/reservations/V2026_10_22_1546__add_stay_transitions.sql`: a hospedada sempre tem alocação ativa e a encerrada nunca. Nos testes, grave estados intermediários por `ReservationsTestSupport.forceInHouse`/`forceCheckedOut` (`src/test/kotlin/com/zeny/hotel/reservations/ReservationsTestSupport.kt:478`), não por `INSERT` solto.
- Alteração do hospedado (`PUT /api/v1/reservations/{id}`): só saída, segmento e pedidos especiais; chegada, tipo, plano e ocupação dão `409 IN_HOUSE_STAY_FIXED`. A redução não confere estadia mínima nem CTA/CTD (`StayRepricing.onlyShortens`); a extensão confere a venda. Noite já congelada e passada nunca é recalculada (`422 IN_HOUSE_PAST_NIGHT_FIXED`). A UH do hospedado nunca é solta pela alteração.

## Check-in e walk-in

- `POST /api/v1/reservations/{id}/check-in` (`@Idempotent`, `frontdesk.stays.checkin`) e `POST /api/v1/walk-ins` (`@Idempotent`, 201) compartilham os passos de `CheckInSteps` (`src/main/kotlin/com/zeny/hotel/frontdesk/application/CheckInService.kt:289`), que **recusa rodar fora de uma transação de escrita** (`CheckInService.kt:379-382`).
- Ordem no código (`CheckInService.kt:197-212` e `complete`, `:371-412`): conferências sem escrita primeiro (reserva confirmada e já chegada, conta aberta, identificação dos hóspedes, anexos dos menores, alertas de restrição, early aceito); depois `assignRoom` se o corpo pede outra UH (exige também `reservations.assignments.manage`), UH alocada e pronta sem trava, `ReservationsApi.checkIn`, caução (manual ou integrada), early, e por último `RoomsApi.markOccupiedIfReady`, que trava a UH e confere a RN-05 de novo.
- **Regra mínima de documentos (H11)**, `src/main/kotlin/com/zeny/hotel/frontdesk/domain/CheckInRules.kt:51-58`: nacionalidade, nascimento e um documento aceito — brasileiro adulto CPF; brasileiro **menor** CPF ou RG (a criança sem CPF não bloqueia a família); estrangeiro passaporte, RNM ou identidade estrangeira; sem nacionalidade, qualquer um. Falta devolve `422 GUEST_DATA_INCOMPLETE` com `incompleteGuests[{guestId, missing, acceptedDocumentTypes}]`, todos de uma vez, sem número.
- Anexo da comprovação do menor: existe, finalidade `guests.minor-authorization-photo` ou `guests.document-pdf` e vinculado ao perfil do menor (ou ao sobrevivente de uma mesclagem); senão `422 MINOR_AUTHORIZATION_ATTACHMENT_INVALID` com `guestId` e `field` (`CheckInRules.kt:138-144`).
- Alertas da lista de restrição voltam em `restrictionAlerts` e **não bloqueiam**.
- `guestCount` nulo é o tamanho da lista; de 1 a 40 e nunca abaixo da lista (`400 CHECK_IN_REQUEST_INVALID`).
- Nada é lançado no check-in além do early (pacotes e diária não: H14). A resposta e a trilha só levam ids e códigos; nenhum número de documento nem dado da RN-19.
- Walk-in (`src/main/kotlin/com/zeny/hotel/frontdesk/application/WalkInService.kt:99-101`): exige `frontdesk.stays.checkin`, `reservations.reservations.manage` **e** `reservations.assignments.manage`. Cria a reserva por `ReservationsApi.createBooking` (origem `FRONT_DESK`, canal `DIRECT`, chegada = data operacional, **preço calculado**: sem diária editada nem desconto; o desconto vem depois pelo `PUT` com step-up). Os hóspedes já precisam existir no `guests`. Plano com garantia: a pré-reserva é confirmada com cartão; plano com depósito antecipado dá `422 DEPOSIT_INSUFFICIENT` (a conta acabou de nascer), então não serve ao walk-in. Os campos recusados `reservations[0].x` voltam como `x`.
- Caução manual: os campos recusados pelo `billing` voltam com o prefixo `preAuthorization.`; a integrada, com `deposit.` (`CheckInService.kt:578-598`).

## Early e late

- Cotação `GET /api/v1/reservations/{id}/early-late-quote` (`reservations.reservations.read`) pela política **vigente** (`HotelApi.policy()`) no fuso do hotel; não oferecido, `offered = false` e o resto nulo (`src/main/kotlin/com/zeny/hotel/frontdesk/EarlyLateOffer.kt`).
- Quem cobra manda o valor cotado (`earlyCheckInFee`, `lateCheckOutFee`); o servidor confere de novo antes de qualquer escrita (`EarlyLateFeeRules.acceptedFee`, `src/main/kotlin/com/zeny/hotel/frontdesk/domain/CheckOutRules.kt:37`): `409 EARLY_LATE_FEE_CHANGED` com o valor atual, `422 EARLY_LATE_NOT_OFFERED`, `400` se não positivo. Lançamento em `ROOM_CHARGE`, origem `MANUAL`.
- O late usa a chave `frontdesk:late-check-out:<reservationId>` (`src/main/kotlin/com/zeny/hotel/frontdesk/application/CheckOutPostings.kt:19`) e só um componente o lança (`CheckOutPostings`), seja no acerto, seja no check-out: o mesmo valor de novo não lança nada; outro valor dá `409 LATE_CHECK_OUT_ALREADY_POSTED`.

## Desfazer check-in

- `POST /api/v1/reservations/{id}/undo-check-in` (`CheckInService.kt:223-249`): exige `frontdesk.stays.checkin`; **depois** de conferir situação e data (só hospedada, só na mesma data operacional do check-in, `422 UNDO_CHECK_IN_EXPIRED`) pede a ação sensível `frontdesk.stays.undocheckin` (`403 APPROVAL_REQUIRED` sem ela; repita com `X-Approval-Token`). Sem `@Idempotent`: repetir dá `409`.
- A reserva volta a `CONFIRMED` com a UH ainda alocada; a UH volta a **Vaga sem sujar** (origem `CHECK_IN`).
- **Nada financeiro é desfeito:** caução manual, caução integrada, Pix pedido no check-in e early lançado ficam na conta. Liberação e estorno são pelo `billing`. Um novo check-in lança outro early.

## Troca de UH

- `POST /api/v1/reservations/{id}/room-moves` (`@Idempotent`, **`If-Match` obrigatório**, `frontdesk.stays.move`), corpo `{roomId, reason, tariff = KEEP | RECALCULATE}` (`src/main/kotlin/com/zeny/hotel/frontdesk/application/RoomMoveService.kt`).
- Só para o **mesmo tipo** de UH (`422 ROOM_TYPE_MISMATCH`); upgrade de tipo e mudança de ocupação do hospedado estão pendentes de decisão do usuário. UH igual à atual: `422 ROOM_MOVE_SAME_ROOM` (a prontidão é pulada para dar esse erro). O motivo não pode ser `INITIAL`.
- `RECALCULATE` reprecifica só as noites da data operacional em diante pela `RatesApi.priceFor`, **sem conferir restrições de venda** e sem diária editada; as anteriores ficam (RN-14). Reserva de pick-up de bloqueio: `409 ROOM_BLOCK_RESERVATION_STAY_FIXED`. O inventário não muda.
- As duas UHs são travadas em ordem crescente de id: a origem fica Vaga e Suja (origem `CHECK_OUT`), o destino passa por `markOccupiedIfReady` com o número de hóspedes da origem. `RoomMoved` não tem efeito na FNRH (a API não tem UH); o `housekeeping` gera a tarefa de saída.

## Acerto da caução e check-out

- O fluxo de saída é: acerto da caução (`POST …/deposit-settlement`, quando há caução integrada ou Pix) e depois check-out. Regras e custos do acerto: `docs/ARCHITECTURE.md` §12.2, "Caução na recepção". Sem turno aberto com caução a capturar, `422 CASHIER_SHIFT_REQUIRED` antes de qualquer lançamento (`src/main/kotlin/com/zeny/hotel/frontdesk/application/DepositSettlementService.kt:86-88`).
- Check-out `POST /api/v1/reservations/{id}/check-out` (`@Idempotent`, `frontdesk.stays.checkout`, `src/main/kotlin/com/zeny/hotel/frontdesk/application/CheckOutService.kt:88-133`), numa transação; travas reserva → conta(s) → UH.
- Passa `expectedVersion` = a versão lida ao `ReservationsApi.checkOut`. Se a reserva mudou entre a leitura e a trava (troca de UH, alteração, outro check-out), **`409 RESERVATION_CHANGED`** e tudo é desfeito (`CheckOutService.kt:141-146`). Sem isso, um check-out que esperava atrás de uma troca vagava a UH antiga e deixava a nova ocupada sem hóspede.
- Cobranças da noite da chegada (H14) só quando a data operacional é a da chegada (day use, ou pernoite que sai no dia em que chegou), pela regra única do `reservations` (`ReservationNightCharges`, `src/main/kotlin/com/zeny/hotel/frontdesk/domain/CheckOutRules.kt:16-27`): hospedagem menos pacotes inclusos em `ROOM_CHARGE`, cada pacote no código dele, inclusos sem taxa de serviço, origem `END_OF_DAY`, valor zero não lançado. A chave é a mesma do fechamento do dia, então os dois caminhos nunca duplicam.
- Saldo de todas as contas da reserva pela `BillingApi.balanceOf`, **já com as cobranças e o late**; não quitado: `409 FOLIO_BALANCE_NOT_ZERO` com `folios` e `total`. Até contas a receber (Fase 4), só se quita por pagamento.
- Depois: liberação das cauções manuais não encerradas (inclusive vencidas e as de um check-in desfeito), encerramento das contas abertas e UH Vaga e Suja (`RoomsApi.markVacant(CHECK_OUT)`). Uma caução integrada ainda ativa faz o encerramento recusar (`409 FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION`, do `billing`).
- Fora do check-out: captura da caução (no acerto ou pelo `billing`), nota fiscal (`fiscal`) e tarefa de limpeza (`housekeeping`, por `GuestCheckedOut`).

## Ficha de registro

- `GET /api/v1/reservations/{id}/registration-card/pdf` e `POST …/registration-card/print` (`src/main/kotlin/com/zeny/hotel/frontdesk/web/RegistrationCardController.kt`), ambas com `frontdesk.stays.checkin`; o `GET` não tem trilha, o `print` audita `frontdesk.registration-card.print`. Só `CONFIRMED`, `IN_HOUSE` e `CHECKED_OUT` (`src/main/kotlin/com/zeny/hotel/frontdesk/application/RegistrationCardService.kt:172`); outras `409 REGISTRATION_CARD_UNAVAILABLE`.
- Todos os dados do hóspede vêm do mesmo perfil corrente (`identification(id).id` antes do nome); documentos **mascarados**; nunca `fnrhData`, número inteiro, raça/cor nem deficiência.
- Motivo de viagem e meio de transporte saem pelo rótulo do catálogo da FNRH via `RegistrationCardLabels`; código fora do catálogo (caixa diferente, espaço, código removido por `refresh`) sai cru como `<código> (código FNRH)` sem erro (`RegistrationCardService.kt:150-151`). O texto final é montado no serviço; os templates `templates/frontdesk/registration-card.{xhtml,txt}` só o mostram. Sem cache: um `refresh` dos domínios vale na ficha seguinte.
- Como criar outro documento: `docs/modules/printing.md`.

## Recados

- Tabela `frontdesk.trace` (migrações `src/main/resources/db/migration/frontdesk/`): vínculo a uma reserva **ou** a uma UH (CHECK de exatamente um, fixo depois de criado), setor, vencimento, texto de 1 a 500, responsável opcional, resolução. Sem `DELETE` (trigger).
- Rotas em `src/main/kotlin/com/zeny/hotel/frontdesk/web/TracesController.kt`: criar (`201`, `Location`, `ETag`), listar por cursor `(due_on, id)` com filtros, ler, alterar (`If-Match`; resolvido `409 TRACE_ALREADY_RESOLVED`) e resolver (trava a linha; resolver de novo `409`).
- Permissões: `frontdesk.traces.read` e `frontdesk.traces.resolve` para quase todos os modelos operacionais; `frontdesk.traces.manage` (criar e alterar) só Gerente e Recepcionista (`src/main/kotlin/com/zeny/hotel/frontdesk/FrontdeskPermissions.kt:53-110`). Nenhuma sensível.
- Responsável é um **usuário vinculado a um colaborador** (`StaffApi.employeeOfUser`); a resposta traz os nomes do colaborador e do setor lidos da `StaffApi` a cada leitura.
- **Privacidade:** o texto nunca vai à trilha (só `textLength` em code points e `textChanged`, `src/main/kotlin/com/zeny/hotel/frontdesk/application/TraceService.kt:174`), nem a log, problema ou `toString`. A guarda de número de cartão (`@NoCardNumber`) **não** cobre o texto do recado (decisão de escopo: o falso positivo derrubaria o uso).

## Permissões

- `frontdesk.stays.checkin` (Gerente, Recepcionista): check-in, walk-in, desfazer (com a sensível) e ficha. `frontdesk.stays.undocheckin` (**sensível**, só Gerente). `frontdesk.stays.checkout` e `frontdesk.stays.move` (Gerente, Recepcionista). Declaração em `src/main/kotlin/com/zeny/hotel/frontdesk/FrontdeskPermissions.kt`.
- Com caução integrada (`deposit`) o check-in e o walk-in exigem também `billing.payments.receive`, conferida logo depois da própria permissão (`CheckInService.kt:303-305`); o acerto exige `frontdesk.stays.checkout` e `billing.payments.receive`.

## Armadilhas

- **A regra mínima do check-in não é a da FNRH.** O check-in aceita RG (menor brasileiro), RNM e identidade estrangeira, e não exige raça/cor nem gênero; o `fnrh` só envia CPF ou passaporte (`src/main/kotlin/com/zeny/hotel/fnrh/domain/FnrhPersonMapper.kt:44-52`) e exige raça e gênero. O check-in passa e a submissão à FNRH fica `INVALID` com alerta. Não "alinhe" o check-in sem decisão do usuário: o desenho é que a falha da FNRH não bloqueia o check-in (RF-FNRH-03).
- A RN-24 só é conferida no check-in: mesclagem ou data de nascimento editada depois não a reconferem.
- Ordem das travas é contrato: reserva → (turno) → conta → UH. Inverter (por exemplo, caução antes da transição) cria deadlock com o cancelamento, que trava reserva e depois conta.
- Corridas na mesma UH dependem de `markOccupiedIfReady` com a linha travada; não troque por `isReadyForCheckIn` + `markOccupied`. Os testes de corrida usam `CheckInRendezvousProbe` e a falha forçada depois da caução usa `RoomStatusFailureProbe` (`src/test/kotlin/com/zeny/hotel/testsupport/`).
- O `Scenario` do Spring Modulith vê o evento publicado mesmo numa transação desfeita (é em memória): para provar "nada publicado", confira o outbox.
- Testes que precisam de um hospedado no meio da estadia avançam a data operacional do banco compartilhado (`HotelApi.advanceBusinessDate`); calcule as datas a partir de `HotelApi.currentBusinessDate()`, nunca de `LocalDate.now()`.
- Risco residual aceito: no check-out as contas da reserva são travadas uma a uma, não em ordem de id; um lançamento roteado simultâneo pode dar deadlock (`500`, raro).
- Todo DTO de request novo do `frontdesk.web` com campo de cartão (`nsu`, `authorizationCode`, `cardBrand`, `cardLast4`) precisa entrar na lista guardada do `CardNumberGuardArchitectureTest` com `@NoCardNumber` e `@Valid` em cascata; um tipo fora da lista com esses campos quebra o teste.

## Pedidos em aberto dos clientes

- **PF-01 — setores legíveis para quem cria recados.** `POST /api/v1/traces` exige `departmentId`, mas `GET /api/v1/departments` exige `staff.employees.read` (`src/main/kotlin/com/zeny/hotel/staff/application/StaffRegistry.kt:75-85`), que no modelo padrão só Gerente e Governanta têm. A Recepcionista não consegue escolher o setor. Pedido: abrir a leitura dos setores (id e nome) a `frontdesk.traces.manage`/`read`, ou uma rota própria (`GET /api/v1/traces/departments`). Não atendido.
- **PF-02 — aprovação no histórico do desfazer check-in.** O evento `UNDO_CHECK_IN` do histórico da reserva (`GET /api/v1/reservations/{id}/history`) sai com `approvalId` e `approvedBy` nulos: `StayTransitions.undoCheckIn` passa `null` como aprovação (`src/main/kotlin/com/zeny/hotel/reservations/application/StayTransitions.kt:201-208`). A trilha de auditoria `frontdesk.stay.undo-check-in` tem a aprovação; o histórico da reserva, não. Pedido: preencher os dois campos com a aprovação consumida, sem mudar o contrato. Não atendido.
