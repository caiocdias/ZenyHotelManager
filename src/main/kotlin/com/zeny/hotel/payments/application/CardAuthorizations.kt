package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationRequest
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationTerminalView
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardIntentView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.CardAuthorizationReport
import com.zeny.hotel.payments.domain.CardAuthorizationReportKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.DomainException
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** As pré-autorizações de cartão (`payments.card_authorization`), na transação corrente. */
interface CardAuthorizationStore {
    fun add(authorization: CardAuthorization)

    /** A pré-autorização; `null` se não existe. */
    fun find(id: CardAuthorizationId): CardAuthorization?

    /**
     * Até [limit] pré-autorizações gravadas `AUTHORIZED` com `valid_until` antes de [to] e, no TEF, a partir de [from]
     * (a Smart POS vencida vem sempre), em ordem de validade e id (a leitura do fechamento do dia, E28 do M7). Sem
     * trava.
     */
    fun toReview(
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<CardAuthorization>

    /** A pré-autorização com a linha travada (`SELECT … FOR UPDATE`); `null` se não existe. */
    fun findForUpdate(id: CardAuthorizationId): CardAuthorization?

    /** Grava a situação e os dados da pré-autorização travada, subindo a versão. */
    fun update(authorization: CardAuthorization)

    /**
     * Até [limit] pré-autorizações TEF `PENDING` com a janela do reporte passada em [now], as mais vencidas primeiro (a
     * seleção do job `payments-tef-expiry`; a do Smart POS só vence com a prova da consulta, E23 do M7). Sem trava:
     * quem expira trava e confere de novo.
     */
    fun overdue(
        now: Instant,
        limit: Int,
    ): List<CardAuthorizationId>
}

/** Os reportes do terminal sobre as pré-autorizações (`payments.card_authorization_report`, *append-only*). */
interface CardAuthorizationReportStore {
    /** Grava o reporte; o terminal, o NSU e o tipo já gravados (inclusive na corrida): `DuplicateKeyException`. */
    fun add(report: CardAuthorizationReport)

    /** Se a pré-autorização já tem a divergência da aprovação achada pelo provedor (`PROVIDER`, E23 do M7). */
    fun providerReportExists(authorizationId: CardAuthorizationId): Boolean

