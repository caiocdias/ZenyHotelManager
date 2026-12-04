package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardIntentRequest
import com.zeny.hotel.payments.CardIntentView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.CardTransactionView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.domain.CardAuthorizationReportKind
import com.zeny.hotel.payments.domain.CardTransaction
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderCardSale
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** As transações de cartão (`payments.card_transaction`, *append-only*), na transação corrente. */
interface CardTransactionStore {
    /**
     * Grava a transação. O terminal e o NSU já gravados (o índice único parcial, inclusive na corrida entre duas
     * transações): `DuplicateKeyException`.
     */
    fun add(transaction: CardTransaction)

    /**
     * Trava consultiva da transação sobre o par [terminalId] + [nsu] (normalizados), tomada antes de qualquer outra
     * trava por todo reporte TEF com NSU (venda, captura, pré-autorização, liberação e estorno, E33 do M7): o par
     * vive em três tabelas sem índice comum, e só a trava serializa a conferência "o par já está gravado em outro
     * tipo" com a gravação. É a primeira trava do `payments` no reporte (par → intenção → pré-autorização ou
     * devolução); só os reportes a tomam, então ela não entra em ciclo com quem trava a intenção sem reportar.
     */
    fun lockPair(
        terminalId: String,
        nsu: String,
    )

    /** A transação do terminal e do NSU (normalizados) no [kind]; `null` se não há. */
    fun find(
        terminalId: String,
        nsu: String,
        kind: CardTransactionKind,
    ): CardTransaction?

    /** A transação do pagamento [providerPaymentId] do adquirente no [kind] (a venda do Smart POS); `null` se não. */
    fun findByProviderPayment(
        providerPaymentId: String,
        kind: CardTransactionKind,
    ): CardTransaction?

    /** As transações da intenção, da mais antiga à mais nova. */
    fun ofIntent(intentId: PaymentIntentId): List<CardTransaction> = ofIntents(listOf(intentId))[intentId].orEmpty()

    /** As transações das intenções [intentIds] numa consulta só (E33 do M7), cada lista da mais antiga à mais nova. */
    fun ofIntents(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, List<CardTransaction>>
}

/** O que a venda aprovada do Smart POS, achada pela consulta, fez com a intenção (D5 da E18 do M7). */
enum class ProviderApprovalOutcome {
    /** A venda foi gravada `RECORDED` e confirmou a intenção agora; `PaymentSucceeded` foi para o outbox. */
    RECORDED,

    /** O mesmo pagamento já confirmou esta intenção: nada mudou. */
    ALREADY_RECORDED,

    /** A intenção já estava final: a venda e a divergência `CARD_APPROVED_AFTER_FINAL` gravadas (ou já estavam). */
    DISCREPANCY,

    /** O pagamento já está gravado para outra intenção: nada gravado (a resposta não casa). */
    OTHER_INTENT,
}

/**
 * O cartão no terminal TEF (D3 da E03 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: [start] cria a intenção
 * `PENDING` do provedor `TEF` (ou, no Smart POS, delega ao [TerminalOperations]) e [report] aplica o resultado que o
 * terminal deu, idempotente por terminal e NSU; [recordProviderApproval] aplica a venda do Smart POS que a consulta ao
 * provedor achou (E18 do M7). O reporte e a venda do provedor travam a intenção (a ordem do envio e da confirmação do
 * resto do módulo: a intenção primeiro) e decidem pela situação dela; a confirmação de cartão não passa pelo
 * `ProviderObservations` do Pix. Não confere permissão. Nada de texto do cliente ou do provedor em log, trilha ou
 * evento.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do cartão e os passos do reporte
class CardPayments(
    private val intents: PaymentIntentStore,
    private val transactions: CardTransactionStore,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val providers: PaymentProviders,
    private val properties: PaymentsProperties,
    private val events: ApplicationEventPublisher,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
    private val terminalOperations: TerminalOperations,
    private val authorizations: CardAuthorizationStore,
    private val authorizationReports: CardAuthorizationReportStore,
    private val refundReports: TefRefundReportStore,
) {
    /**
     * Inicia a intenção de cartão pelo modo do pedido. Terminal no TEF, ou Smart POS sem terminal: `400
     * PAYMENT_INTENT_INVALID`. TEF: desligado, `422 PAYMENT_TEF_NOT_ENABLED` (a chave só vale para o TEF); validade
     * fora de 1 a 60 minutos, `400 PAYMENT_INTENT_INVALID`; grava a intenção `PENDING` pelo domínio, pelo provedor
     * `TEF` (que não tem nada a pedir), com a validade de agora mais a pedida (ou a padrão). Smart POS: pelo
     * [TerminalOperations], com a validade pedida ou a padrão `zeny.payments.smart-pos.intent-validity`, também de 1 a
     * 60 minutos.
     */
    @Audited(PaymentsAudit.START_CARD_INTENT)
    @Transactional
    fun start(request: CardIntentRequest): CardIntentView {
        requireTerminalOfMode(request)
        return when (request.mode) {
            CardMode.TEF -> {
                startTef(request)
            }

            CardMode.SMART_POS -> {
                terminalOperations.start(request, validityOf(request, properties.smartPos.intentValidity))
            }
        }
    }

