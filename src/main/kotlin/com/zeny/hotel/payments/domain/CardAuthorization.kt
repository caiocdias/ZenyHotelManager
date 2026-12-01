package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import java.time.Instant
import java.util.UUID

/**
 * A pré-autorização de cartão no terminal TEF (E19 do M7; `payments.card_authorization`): um agregado próprio, que não
 * é intenção de pagamento e nunca publica `PaymentSucceeded`. Nasce `PENDING` com a janela do reporte
 * ([reportExpiresAt]); o reporte aprovado a leva a `AUTHORIZED` com os dados do terminal e a validade ([validUntil]),
 * o recusado a `DECLINED`, e a janela vencida a `EXPIRED`. Muda sempre sob a trava da linha ([version] e
 * [updatedAt] sobem a cada mudança gravada). O NSU e a autorização só ficam aqui e no reporte; o `toString` e o retrato
 * da trilha não os mostram (RNF-10: nunca o número do cartão).
 */
@Suppress("LongParameterList", "TooManyFunctions") // as colunas e as transições da pré-autorização
class CardAuthorization(
    val id: CardAuthorizationId,
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val mode: CardMode,
    status: CardAuthorizationStatus,
    val reportExpiresAt: Instant,
    validUntil: Instant?,
    terminalId: String?,
    acquirer: String?,
    nsu: String?,
    authorizationCode: String?,
    brand: String?,
    last4: String?,
    providerPaymentId: String?,
    capturedAmount: Money,
    releasedAmount: Money,
    val createdAt: Instant,
    val createdBy: UserId?,
    updatedAt: Instant,
    version: Long,
) {
    var status: CardAuthorizationStatus = status
        private set
    var validUntil: Instant? = validUntil
        private set
    var terminalId: String? = terminalId
        private set
    var acquirer: String? = acquirer
        private set
    var nsu: String? = nsu
        private set
    var authorizationCode: String? = authorizationCode
        private set
    var brand: String? = brand
        private set
    var last4: String? = last4
        private set

    /** O id do pagamento da order no adquirente: só na pré-autorização Smart POS aprovada pela consulta (E23). */
    var providerPaymentId: String? = providerPaymentId
        private set
    var capturedAmount: Money = capturedAmount
        private set
    var releasedAmount: Money = releasedAmount
        private set
    var updatedAt: Instant = updatedAt
        private set
    var version: Long = version
        private set

    /** A situação em [now]: a `AUTHORIZED` de validade passada é `EXPIRED` (a leitura não grava nada). */
    fun statusAt(now: Instant): CardAuthorizationStatus =
        if (status == CardAuthorizationStatus.AUTHORIZED && validUntil.let { it != null && now >= it }) {
            CardAuthorizationStatus.EXPIRED
        } else {
            status
        }

    /**
     * Pendente, do TEF e com a janela do reporte já passada em [now]: o job vence. A do Smart POS só vence com a prova
     * da consulta (E23 do M7).
     */
    fun expirableAt(now: Instant): Boolean =
        mode == CardMode.TEF && status == CardAuthorizationStatus.PENDING && now >= reportExpiresAt

    /** O reporte aprovado numa `PENDING`: `AUTHORIZED` com os dados do terminal e a validade até [validUntil]. */
    fun authorize(
        report: CardReport,
        validUntil: Instant,
        now: Instant,
    ) {
        check(status == CardAuthorizationStatus.PENDING) { "Só a pré-autorização pendente é aprovada" }
        status = CardAuthorizationStatus.AUTHORIZED
        this.validUntil = validUntil
        terminalId = report.terminalId
        acquirer = report.acquirer
        nsu = report.nsu
        authorizationCode = report.authorizationCode
        brand = report.brand
        last4 = report.last4
        updatedAt = now
    }

    /**
     * A order aprovada achada pela consulta ao provedor numa `PENDING` Smart POS (E23 do M7): `AUTHORIZED` até
     * [validUntil], com o apelido do terminal, o id do pagamento e, se vierem no formato do M3, a autorização, a
     * bandeira e os 4 últimos. Sem NSU (o Smart POS não o tem) nem adquirente.
     */
    @Suppress("LongParameterList") // os dados da aprovação, um por coluna
    fun authorizeByProvider(
        terminalAlias: String,
        providerPaymentId: String,
        authorizationCode: String?,
        brand: String?,
        last4: String?,
        validUntil: Instant,
        now: Instant,
    ) {
        check(status == CardAuthorizationStatus.PENDING) { "Só a pré-autorização pendente é aprovada" }
        check(mode == CardMode.SMART_POS) { "Só a pré-autorização Smart POS é aprovada pela consulta" }
        status = CardAuthorizationStatus.AUTHORIZED
        this.validUntil = validUntil
        terminalId = terminalAlias
        this.providerPaymentId = providerPaymentId
        this.authorizationCode = authorizationCode
        this.brand = brand
        this.last4 = last4
        updatedAt = now
    }

    /** O reporte recusado numa `PENDING`. */
    fun decline(now: Instant) {
        check(status == CardAuthorizationStatus.PENDING) { "Só a pré-autorização pendente é recusada" }
        status = CardAuthorizationStatus.DECLINED
        updatedAt = now
    }

    /** A janela do reporte vencida sem reporte. */
    fun expire(now: Instant) {
        check(status == CardAuthorizationStatus.PENDING) { "Só a pré-autorização pendente vence" }
        status = CardAuthorizationStatus.EXPIRED
        updatedAt = now
    }

    /**
     * A captura aprovada de [captured] numa `AUTHORIZED`: `CAPTURED`, com a sobra (o pré-autorizado menos o capturado,
     * sem arredondar) liberada. O capturado vai de 0,01 ao pré-autorizado.
     */
    fun capture(
        captured: Money,
        now: Instant,
    ) {
        check(status == CardAuthorizationStatus.AUTHORIZED) { "Só a pré-autorização autorizada é capturada" }
        require(captured.isPositive() && captured <= amount) { "O capturado vai de 0,01 ao pré-autorizado" }
        status = CardAuthorizationStatus.CAPTURED
        capturedAmount = captured
        releasedAmount = amount - captured
        updatedAt = now
    }

    /** A liberação aprovada numa `AUTHORIZED`, também a vencida pela validade: `RELEASED`, com tudo liberado. */
    fun release(now: Instant) {
        check(status == CardAuthorizationStatus.AUTHORIZED) { "Só a pré-autorização autorizada é liberada" }
        status = CardAuthorizationStatus.RELEASED
        releasedAmount = amount
        updatedAt = now
    }

    /** A vista em [now]; [captureIntentId] é a última intenção de captura, se há. */
    fun view(
        now: Instant,
        captureIntentId: PaymentIntentId?,
    ) = CardAuthorizationView(
        id,
        purpose,
        target,
        amount,
        mode,
        statusAt(now),
        reportExpiresAt,
        validUntil,
        terminalId,
        acquirer,
        nsu,
        authorizationCode,
        brand,
        last4,
        capturedAmount,
        releasedAmount,
        captureIntentId,
    )

    /**
     * O retrato da trilha: o destino, o valor, a situação, as datas, o terminal, o adquirente e os valores. **Sem NSU,
     * autorização, bandeira nem 4 últimos**: só se o NSU e a autorização existem.
     */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "purpose" to purpose.value,
            "targetType" to target.type,
            "targetId" to target.id.toString(),
            "amount" to amount.amount.toPlainString(),
            "mode" to mode.name,
            "status" to status.name,
            "reportExpiresAt" to reportExpiresAt.toString(),
            "validUntil" to validUntil?.toString(),
            "terminalId" to terminalId,
            "acquirer" to acquirer,
            "hasNsu" to (nsu != null),
            "hasAuthorizationCode" to (authorizationCode != null),
            "hasProviderPayment" to (providerPaymentId != null),
            "capturedAmount" to capturedAmount.amount.toPlainString(),
            "releasedAmount" to releasedAmount.amount.toPlainString(),
        )

    /** Grava o que a camada de persistência acabou de gravar: a versão nova da linha. */
    fun versioned(version: Long) {
        this.version = version
    }

    override fun toString(): String = "CardAuthorization(id=$id, status=$status)"

    companion object {
        /**
         * Uma pré-autorização `PENDING` nova no [mode] (TEF ou Smart POS), com a janela do reporte (no Smart POS, a do
         * pedido da order) até [reportExpiresAt].
         */
        @Suppress("LongParameterList") // o pedido e o instante
        fun start(
            purpose: PaymentPurpose,
            target: PaymentTarget,
            amount: Money,
            createdBy: UserId?,
            now: Instant,
            reportExpiresAt: Instant,
            mode: CardMode = CardMode.TEF,
        ) = CardAuthorization(
            CardAuthorizationId.new(),
            purpose,
            target,
            amount,
            mode,
            CardAuthorizationStatus.PENDING,
            reportExpiresAt,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            Money.ZERO,
            Money.ZERO,
            now,
            createdBy,
            now,
            0,
        )
    }
}

