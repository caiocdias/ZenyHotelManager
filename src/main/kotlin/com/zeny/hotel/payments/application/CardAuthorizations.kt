package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationRequest
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.CardAuthorizationReport
import com.zeny.hotel.payments.domain.CardAuthorizationReportKind
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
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

    /** A pré-autorização com a linha travada (`SELECT … FOR UPDATE`); `null` se não existe. */
    fun findForUpdate(id: CardAuthorizationId): CardAuthorization?

    /** Grava a situação e os dados da pré-autorização travada, subindo a versão. */
    fun update(authorization: CardAuthorization)

    /**
     * Até [limit] pré-autorizações `PENDING` com a janela do reporte passada em [now], as mais vencidas primeiro (a
     * seleção do job `payments-tef-expiry`). Sem trava: quem expira trava e confere de novo.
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

    /** O reporte do terminal e do NSU (normalizados) no [kind]; `null` se não há. */
    fun find(
        terminalId: String,
        nsu: String,
        kind: CardAuthorizationReportKind,
    ): CardAuthorizationReport?
}

/**
 * A pré-autorização de cartão no terminal TEF (E19 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: [start] a
 * grava `PENDING`, [report] aplica o resultado do terminal em duas fases (idempotente por terminal e NSU), [expire] a
 * vence sem reporte e [authorization] a lê. Não é intenção de pagamento: nunca cria intenção nem publica
 * `PaymentSucceeded`. Quem só mexe na pré-autorização trava só ela. Não confere permissão. Nada de NSU ou autorização
 * em log, trilha ou texto de erro.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da pré-autorização e os passos do reporte
class CardAuthorizations(
    private val authorizations: CardAuthorizationStore,
    private val reports: CardAuthorizationReportStore,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
) {
    /**
     * Inicia a pré-autorização (ver [com.zeny.hotel.payments.PaymentsApi.startCardAuthorization]): o Smart POS é `422
     * CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`, o TEF desligado `422 PAYMENT_TEF_NOT_ENABLED`, o valor ou a janela
     * fora da faixa `400 PAYMENT_INTENT_INVALID`.
     */
    @Audited(PaymentsAudit.START_CARD_AUTHORIZATION)
    @Transactional
    fun start(request: CardAuthorizationRequest): CardAuthorizationView {
        if (request.mode != CardMode.TEF) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED,
                "A pré-autorização de cartão só existe no terminal TEF.",
            )
        }
        if (!properties.tef.enabled) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED,
                "O cartão no terminal TEF não está ligado.",
            )
        }
        requireAmount(request.amount)
        val window = (request.expiresIn ?: properties.tef.intentValidity).also(::requireWindow)
        val now = now()
        val authorization =
            CardAuthorization.start(
                request.purpose,
                request.target,
                request.amount,
                currentActor.currentOrNull()?.userId,
                now,
                now + window,
            )
        audit.created(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorizations.add(authorization)
        return authorization.view(now, null)
    }

    /**
     * Aplica o [report] do terminal à pré-autorização [authorizationId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.reportCardAuthorizationResult]). Trava a pré-autorização; confere o valor;
     * com o terminal e o NSU já gravados, repete o resultado (mesma pré-autorização, mesmos dados) ou recusa com `409
     * CARD_REPORT_CONFLICT`; senão aplica pela situação dela. O `23505` da corrida entre dois reportes do mesmo par
     * também é o `409`, nunca um `500`.
     */
    @Audited(PaymentsAudit.CARD_AUTHORIZATION_REPORT)
    @Transactional
    fun report(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome {
        val authorization =
            requireNotNull(authorizations.findForUpdate(authorizationId)) {
                "Pré-autorização $authorizationId inexistente"
            }
        // O par já gravado vem antes do valor: o replay de um reporte gravado nunca manda desfazê-lo.
        val known =
            report.nsu?.let { reports.find(report.terminalId, it, CardAuthorizationReportKind.PRE_AUTHORIZATION) }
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
        if (authorization == null || !authorization.expirableAt(now)) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.expire(now)
        authorizations.update(authorization)
        return true
    }

    /** A seleção do job `payments-tef-expiry`: ver [CardAuthorizationStore.overdue]. */
    @Transactional(readOnly = true)
    fun overdue(
        now: Instant,
        limit: Int,
    ): List<CardAuthorizationId> = authorizations.overdue(now, limit)

    /** A pré-autorização [authorizationId] como está em agora; `null` se não existe. */
    @Transactional(readOnly = true)
    fun authorization(authorizationId: CardAuthorizationId): CardAuthorizationView? =
        // A última intenção de captura entra com a captura (Task 2).
        authorizations.find(authorizationId)?.view(now(), null)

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
            record(reportOf(authorization, report, CardReportOutcome.DISCREPANCY, now))
            return CardReportOutcome.DISCREPANCY
        }
        record(reportOf(authorization, report, CardReportOutcome.RECORDED, now))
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
        record(reportOf(authorization, report, CardReportOutcome.DECLINED, now))
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.decline(now)
        authorizations.update(authorization)
        return CardReportOutcome.DECLINED
    }

    private fun reportOf(
        authorization: CardAuthorization,
        report: CardReport,
        outcome: CardReportOutcome,
        now: Instant,
    ) = CardAuthorizationReport.of(
        authorization.id,
        CardAuthorizationReportKind.PRE_AUTHORIZATION,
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
        val MIN_AMOUNT: Money = Money.of("0.01")
        val MAX_AMOUNT: Money = Money.of("1000000.00")
    }
}