    private fun startTef(request: CardIntentRequest): CardIntentView {
        if (!properties.tef.enabled) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED,
                "O cartão no terminal TEF não está ligado.",
            )
        }
        val validity = validityOf(request, properties.tef.intentValidity)
        val now = now()
        val intent =
            PaymentIntent.start(
                request.purpose,
                request.target,
                request.amount,
                PaymentProviderCode.TEF,
                currentActor.currentOrNull()?.userId,
                now,
                now + validity,
            )
        audit.created(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intents.add(intent)
        when (val outcome = providers.of(PaymentProviderCode.TEF).start(intent, null)) {
            is ProviderOutcome.Pending -> intent.markPending(outcome.reference)
            else -> error("O provedor TEF só deixa a intenção pendente")
        }
        intents.flush()
        return CardIntentView(
            intent.id,
            intent.amount,
            request.mode,
            intent.status,
            checkNotNull(intent.expiresAt),
        )
    }

    /** O Smart POS exige o apelido do terminal e o TEF não tem terminal escolhido: `400 PAYMENT_INTENT_INVALID`. */
    private fun requireTerminalOfMode(request: CardIntentRequest) {
        val hasTerminal = !request.terminal.isNullOrBlank()
        if (hasTerminal != (request.mode == CardMode.SMART_POS)) {
            val message =
                if (request.mode == CardMode.SMART_POS) {
                    "O cartão Smart POS exige o terminal."
                } else {
                    "O cartão TEF não escolhe terminal."
                }
            throw InvalidInputException(
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                message,
                listOf(FieldViolation("terminal", PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
            )
        }
    }

    /** A validade pedida, ou a [default] do modo, de 1 a 60 minutos. */
    private fun validityOf(
        request: CardIntentRequest,
        default: Duration,
    ): Duration = (request.expiresIn ?: default).also(::requireValidity)

    /**
     * Aplica o [report] do terminal à intenção [intentId] (ver [com.zeny.hotel.payments.PaymentsApi.reportCardResult]).
     * Trava a intenção; confere o valor; com o terminal e o NSU já gravados no tipo da intenção (a venda, ou a captura
     * na intenção ligada a uma pré-autorização, E19 do M7), repete o resultado (mesma intenção, mesmos dados),
     * grava o aprovado sobre a recusa como divergência (E39 do M7) ou recusa com `409 CARD_REPORT_CONFLICT`; o par
     * já gravado em outro tipo (a outra transação de cartão, ou um reporte de pré-autorização, de liberação ou de
     * estorno TEF) também é o `409`, sem gravar nada; senão aplica pela situação
     * da intenção. O `23505` da corrida entre dois reportes do mesmo par (duas intenções) também é o `409
     * CARD_REPORT_CONFLICT`, nunca um `500`.
     */
    @Audited(PaymentsAudit.CARD_REPORT)
    @Transactional
    fun report(
        intentId: PaymentIntentId,
        report: CardReport,
    ): CardReportOutcome {
        report.nsu?.let { transactions.lockPair(report.terminalId, it) }
        val intent = requireNotNull(intents.intentForUpdate(intentId)) { "Intenção $intentId inexistente" }
        require(intent.provider == PaymentProviderCode.TEF) { "A intenção $intentId não é de cartão TEF" }
        // O par já gravado vem antes do valor: o replay de uma venda registrada nunca manda desfazê-la.
        val known = report.nsu?.let { transactions.find(report.terminalId, it, intent.cardTransactionKind) }
        // Um terminal e um NSU são uma operação só no terminal: o par já gravado em outro tipo é o conflito.
        if (known == null &&
            report.nsu?.let { inAnotherKind(report.terminalId, it, intent.cardTransactionKind) } == true
        ) {
            throw conflict()
        }
        if (known == null && report.amount != intent.amount) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AMOUNT_MISMATCH,
                "O valor da venda no terminal não é o valor da cobrança.",
            )
        }
        return when {
            known != null -> repeated(intent, known, report)
            report.approved -> approved(intent, report)
            else -> declined(intent, report)
        }
    }

    /**
     * Aplica a venda aprovada do Smart POS que a consulta ao provedor achou (D5 da E18 do M7; ator: o sistema), em
     * transação própria e com a intenção travada (a mesma trava do reporte do TEF e da expiração). O pagamento já
     * gravado não grava de novo: confirmou esta intenção ([ProviderApprovalOutcome.ALREADY_RECORDED]), é a divergência
     * já gravada dela ([ProviderApprovalOutcome.DISCREPANCY]) ou é de outra intenção
     * ([ProviderApprovalOutcome.OTHER_INTENT]). Senão, com a intenção `PENDING`, grava a venda `RECORDED` no terminal
     * [terminalAlias], pelo provedor da intenção, e a confirma com a referência dela mantida e o instante da aprovação
     * limitado a `[criação da intenção, agora]`, com `PaymentSucceeded` no outbox; com a intenção já final
     * (`EXPIRED`, `FAILED` ou `SUCCEEDED` por outro pagamento), grava a venda `DISCREPANCY` e a divergência
     * `CARD_APPROVED_AFTER_FINAL`, sem pagamento nem evento. Quem chama já conferiu que a order casa com a intenção.
     */
    @Audited(PaymentsAudit.CONFIRM_INTENT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun recordProviderApproval(
        intentId: PaymentIntentId,
        terminalAlias: String,
        payment: TerminalPayment,
    ): ProviderApprovalOutcome {
        val intent = requireNotNull(intents.intentForUpdate(intentId)) { "Intenção $intentId inexistente" }
        val known = transactions.findByProviderPayment(payment.paymentId, CardTransactionKind.SALE)
        return if (known != null) {
            audit.noChanges()
            when {
                known.intentId != intent.id -> ProviderApprovalOutcome.OTHER_INTENT
                known.outcome == CardReportOutcome.RECORDED -> ProviderApprovalOutcome.ALREADY_RECORDED
                else -> ProviderApprovalOutcome.DISCREPANCY
            }
        } else {
            newProviderSale(intent, terminalAlias, payment)
        }
    }

    /**
     * A venda aprovada que a consulta da resolução de uma intenção segura achou (E29 do M7, D10). Não abre transação
     * nem é escrita autônoma: roda na transação do caso de uso `@Audited` da resolução, com a intenção [intent] já
     * lida `FOR UPDATE`, e faz o mesmo registro do aprovado da verificação ([recordProviderApproval]), com a
     * bandeira, os 4 últimos e a autorização da consulta, nunca do item da conciliação. Grava a venda `RECORDED` e
     * confirma a intenção pendente, com `PaymentSucceeded` no outbox. O pagamento já gravado (a corrida no índice
     * `card_transaction (provider_payment_id, kind)`) lança `DuplicateKeyException`.
     */
    fun recordHeldApproval(
        intent: PaymentIntent,
        terminalAlias: String,
        payment: TerminalPayment,
    ) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "A venda da intenção segura se grava na transação da resolução."
        }
        require(intent.status == PaymentIntentStatus.PENDING) { "A intenção segura resolvida está pendente" }
        newProviderSale(intent, terminalAlias, payment)
    }

    /**
     * A captura que a consulta da resolução de uma pré-autorização segura achou (E30 do M7). Não abre transação nem é
     * escrita autônoma: roda na transação do caso de uso `@Audited` da resolução, com a intenção de captura [intent] e
     * a pré-autorização já travadas (nessa ordem), e faz o mesmo registro de [recordProviderCapture]: a transação
     * `CAPTURE` `RECORDED`, a intenção confirmada com `PaymentSucceeded` no outbox e a pré-autorização `CAPTURED` com a
     * sobra liberada. O pagamento já gravado (a corrida no índice `card_transaction (provider_payment_id, kind)`) lança
     * `DuplicateKeyException`.
     */
    fun recordHeldCapture(
        intent: PaymentIntent,
        terminalAlias: String,
        payment: TerminalPayment,
    ) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "A captura da pré-autorização segura se grava na transação da resolução."
        }
        require(intent.status == PaymentIntentStatus.PENDING) { "A captura resolvida está pendente" }
        require(payment.amount == intent.amount) { "O capturado na order não é o valor da intenção ${intent.id}" }
        val authorizationId = requireNotNull(intent.cardAuthorizationId) { "A intenção ${intent.id} não é de captura" }
        val outcome = newProviderSale(intent, terminalAlias, payment, CardTransactionKind.CAPTURE)
        check(outcome == ProviderApprovalOutcome.RECORDED) { "A captura pendente resolvida não foi gravada" }
        capture(authorizationId, intent, now())
    }

    /**
     * Aplica a captura da pré-autorização Smart POS que a consulta à order achou (D5 da E26 do M7; ator: o sistema), em
     * transação própria, com a intenção de captura [intentId] travada e depois a pré-autorização dela (a ordem do
     * módulo). Idempotente pelo id do pagamento e o tipo `CAPTURE`, como [recordProviderApproval]. Com a intenção
     * `PENDING`: grava a transação `CAPTURE` `RECORDED` do provedor no terminal [terminalAlias], confirma a intenção
     * ([PaymentSucceeded] do capturado, o valor dela) e passa a pré-autorização a `CAPTURED`, com a sobra (o
     * pré-autorizado menos o capturado, sem arredondar) liberada. Com a intenção já final: a transação `DISCREPANCY` e
     * a divergência `CARD_APPROVED_AFTER_FINAL`, sem pagamento nem evento, e a pré-autorização não muda. Quem chama já
     * conferiu que a order casa com a pré-autorização e que o pagamento capturado é o valor da intenção.
     */
    @Audited(PaymentsAudit.CONFIRM_INTENT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun recordProviderCapture(
        intentId: PaymentIntentId,
        terminalAlias: String,
        payment: TerminalPayment,
    ): ProviderApprovalOutcome {
        val intent = requireNotNull(intents.intentForUpdate(intentId)) { "Intenção $intentId inexistente" }
        val authorizationId =
            requireNotNull(intent.cardAuthorizationId) { "A intenção $intentId não é de captura" }
        require(payment.amount == intent.amount) { "O capturado na order não é o valor da intenção $intentId" }
        val known = transactions.findByProviderPayment(payment.paymentId, CardTransactionKind.CAPTURE)
        if (known != null) {
            audit.noChanges()
            return when {
                known.intentId != intent.id -> ProviderApprovalOutcome.OTHER_INTENT
                known.outcome == CardReportOutcome.RECORDED -> ProviderApprovalOutcome.ALREADY_RECORDED
                else -> ProviderApprovalOutcome.DISCREPANCY
            }
        }
        val outcome = newProviderSale(intent, terminalAlias, payment, CardTransactionKind.CAPTURE)
        if (outcome == ProviderApprovalOutcome.RECORDED) capture(authorizationId, intent, now())
        return outcome
    }

    /**
     * A venda (ou a captura, [kind]) do provedor ainda não gravada: `RECORDED` e a confirmação, ou `DISCREPANCY` e a
     * divergência.
     */
    private fun newProviderSale(
        intent: PaymentIntent,
        terminalAlias: String,
        payment: TerminalPayment,
        kind: CardTransactionKind = CardTransactionKind.SALE,
    ): ProviderApprovalOutcome {
        val now = now()
        val pending = intent.status == PaymentIntentStatus.PENDING
        val outcome = if (pending) CardReportOutcome.RECORDED else CardReportOutcome.DISCREPANCY
        val sale = ProviderCardSale(payment.amount, payment.brand, payment.last4, payment.authorizationCode)
        val transaction =
            CardTransaction.ofProvider(
                intent.id,
                terminalAlias,
                intent.provider,
                payment.paymentId,
                sale,
                outcome,
                now,
                kind,
            )
        transactions.add(transaction)
        audit.created(PaymentsAudit.CARD_TRANSACTION, transaction.id) { transaction.auditState() }
        if (!pending) {
            val discrepancy = ConfirmationDiscrepancy.ofCard(intent.id, transaction.id, transaction.amount, now)
            audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
            discrepancies.add(discrepancy)
            return ProviderApprovalOutcome.DISCREPANCY
        }
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        val succeededAt =
            payment.approvedAt.truncatedTo(ChronoUnit.MICROS).coerceIn(intent.createdAt, maxOf(intent.createdAt, now))
        // A referência do servidor fica na intenção (a da order): o id do pagamento fica só na transação.
        if (intent.markSucceeded(intent.providerReference, succeededAt)) events.publishEvent(intent.succeeded())
        intents.flush()
        return ProviderApprovalOutcome.RECORDED
    }

    /** As transações de cartão da intenção [intentId], da mais antiga à mais nova. */
    @Transactional(readOnly = true)
    fun transactions(intentId: PaymentIntentId): List<CardTransactionView> =
        transactions.ofIntent(intentId).map(CardTransaction::view)

    /** As transações de [intentIds] como em [transactions], numa consulta (E33 do M7). */
    @Transactional(readOnly = true)
    fun transactions(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, List<CardTransactionView>> =
        transactions.ofIntents(intentIds).mapValues { (_, list) -> list.map(CardTransaction::view) }

    /**
     * O mesmo reporte de novo devolve o mesmo resultado, sem trilha nem evento. O aprovado sobre a recusa gravada do
     * mesmo par nesta intenção é a divergência `CARD_APPROVED_AFTER_DECLINE` ([approvedAfterDecline]); qualquer outro,
     * conflito.
     */
    private fun repeated(
        intent: PaymentIntent,
        known: CardTransaction,
        report: CardReport,
    ): CardReportOutcome {
        if (known.intentId != intent.id) throw conflict()
        if (known.repeatedBy(report)) {
            audit.noChanges()
            return known.outcome
        }
        if (known.outcome == CardReportOutcome.DECLINED &&
            report.approved
        ) {
            return approvedAfterDecline(intent, known, report)
        }
        throw conflict()
    }

    /**
     * O terminal reportou aprovado o par que já está gravado como recusa nesta intenção (E39 do M7; era o custo c2 da
     * E03): a intenção já é final (a recusa a falhou), então vale a regra da H14 a: a divergência fica gravada, ligada
     * à transação recusada e com o valor reportado, e a resposta é `DISCREPANCY` (desfazer se ainda puder). Uma por
     * transação: o mesmo aprovado de novo, ou outro aprovado do mesmo par, devolve `DISCREPANCY` sem gravar. A
     * transação recusada não muda (o par é único por tipo).
     */
    private fun approvedAfterDecline(
        intent: PaymentIntent,
        declined: CardTransaction,
        report: CardReport,
    ): CardReportOutcome {
        if (discrepancies.recordedForCardTransaction(declined.id)) {
            audit.noChanges()
            return CardReportOutcome.DISCREPANCY
        }
        val discrepancy =
            ConfirmationDiscrepancy.ofCard(
                intent.id,
                declined.id,
                report.amount,
                now(),
                ConfirmationDiscrepancyKind.CARD_APPROVED_AFTER_DECLINE,
            )
        audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
        discrepancies.add(discrepancy)
        return CardReportOutcome.DISCREPANCY
    }

    private fun approved(
        intent: PaymentIntent,
        report: CardReport,
    ): CardReportOutcome {
        if (intent.status != PaymentIntentStatus.PENDING) return approvedOnFinalIntent(intent, report)
        val now = now()
        record(transactionOf(intent, report, CardReportOutcome.RECORDED, now))
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        // O NSU fica só na transação: a referência da intenção (índice único do provedor) vai nula.
        if (intent.markSucceeded(null, now)) events.publishEvent(intent.succeeded())
        intents.flush()
        intent.cardAuthorizationId?.let { capture(it, intent, now) }
        return CardReportOutcome.RECORDED
    }

    /**
     * A captura aprovada da intenção [intent] confirma o capturado na pré-autorização [authorizationId] (E19 do M7):
     * trava a pré-autorização depois da intenção (a ordem de todo o módulo; a liberação trava só a pré-autorização),
     * e ela passa a `CAPTURED` com a sobra liberada. Com a captura pendente a pré-autorização está sempre
     * `AUTHORIZED`: o início da captura exige isso e a liberação não a muda enquanto a captura está pendente.
     */
    private fun capture(
        authorizationId: CardAuthorizationId,
        intent: PaymentIntent,
        now: Instant,
    ) {
        val authorization =
            requireNotNull(authorizations.findForUpdate(authorizationId)) {
                "Pré-autorização $authorizationId inexistente"
            }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.capture(intent.amount, now)
        authorizations.update(authorization)
    }

    /**
     * O aprovado numa intenção que já está final (`EXPIRED`, `FAILED` ou `SUCCEEDED` por outro NSU), D3 da E03 do M7: o
     * terminal já tem a venda, então ela fica gravada como transação `DISCREPANCY` e como a divergência
     * `CARD_APPROVED_AFTER_FINAL` para a conciliação (E05), as duas na mesma transação. A intenção não muda, não há
     * segundo pagamento nem evento. A trava da intenção, que a expiração também toma, é o que faz o reporte depois da
     * expiração cair aqui e nunca em `RECORDED`.
     */
    private fun approvedOnFinalIntent(
        intent: PaymentIntent,
        report: CardReport,
    ): CardReportOutcome {
        val now = now()
        val transaction = transactionOf(intent, report, CardReportOutcome.DISCREPANCY, now)
        record(transaction)
        val discrepancy = ConfirmationDiscrepancy.ofCard(intent.id, transaction.id, transaction.amount, now)
        audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
        discrepancies.add(discrepancy)
        return CardReportOutcome.DISCREPANCY
    }

    private fun declined(
        intent: PaymentIntent,
        report: CardReport,
    ): CardReportOutcome {
        if (intent.status != PaymentIntentStatus.PENDING) {
            // Recusa repetida, ou com a intenção já final: não há o que gravar nem mudar.
            audit.noChanges()
            return CardReportOutcome.DECLINED
        }
        val now = now()
        record(transactionOf(intent, report, CardReportOutcome.DECLINED, now))
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        if (intent.markFailed(DECLINED_CODE, now)) events.publishEvent(intent.failed())
        intents.flush()
        return CardReportOutcome.DECLINED
    }

    private fun transactionOf(
        intent: PaymentIntent,
        report: CardReport,
        outcome: CardReportOutcome,
        now: Instant,
    ) = CardTransaction.of(
        intent.id,
        intent.cardTransactionKind,
        report,
        outcome,
        currentActor.currentOrNull()?.userId,
        now,
    )

    /**
     * Se o terminal e o NSU já estão gravados em outro tipo que não [kind]: a outra transação de cartão (venda ou
     * captura), um reporte de pré-autorização ou de liberação (E19 do M7) ou um reporte de estorno TEF (E25 do M7).
     */
    private fun inAnotherKind(
        terminalId: String,
        nsu: String,
        kind: CardTransactionKind,
    ): Boolean =
        CardTransactionKind.entries.any { it != kind && transactions.find(terminalId, nsu, it) != null } ||
            CardAuthorizationReportKind.entries.any { authorizationReports.find(terminalId, nsu, it) != null } ||
            refundReports.find(terminalId, nsu) != null

    /** A transação do reporte: a captura na intenção ligada a uma pré-autorização, senão a venda. */
    private val PaymentIntent.cardTransactionKind: CardTransactionKind
        get() = if (cardAuthorizationId != null) CardTransactionKind.CAPTURE else CardTransactionKind.SALE

    /** Grava a transação e a põe na trilha; a corrida no índice do terminal e do NSU é o conflito. */
    private fun record(transaction: CardTransaction) {
        try {
            transactions.add(transaction)
        } catch (_: DuplicateKeyException) {
            throw conflict()
        }
        audit.created(PaymentsAudit.CARD_TRANSACTION, transaction.id) { transaction.auditState() }
    }

    private fun conflict() =
        ConflictException(
            PaymentsErrorCodes.CARD_REPORT_CONFLICT,
            "O terminal e o NSU já foram reportados com outros dados ou para outra cobrança.",
        )

    private fun requireValidity(validity: Duration) {
        if (validity !in PaymentsProperties.MIN_TEF_VALIDITY..PaymentsProperties.MAX_TEF_VALIDITY) {
            val message = "A validade da cobrança no cartão vai de 1 a 60 minutos."
            throw InvalidInputException(
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                message,
                listOf(FieldViolation("expiresInMinutes", PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
            )
        }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /** O código estável da falha da intenção recusada pelo terminal (nunca o código do adquirente). */
        const val DECLINED_CODE = "TEF_DECLINED"
    }
}