/**
 * De onde veio o reporte: o cliente TEF ([CLIENT_REPORT]) ou a consulta ao provedor da pré-autorização Smart POS
 * ([PROVIDER], a aprovação achada depois do vencimento, E23 do M7).
 */
enum class CardAuthorizationReportSource {
    CLIENT_REPORT,
    PROVIDER,
}

/** O tipo do reporte da pré-autorização: o da pré-autorização em si e o da liberação. */
enum class CardAuthorizationReportKind {
    PRE_AUTHORIZATION,
    RELEASE,
}

/**
 * Um reporte do terminal sobre uma pré-autorização como está gravado (`payments.card_authorization_report`,
 * *append-only*: a correção é linha nova, RN-03). Nunca o número do cartão nem o CVV (RNF-10); o `toString` e o retrato
 * da trilha não mostram o NSU nem a autorização.
 */
@Suppress("LongParameterList") // as colunas do reporte
data class CardAuthorizationReport(
    val id: UUID,
    val authorizationId: CardAuthorizationId,
    val kind: CardAuthorizationReportKind,
    val terminalId: String,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val amount: Money,
    val result: CardResult,
    val outcome: CardReportOutcome,
    val declineCode: String?,
    val reportedBy: UserId?,
    val reportedAt: Instant,
    val source: CardAuthorizationReportSource = CardAuthorizationReportSource.CLIENT_REPORT,
) {
    /** Se o [report] repete este reporte: os mesmos dados, nenhum a mais nem a menos (a idempotência). */
    fun repeatedBy(report: CardReport): Boolean =
        terminalId == report.terminalId &&
            acquirer == report.acquirer &&
            nsu == report.nsu &&
            authorizationCode == report.authorizationCode &&
            brand == report.brand &&
            last4 == report.last4 &&
            amount == report.amount &&
            (result == CardResult.APPROVED) == report.approved &&
            declineCode == report.declineCode

    /** O retrato da trilha, sem NSU, autorização, bandeira nem 4 últimos. */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "authorizationId" to authorizationId.value.toString(),
            "kind" to kind.name,
            "terminalId" to terminalId,
            "acquirer" to acquirer,
            "amount" to amount.amount.toPlainString(),
            "result" to result.name,
            "outcome" to outcome.name,
            "declineCode" to declineCode,
            "source" to source.name,
            "hasNsu" to (nsu != null),
            "hasAuthorizationCode" to (authorizationCode != null),
        )

    override fun toString(): String =
        "CardAuthorizationReport(id=$id, authorizationId=$authorizationId, outcome=$outcome)"

    companion object {
        /** O reporte do [report] para a pré-autorização [authorizationId], com o [outcome] que ele teve. */
        fun of(
            authorizationId: CardAuthorizationId,
            kind: CardAuthorizationReportKind,
            report: CardReport,
            outcome: CardReportOutcome,
            reportedBy: UserId?,
            reportedAt: Instant,
        ) = CardAuthorizationReport(
            UuidV7.generate(),
            authorizationId,
            kind,
            report.terminalId,
            report.acquirer,
            report.nsu,
            report.authorizationCode,
            report.brand,
            report.last4,
            report.amount,
            if (report.approved) CardResult.APPROVED else CardResult.DECLINED,
            outcome,
            report.declineCode,
            reportedBy,
            reportedAt,
        )

        /**
         * A divergência da aprovação que a consulta ao provedor achou com a pré-autorização Smart POS já final (D9 da
         * E23 do M7): `DISCREPANCY`, sem NSU nem quem reportou, com o apelido do terminal, o valor e o que a resposta
         * trouxe da aprovação.
         */
        @Suppress("LongParameterList") // os dados da aprovação, um por coluna
        fun ofProvider(
            authorizationId: CardAuthorizationId,
            terminalAlias: String,
            amount: Money,
            authorizationCode: String?,
            brand: String?,
            last4: String?,
            reportedAt: Instant,
        ) = CardAuthorizationReport(
            UuidV7.generate(),
            authorizationId,
            CardAuthorizationReportKind.PRE_AUTHORIZATION,
            terminalAlias,
            null,
            null,
            authorizationCode,
            brand,
            last4,
            amount,
            CardResult.APPROVED,
            CardReportOutcome.DISCREPANCY,
            null,
            null,
            reportedAt,
            CardAuthorizationReportSource.PROVIDER,
        )
    }
}