    /** O reporte do terminal e do NSU (normalizados) no [kind]; `null` se não há. */
    fun find(
        terminalId: String,
        nsu: String,
        kind: CardAuthorizationReportKind,
    ): CardAuthorizationReport?
}

/**
 * A pré-autorização de cartão no terminal TEF (E19 do M7), o início da do Smart POS (E23) e a captura dela (E26), atrás
 * da [com.zeny.hotel.payments.PaymentsApi]: [start] a grava `PENDING`, [report] aplica o resultado do terminal em duas
 * fases (idempotente por terminal e NSU), [expire] a vence sem reporte, [startCapture] cria a intenção de captura (o
 * reporte dela é o do [CardPayments]), [release] aplica a liberação reportada e [authorization] a lê. Não é intenção de
 * pagamento: só a captura cria uma, e nunca publica `PaymentSucceeded` por conta própria. Quem só mexe na pré-
 * autorização trava só ela. Não confere permissão. Nada de NSU ou autorização em log, trilha ou texto de erro.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da pré-autorização e os passos do reporte
class CardAuthorizations(
    private val authorizations: CardAuthorizationStore,
    private val reports: CardAuthorizationReportStore,
    private val refundReports: TefRefundReportStore,
    private val transactions: CardTransactionStore,
    private val intents: PaymentIntentStore,
    private val providers: PaymentProviders,
    private val terminalAuthorizations: TerminalAuthorizations,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
) {
    /**
     * Inicia a pré-autorização (ver [com.zeny.hotel.payments.PaymentsApi.startCardAuthorization]). Terminal no TEF, ou
     * Smart POS sem terminal: `400 PAYMENT_INTENT_INVALID`. TEF: desligado `422 PAYMENT_TEF_NOT_ENABLED`, o valor ou a
     * janela fora da faixa `400 PAYMENT_INTENT_INVALID`. Smart POS (E23 do M7): o valor e a janela (a pedida ou a
     * padrão `zeny.payments.smart-pos.intent-validity`) na mesma faixa, depois o provedor de cartão com conexão (`422
     * PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`) e o apelido (`400 CARD_TERMINAL_UNKNOWN`); grava a pré-autorização, a
     * linha do terminal e o pedido da order, e nada sai para o provedor. Nos recusados nada é gravado.
     */
    @Audited(PaymentsAudit.START_CARD_AUTHORIZATION)
    @Transactional
    fun start(request: CardAuthorizationRequest): CardAuthorizationView {
        requireTerminalOfMode(request)
        val smartPos = request.mode == CardMode.SMART_POS
        if (!smartPos && !properties.tef.enabled) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED,
                "O cartão no terminal TEF não está ligado.",
            )
        }
        requireAmount(request.amount)
        val default = if (smartPos) properties.smartPos.intentValidity else properties.tef.intentValidity
        val window = (request.expiresIn ?: default).also(::requireWindow)
        val terminal = if (smartPos) terminalAuthorizations.resolve(checkNotNull(request.terminal)) else null
        val now = now()
        val authorization =
            CardAuthorization.start(
                request.purpose,
                request.target,
                request.amount,
                currentActor.currentOrNull()?.userId,
                now,
                now + window,
                request.mode,
            )
        audit.created(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorizations.add(authorization)
        if (terminal != null) terminalAuthorizations.open(authorization.id, terminal, now)
        return authorization.view(now, null)
    }

    /** O terminal vai com o modo: obrigatório no Smart POS e proibido no TEF (`400 PAYMENT_INTENT_INVALID`). */
    private fun requireTerminalOfMode(request: CardAuthorizationRequest) {
        val hasTerminal = !request.terminal.isNullOrBlank()
        if (hasTerminal != (request.mode == CardMode.SMART_POS)) {
            val message =
                if (request.mode == CardMode.SMART_POS) {
                    "A pré-autorização Smart POS exige o terminal."
                } else {
                    "A pré-autorização TEF não escolhe terminal."
                }
            throw InvalidInputException(
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                message,
                listOf(FieldViolation("terminal", PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
            )
        }
    }

    /**
     * Aplica o [report] do terminal à pré-autorização [authorizationId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.reportCardAuthorizationResult]). Trava a pré-autorização; confere o valor;
     * com o terminal e o NSU já gravados, repete o resultado (mesma pré-autorização, mesmos dados) ou recusa com `409
     * CARD_REPORT_CONFLICT` (também o par já gravado em outro tipo); senão aplica pela situação dela. O `23505` da
     * corrida entre dois reportes do mesmo par também é o `409`, nunca um `500`.
     */
    @Audited(PaymentsAudit.CARD_AUTHORIZATION_REPORT)
    @Transactional
    fun report(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome {
        report.nsu?.let { transactions.lockPair(report.terminalId, it) }
        val authorization = locked(authorizationId).also(::requireTef)
        // O par já gravado vem antes do valor: o replay de um reporte gravado nunca manda desfazê-lo.
        val known =
            report.nsu?.let { reports.find(report.terminalId, it, CardAuthorizationReportKind.PRE_AUTHORIZATION) }
        if (known == null) requireNotInAnotherKind(report, PRE_AUTHORIZATION)
        if (known == null && report.amount != authorization.amount) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AMOUNT_MISMATCH,
                "O valor da pré-autorização no terminal não é o valor pedido.",
            )
        }
        return when {
            known != null -> repeated(authorization, known, report)
            report.approved -> approved(authorization, report)
            else -> declined(authorization, report)
        }
    }

    /**
     * Vence a pré-autorização [authorizationId] sem reporte (ator: o sistema): trava a linha e confere de novo, então a
     * aprovada entre a seleção e a expiração não vence. Devolve se venceu.
     */
    @Audited(PaymentsAudit.EXPIRE_CARD_AUTHORIZATION)
    @Transactional
    fun expire(authorizationId: CardAuthorizationId): Boolean {
        val now = now()
        val authorization = authorizations.findForUpdate(authorizationId)
        // A pré-autorização Smart POS não vence por aqui: só com a prova da consulta (E23 do M7).
        if (authorization == null || authorization.mode != CardMode.TEF || !authorization.expirableAt(now)) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.expire(now)
        authorizations.update(authorization)
        return true
    }

    /**
     * Inicia a captura da pré-autorização [authorizationId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.startCardCapture]): trava só a pré-autorização (o início não toca intenção
     * existente), recusa na ordem do contrato ([captureRefusal]) e cria a intenção `PENDING` ligada a ela. A trava
     * enfileira duas capturas ao mesmo tempo: a segunda vê a primeira pendente. TEF: a intenção do provedor `TEF`, que
     * o terminal reporta. Smart POS (D4 da E26 do M7): antes de tudo, o provedor da pré-autorização com terminal e
     * conexão; a intenção é desse provedor, com a referência do servidor e a validade
     * `zeny.payments.smart-pos.intent-validity`, e o pedido da captura e a verificação devida agora entram na mesma
     * transação ([TerminalAuthorizations.openCapture]).
     */
    @Audited(PaymentsAudit.START_CARD_CAPTURE)
    @Transactional
    fun startCapture(
        authorizationId: CardAuthorizationId,
        amount: Money,
        purpose: PaymentPurpose,
    ): CardIntentView {
        val authorization = locked(authorizationId)
        val smartPos = authorization.mode == CardMode.SMART_POS
        // O provedor da pré-autorização vem antes de tudo, no lugar do TEF desligado.
        val provider =
            if (smartPos) {
                terminalAuthorizations.captureProvider(
                    authorization.id,
                )
            } else {
                PaymentProviderCode.TEF
            }
        val now = now()
        val held = smartPos && terminalAuthorizations.held(authorization.id)
        val releasing = smartPos && terminalAuthorizations.releaseRequested(authorization.id)
        captureRefusal(authorization, amount, now, held, releasing)?.let { throw it }
        val validity = if (smartPos) properties.smartPos.intentValidity else properties.tef.intentValidity
        val intent =
            PaymentIntent.start(
                purpose,
                authorization.target,
                amount,
                provider,
                currentActor.currentOrNull()?.userId,
                now,
                now + validity,
                authorization.id,
            )
        if (smartPos) intent.markPending(PaymentIdentifiers.newServerReference())
        audit.created(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intents.add(intent)
        if (!smartPos) {
            when (val outcome = providers.of(PaymentProviderCode.TEF).start(intent, null)) {
                is ProviderOutcome.Pending -> intent.markPending(outcome.reference)
                else -> error("O provedor TEF só deixa a intenção pendente")
            }
        }
        intents.flush()
        if (smartPos) terminalAuthorizations.openCapture(intent.id, authorization.id, now)
        return CardIntentView(
            intent.id,
            intent.amount,
            authorization.mode,
            intent.status,
            checkNotNull(intent.expiresAt),
        )
    }

    /** A intenção de captura [intentId] relida (a de uma pré-autorização); `null` se não existe ou não é de captura. */
    @Transactional(readOnly = true)
    fun captureIntent(intentId: PaymentIntentId): CardIntentView? {
        val intent = intents.intent(intentId)?.takeIf { it.cardAuthorizationId != null } ?: return null
        val mode = if (intent.provider == PaymentProviderCode.TEF) CardMode.TEF else CardMode.SMART_POS
        return CardIntentView(intent.id, intent.amount, mode, intent.status, checkNotNull(intent.expiresAt))
    }

    /**
     * A recusa da captura da pré-autorização já travada, na ordem do contrato: o TEF desligado (`422
     * PAYMENT_TEF_NOT_ENABLED`, só no TEF), [amount] não positivo (`400 PAYMENT_INTENT_INVALID`), vencida em [now]
     * (`422 CARD_AUTHORIZATION_EXPIRED`), fora de `AUTHORIZED` ou [held] pela verificação da order (`409
     * CARD_AUTHORIZATION_NOT_ACTIVE`), com a liberação pedida ([releasing]: `409
     * CARD_RELEASE_IN_PROGRESS`), com captura pendente (`409 CARD_CAPTURE_IN_PROGRESS`) e [amount] acima do
     * pré-autorizado (`422 CARD_CAPTURE_EXCEEDS_AUTHORIZED`); `null` se a captura pode começar.
     */
    private fun captureRefusal(
        authorization: CardAuthorization,
        amount: Money,
        now: Instant,
        held: Boolean,
        releasing: Boolean,
    ): DomainException? {
        val status = authorization.statusAt(now)
        return when {
            authorization.mode == CardMode.TEF && !properties.tef.enabled -> {
                BusinessRuleException(
                    PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED,
                    "O cartão no terminal TEF não está ligado.",
                )
            }

            !amount.isPositive() -> {
                invalid("amount", "O valor da captura precisa ser positivo.")
            }

            status == CardAuthorizationStatus.EXPIRED -> {
                BusinessRuleException(
                    PaymentsErrorCodes.CARD_AUTHORIZATION_EXPIRED,
                    "A pré-autorização venceu e não pode mais ser capturada.",
                )
            }

            status != CardAuthorizationStatus.AUTHORIZED || held -> {
                ConflictException(
                    PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE,
                    "A pré-autorização não está autorizada para captura.",
                )
            }

            releasing -> {
                ConflictException(
                    PaymentsErrorCodes.CARD_RELEASE_IN_PROGRESS,
                    "A pré-autorização já tem a liberação pedida.",
                )
            }

            captureInProgress(authorization) -> {
                ConflictException(
                    PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS,
                    "A pré-autorização já tem uma captura em andamento.",
                )
            }

            amount > authorization.amount -> {
                BusinessRuleException(
                    PaymentsErrorCodes.CARD_CAPTURE_EXCEEDS_AUTHORIZED,
                    "O valor da captura passa do valor pré-autorizado.",
                )
            }

            else -> {
                null
            }
        }
    }

    /**
     * Aplica a liberação reportada pelo terminal à pré-autorização [authorizationId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.reportCardAuthorizationRelease]). Trava só a pré-autorização; confere o
     * valor; com o terminal, o NSU e `RELEASE` já gravados, repete o resultado ou recusa com `409
     * CARD_REPORT_CONFLICT`. A captura pendente é lida com a pré-autorização travada: o reporte da captura trava a
     * intenção e só depois a pré-autorização, então ou a captura ainda está pendente aqui, ou já deixou a
     * pré-autorização `CAPTURED`; nos dois casos a liberação é a divergência.
     */
    @Audited(PaymentsAudit.RELEASE_CARD_AUTHORIZATION)
    @Transactional
    fun release(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome {
        report.nsu?.let { transactions.lockPair(report.terminalId, it) }
        val authorization = locked(authorizationId).also(::requireTef)
        // O par já gravado vem antes do valor: o replay de uma liberação gravada nunca manda desfazê-la.
        val known = report.nsu?.let { reports.find(report.terminalId, it, CardAuthorizationReportKind.RELEASE) }
        if (known == null) requireNotInAnotherKind(report, CardAuthorizationReportKind.RELEASE)
        if (known == null && report.amount != authorization.amount) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AMOUNT_MISMATCH,
                "O valor da liberação no terminal não é o valor pré-autorizado.",
            )
        }
        val now = now()
        val kind = CardAuthorizationReportKind.RELEASE
        return when {
            known != null -> {
                repeated(authorization, known, report)
            }

            !report.approved -> {
                record(reportOf(authorization, kind, report, CardReportOutcome.DECLINED, now))
                CardReportOutcome.DECLINED
            }

            authorization.status != CardAuthorizationStatus.AUTHORIZED || captureInProgress(authorization) -> {
                // O terminal já liberou: fica gravado para a conciliação e a pré-autorização não muda (H14 a).
                record(reportOf(authorization, kind, report, CardReportOutcome.DISCREPANCY, now))
                CardReportOutcome.DISCREPANCY
            }

            else -> {
                record(reportOf(authorization, kind, report, CardReportOutcome.RECORDED, now))
                audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
                authorization.release(now)
                authorizations.update(authorization)
                CardReportOutcome.RECORDED
            }
        }
    }

    /**
     * Pede a liberação da pré-autorização Smart POS [authorizationId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.releaseCardAuthorization], D6 da E26 do M7): trava só a pré-autorização (a
     * captura a trava antes de ler a liberação, então uma das duas passa), recusa na ordem do contrato e grava o pedido
     * de cancelamento da order, com a verificação devida agora ([TerminalAuthorizations.openRelease]). A liberação já
     * pedida, com a pré-autorização `AUTHORIZED` ou `RELEASED`, devolve a leitura sem gravar.
     */
    @Audited(PaymentsAudit.RELEASE_CARD_AUTHORIZATION)
    @Transactional
    fun requestRelease(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView {
        val authorization = locked(authorizationId).also(::requireSmartPos)
        terminalAuthorizations.captureProvider(authorization.id)
        val status = authorization.status
        val active = status == CardAuthorizationStatus.AUTHORIZED || status == CardAuthorizationStatus.RELEASED
        if (active && terminalAuthorizations.releaseRequested(authorization.id)) {
            audit.noChanges()
        } else {
            releaseRefusal(authorization)?.let { throw it }
            terminalAuthorizations.openRelease(authorization.id, now())
        }
        return checkNotNull(terminalAuthorizations.terminal(authorization.id)) {
            "Pré-autorização $authorizationId no terminal não relida"
        }
    }

    /**
     * A recusa da liberação, depois do provedor e da liberação já pedida: segura pela verificação ou fora de
     * `AUTHORIZED` gravado (`409 CARD_AUTHORIZATION_NOT_ACTIVE`; a `AUTHORIZED` vencida pela validade passa) e captura
     * pendente (`409 CARD_CAPTURE_IN_PROGRESS`).
     */
    private fun releaseRefusal(authorization: CardAuthorization): DomainException? =
        when {
            authorization.status != CardAuthorizationStatus.AUTHORIZED ||
                terminalAuthorizations.held(authorization.id) -> {
                ConflictException(
                    PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE,
                    "A pré-autorização não está autorizada para liberação.",
                )
            }

            captureInProgress(authorization) -> {
                ConflictException(
                    PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS,
                    "A pré-autorização tem uma captura em andamento.",
                )
            }

            else -> {
                null
            }
        }

    /** A liberação pedida é do Smart POS: o TEF a reporta, `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`. */
    private fun requireSmartPos(authorization: CardAuthorization) {
        if (authorization.mode != CardMode.SMART_POS) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED,
                "A liberação da pré-autorização TEF é reportada pelo terminal, não pedida ao servidor.",
            )
        }
    }

    /**
     * Um terminal e um NSU são uma operação só no terminal: o par do [report] já gravado como transação de cartão
     * (venda ou captura), no outro tipo de reporte que não [kind] ou como reporte de estorno TEF (E25 do M7) é `409
     * CARD_REPORT_CONFLICT`, sem gravar nada.
     */
    private fun requireNotInAnotherKind(
        report: CardReport,
        kind: CardAuthorizationReportKind,
    ) {
        val nsu = report.nsu ?: return
        val elsewhere =
            CardTransactionKind.entries.any { transactions.find(report.terminalId, nsu, it) != null } ||
                CardAuthorizationReportKind.entries.any {
                    it != kind && reports.find(report.terminalId, nsu, it) != null
                } ||
                refundReports.find(report.terminalId, nsu) != null
        if (elsewhere) throw conflict()
    }

    /**
     * O resultado e a liberação reportados são do terminal TEF: o Smart POS é `422
     * CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`.
     */
    private fun requireTef(authorization: CardAuthorization) {
        if (authorization.mode != CardMode.TEF) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED,
                "O resultado e a liberação da pré-autorização do Smart POS não são reportados ao servidor.",
            )
        }
    }

    private fun captureInProgress(authorization: CardAuthorization): Boolean =
        intents.latestCaptureOf(authorization.id)?.status == PaymentIntentStatus.PENDING

    private fun locked(authorizationId: CardAuthorizationId): CardAuthorization =
        requireNotNull(authorizations.findForUpdate(authorizationId)) { "Pré-autorização $authorizationId inexistente" }

    /** A seleção do job `payments-tef-expiry`: ver [CardAuthorizationStore.overdue]. */
    @Transactional(readOnly = true)
    fun overdue(
        now: Instant,
        limit: Int,
    ): List<CardAuthorizationId> = authorizations.overdue(now, limit)

    /** A pré-autorização [authorizationId] como está em agora; `null` se não existe. */
    @Transactional(readOnly = true)
    fun authorization(authorizationId: CardAuthorizationId): CardAuthorizationView? =
        authorizations.find(authorizationId)?.view(now(), intents.latestCaptureOf(authorizationId)?.id)

    /** As `AUTHORIZED` gravadas a rever na janela como estão em agora (E28 do M7), ver [CardAuthorizationStore]. */
    @Transactional(readOnly = true)
    fun toReview(
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<CardAuthorizationView> {
        val now = now()
        return authorizations.toReview(from, to, limit).map { it.view(now, intents.latestCaptureOf(it.id)?.id) }
    }

    /** O mesmo reporte de novo devolve o mesmo resultado, sem trilha; qualquer outro, conflito. */
    private fun repeated(
        authorization: CardAuthorization,
        known: CardAuthorizationReport,
        report: CardReport,
    ): CardReportOutcome {
        if (known.authorizationId != authorization.id || !known.repeatedBy(report)) throw conflict()
        audit.noChanges()
        return known.outcome
    }

    /**
     * O aprovado numa `PENDING` a autoriza (`RECORDED`). Com ela já final ou já aprovada por outro NSU, o terminal já
     * tem a venda: o reporte fica gravado como `DISCREPANCY` e a pré-autorização não muda (nunca some sem rastro).
     */
    private fun approved(
        authorization: CardAuthorization,
        report: CardReport,
    ): CardReportOutcome {
        val now = now()
        if (authorization.status != CardAuthorizationStatus.PENDING) {
            record(reportOf(authorization, PRE_AUTHORIZATION, report, CardReportOutcome.DISCREPANCY, now))
            return CardReportOutcome.DISCREPANCY
        }
        record(reportOf(authorization, PRE_AUTHORIZATION, report, CardReportOutcome.RECORDED, now))
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.authorize(report, now + properties.tef.preAuthorizationValidity, now)
        authorizations.update(authorization)
        return CardReportOutcome.RECORDED
    }

    private fun declined(
        authorization: CardAuthorization,
        report: CardReport,
    ): CardReportOutcome {
        if (authorization.status != CardAuthorizationStatus.PENDING) {
            // Com a pré-autorização já final ou aprovada: não há o que gravar nem mudar.
            audit.noChanges()
            return CardReportOutcome.DECLINED
        }
        val now = now()
        record(reportOf(authorization, PRE_AUTHORIZATION, report, CardReportOutcome.DECLINED, now))
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.decline(now)
        authorizations.update(authorization)
        return CardReportOutcome.DECLINED
    }

    private fun reportOf(
        authorization: CardAuthorization,
        kind: CardAuthorizationReportKind,
        report: CardReport,
        outcome: CardReportOutcome,
        now: Instant,
    ) = CardAuthorizationReport.of(
        authorization.id,
        kind,
        report,
        outcome,
        currentActor.currentOrNull()?.userId,
        now,
    )

    /** Grava o reporte e o põe na trilha; a corrida no índice do terminal e do NSU é o conflito. */
    private fun record(report: CardAuthorizationReport) {
        try {
            reports.add(report)
        } catch (_: DuplicateKeyException) {
            throw conflict()
        }
        audit.created(PaymentsAudit.CARD_AUTHORIZATION_REPORT_ENTRY, report.id) { report.auditState() }
    }

    private fun conflict() =
        ConflictException(
            PaymentsErrorCodes.CARD_REPORT_CONFLICT,
            "O terminal e o NSU já foram reportados com outros dados ou para outra pré-autorização.",
        )

    private fun requireAmount(amount: Money) {
        if (amount < MIN_AMOUNT || amount > MAX_AMOUNT) {
            throw invalid("amount", "O valor da pré-autorização vai de 0,01 a 1.000.000,00.")
        }
    }

    private fun requireWindow(window: Duration) {
        if (window !in PaymentsProperties.MIN_TEF_VALIDITY..PaymentsProperties.MAX_TEF_VALIDITY) {
            throw invalid("expiresInMinutes", "A janela do reporte da pré-autorização vai de 1 a 60 minutos.")
        }
    }

    private fun invalid(
        field: String,
        message: String,
    ) = InvalidInputException(
        PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
        message,
        listOf(FieldViolation(field, PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
    )

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        val PRE_AUTHORIZATION = CardAuthorizationReportKind.PRE_AUTHORIZATION
        val MIN_AMOUNT: Money = Money.of("0.01")
        val MAX_AMOUNT: Money = Money.of("1000000.00")
    }
}
