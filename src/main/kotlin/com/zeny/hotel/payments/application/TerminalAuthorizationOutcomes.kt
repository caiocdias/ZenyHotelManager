package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.CardAuthorizationReport
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/** O que aplicar a order aprovada fez na pré-autorização Smart POS (D7 e D9 da E23 do M7). */
enum class ProviderApproval {
    /** A pré-autorização `PENDING` passou a `AUTHORIZED` agora. */
    AUTHORIZED,

    /** Nada mudou: já estava aprovada (ou capturada ou liberada), ou a divergência já estava gravada. */
    UNCHANGED,

    /** A pré-autorização já era `EXPIRED` ou `DECLINED`: a divergência `PROVIDER` foi gravada agora. */
    DISCREPANCY,
}

/**
 * As mudanças que a consulta ao provedor faz na pré-autorização Smart POS (E23 do M7), cada uma na sua transação, com a
 * linha da pré-autorização travada e a situação conferida de novo (o webhook, o polling e o vencimento concorrentes
 * dão uma transição só); ator: o sistema. Não consulta nem chama o provedor. Nada de dado de cartão em log nem na
 * trilha (o retrato não leva autorização, bandeira nem 4 últimos).
 */
@Service
@Suppress("LongParameterList") // as portas da aplicação da consulta
class TerminalAuthorizationOutcomes(
    private val authorizations: CardAuthorizationStore,
    private val reports: CardAuthorizationReportStore,
    private val requests: PaymentProviderRequestStore,
    private val paymentRequests: PaymentRequests,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Aplica a order aprovada de [payment] à pré-autorização [authorizationId]: a `PENDING` vira `AUTHORIZED` com a
     * validade da aprovação (D7: o instante do adquirente limitado a `[criação, agora]` mais
     * `zeny.payments.smart-pos.pre-authorization-validity`), o terminal [terminalAlias] e o id do pagamento; a
     * `EXPIRED` ou `DECLINED` não muda e grava uma só divergência `PROVIDER` (D9); a já aprovada, nada.
     */
    @Audited(PaymentsAudit.AUTHORIZE_CARD_AUTHORIZATION)
    @Transactional
    fun approve(
        authorizationId: CardAuthorizationId,
        terminalAlias: String,
        payment: TerminalPayment,
    ): ProviderApproval {
        val authorization = locked(authorizationId)
        val now = now()
        return when (authorization?.status) {
            CardAuthorizationStatus.PENDING -> {
                authorize(checkNotNull(authorization), terminalAlias, payment, now)
            }

            CardAuthorizationStatus.EXPIRED, CardAuthorizationStatus.DECLINED -> {
                discrepancy(
                    checkNotNull(authorization),
                    terminalAlias,
                    payment,
                    now,
                )
            }

            else -> {
                unchanged()
            }
        }
    }

    /** A order recusada ou cancelada no terminal: a `PENDING` passa a `DECLINED`. Devolve se mudou. */
    @Audited(PaymentsAudit.DECLINE_CARD_AUTHORIZATION)
    @Transactional
    fun decline(authorizationId: CardAuthorizationId): Boolean {
        val authorization = locked(authorizationId)
        if (authorization == null || authorization.status != CardAuthorizationStatus.PENDING) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.decline(now())
        authorizations.update(authorization)
        return true
    }

    /**
     * Vence a pré-autorização Smart POS [authorizationId] sem aprovação, com a [proof] (D8): só a `PENDING` de
     * janela do pedido já passada; com a prova pelo pedido, trava antes a linha do pedido e depois a da
     * pré-autorização (a ordem
     * do envio) e confere que ele ainda não saiu. Com a [proof] [ExpiryProof.NotPaid] (a order existe e segue sem
     * aprovação), grava na mesma transação o pedido de cancelamento da order, que quem verifica envia depois do commit.
     * Devolve se venceu; senão (inclusive aprovada por outra verificação no meio), nada muda.
     */
    @Audited(PaymentsAudit.EXPIRE_CARD_AUTHORIZATION)
    @Transactional
    fun expire(
        authorizationId: CardAuthorizationId,
        proof: ExpiryProof,
    ): Boolean {
        val now = now()
        val authorization = if (proofAllows(proof, now)) locked(authorizationId) else null
        val expirable =
            authorization != null &&
                authorization.status == CardAuthorizationStatus.PENDING &&
                now >= authorization.reportExpiresAt &&
                proof != ExpiryProof.ValidityPassed
        if (authorization == null || !expirable) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.expire(now)
        authorizations.update(authorization)
        if (proof == ExpiryProof.NotPaid) paymentRequests.enqueueTerminalAuthorizationCancel(authorizationId)
        return true
    }

    /**
     * A liberação confirmada pela consulta (D6 da E26 do M7: a order `canceled`): a `AUTHORIZED` passa a `RELEASED`,
     * com o pré-autorizado todo liberado e nada capturado, sem pagamento nem evento. Devolve se mudou; a que já não
     * está `AUTHORIZED` (outra verificação a liberou, ou ela foi capturada) não muda.
     */
    @Audited(PaymentsAudit.RELEASE_CARD_AUTHORIZATION)
    @Transactional
    fun release(authorizationId: CardAuthorizationId): Boolean {
        val authorization = locked(authorizationId)
        if (authorization == null || authorization.status != CardAuthorizationStatus.AUTHORIZED) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        authorization.release(now())
        authorizations.update(authorization)
        return true
    }

    private fun authorize(
        authorization: CardAuthorization,
        terminalAlias: String,
        payment: TerminalPayment,
        now: Instant,
    ): ProviderApproval {
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, authorization.id.value) { authorization.auditState() }
        val approvedAt =
            payment.approvedAt
                .truncatedTo(ChronoUnit.MICROS)
                .coerceIn(authorization.createdAt, maxOf(authorization.createdAt, now))
        authorization.authorizeByProvider(
            terminalAlias,
            payment.paymentId,
            payment.authorizationCode,
            payment.brand,
            payment.last4,
            approvedAt + properties.smartPos.preAuthorizationValidity,
            now,
        )
        authorizations.update(authorization)
        return ProviderApproval.AUTHORIZED
    }

    /** A aprovação achada com a pré-autorização final: uma divergência `PROVIDER`, e ela não muda (D9). */
    private fun discrepancy(
        authorization: CardAuthorization,
        terminalAlias: String,
        payment: TerminalPayment,
        now: Instant,
    ): ProviderApproval {
        if (reports.providerReportExists(authorization.id)) return unchanged()
        val report =
            CardAuthorizationReport.ofProvider(
                authorization.id,
                terminalAlias,
                payment.amount,
                payment.authorizationCode,
                payment.brand,
                payment.last4,
                now,
            )
        reports.add(report)
        audit.created(PaymentsAudit.CARD_AUTHORIZATION_REPORT_ENTRY, report.id) { report.auditState() }
        // A reserva achada depois de um vencimento sem cancelamento (prova NotFound) ainda está no cartão: o pedido de
        // cancelamento entra na mesma transação (idempotente; exige o início SENT) e quem verifica o envia depois.
        if (authorization.status == CardAuthorizationStatus.EXPIRED) {
            paymentRequests.enqueueTerminalAuthorizationCancel(authorization.id)
        }
        return ProviderApproval.DISCREPANCY
    }

    private fun unchanged(): ProviderApproval {
        audit.noChanges()
        return ProviderApproval.UNCHANGED
    }

    /** A pré-autorização Smart POS com a linha travada; `null` se não existe ou é do TEF. */
    private fun locked(authorizationId: CardAuthorizationId): CardAuthorization? =
        authorizations.findForUpdate(authorizationId)?.takeIf { it.mode == CardMode.SMART_POS }

    /**
     * A prova pelo pedido: `NeverSent` exige o pedido ainda sem sair (nem `SENT` nem com a marca de escrita em curso);
     * `NotFound`, sem tomada vigente e com a marca no ambiente da conexão vigente (a consulta noutro ambiente não prova
     * nada). A consulta que viu a order sem aprovação ([ExpiryProof.NotPaid]) não depende do pedido.
     */
    private fun proofAllows(
        proof: ExpiryProof,
        now: Instant,
    ): Boolean =
        when (proof) {
            ExpiryProof.NotPaid -> {
                true
            }

            ExpiryProof.ValidityPassed -> {
                false
            }

            is ExpiryProof.NeverSent -> {
                requests.findForUpdate(proof.requestId)?.let {
                    it.status != ProviderRequestStatus.SENT && !it.inFlight
                } == true
            }

            is ExpiryProof.NotFound -> {
                requests.findForUpdate(proof.requestId)?.let { request ->
                    request.status != ProviderRequestStatus.SENT &&
                        request.claimedUntil.let { it == null || it < now } &&
                        markedInCurrentEnvironment(request.provider, request.claimedEnvironment)
                } == true
            }
        }

    private fun markedInCurrentEnvironment(
        provider: PaymentProviderCode,
        marked: PaymentProviderEnvironment?,
    ): Boolean = marked != null && connections.current(provider)?.environment == marked

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}
