package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import com.zeny.hotel.payments.domain.PaymentRefund

/** Ações e entidades da trilha do `payments`. */
object PaymentsAudit {
    /** Uma execução da conciliação (E05 do M7; ator: quem a pediu ou o sistema): provedor, período e contagens. */
    const val RECONCILIATION_RUN = "payments.reconciliation"
    const val RUN_RECONCILIATION = "payments.reconciliation.run"

    /** A resolução (ciência com motivo) de uma divergência da conciliação (E05 do M7; ator: quem a resolveu). */
    const val RECONCILIATION_RESOLUTION = "payments.reconciliation-resolution"
    const val RESOLVE_RECONCILIATION = "payments.reconciliation.resolve"

    /**
     * A resolução (ciência com motivo) de uma divergência gravada (`confirmation_discrepancy` ou reporte com
     * `DISCREPANCY`), ligada ao item da conciliação (E31 do M7; ator: quem a resolveu).
     */
    const val RECORDED_DISCREPANCY_RESOLUTION = "payments.recorded-discrepancy-resolution"
    const val RESOLVE_RECORDED_DISCREPANCY = "payments.recorded-discrepancy.resolve"

    /**
     * A resolução (confirmação ou encerramento) de uma intenção de venda segura (E29 do M7; ator: quem a resolveu, com
     * a aprovação se foi por token). As ações são as da aprovação de superior.
     */
    const val HELD_INTENT_RESOLUTION = "payments.held-intent-resolution"
    const val CONFIRM_HELD_INTENT = "payments.held-intent.confirm"
    const val CLOSE_HELD_INTENT = "payments.held-intent.close"

    /**
     * A resolução de uma intenção segura já final, com o caminho do dinheiro (E40 do M7; ator: quem a resolveu, com a
     * aprovação se foi por token). A ação é a da aprovação de superior.
     */
    const val HELD_INTENT_SETTLEMENT = "payments.held-intent-settlement"
    const val SETTLE_HELD_INTENT = "payments.held-intent.settle"

    /**
     * A resolução (confirmação ou encerramento) de uma pré-autorização Smart POS segura (E30 do M7; ator: quem a
     * resolveu, com a aprovação se foi por token). As ações são as da aprovação de superior.
     */
    const val HELD_CARD_AUTHORIZATION_RESOLUTION = "payments.held-card-authorization-resolution"
    const val CONFIRM_HELD_CARD_AUTHORIZATION = "payments.held-card-authorization.confirm"
    const val CLOSE_HELD_CARD_AUTHORIZATION = "payments.held-card-authorization.close"

    const val PAYMENT_INTENT = "payments.payment-intent"
    const val START_INTENT = "payments.payment-intent.start"

    /** A confirmação posterior de uma intenção pelo provedor (ator: o sistema; D2 da E01 do M7). */
    const val CONFIRM_INTENT = "payments.payment-intent.confirm"

    /** A intenção pendente que venceu sem pagamento (ator: o sistema; D4 da E02 do M7). */
    const val EXPIRE_INTENT = "payments.payment-intent.expire"

    /** O início de uma cobrança Pix: a intenção pendente e o pedido da cobrança (D1 da E02 do M7). */
    const val START_PIX_CHARGE = "payments.pix-charge.start"

    /** O início de uma intenção de cartão no terminal TEF (D3 da E03 do M7). */
    const val START_CARD_INTENT = "payments.card.start"

    /** O resultado de uma venda de cartão reportado pelo terminal TEF; a entidade é a transação (D3 da E03 do M7). */
    const val CARD_REPORT = "payments.card.report"
    const val CARD_TRANSACTION = "payments.card-transaction"

    /** A pré-autorização de cartão TEF e as ações dela (E19 do M7; ator: quem a iniciou, o terminal ou o sistema). */
    const val CARD_AUTHORIZATION = "payments.card-authorization"
    const val START_CARD_AUTHORIZATION = "payments.card-authorization.start"
    const val CARD_AUTHORIZATION_REPORT = "payments.card-authorization.report"
    const val EXPIRE_CARD_AUTHORIZATION = "payments.card-authorization.expire"

    /** A pré-autorização Smart POS aprovada ou recusada pela consulta ao provedor (E23 do M7; ator: o sistema). */
    const val AUTHORIZE_CARD_AUTHORIZATION = "payments.card-authorization.authorize"
    const val DECLINE_CARD_AUTHORIZATION = "payments.card-authorization.decline"

    /** O início da captura (a intenção de captura) e a liberação reportada pelo terminal (E19 do M7). */
    const val START_CARD_CAPTURE = "payments.card-authorization.capture"
    const val RELEASE_CARD_AUTHORIZATION = "payments.card-authorization.release"

    /** O reporte do terminal gravado para uma pré-autorização (a entidade da trilha do reporte). */
    const val CARD_AUTHORIZATION_REPORT_ENTRY = "payments.card-authorization-report"

    /** Uma observação do provedor que não casou com a intenção, gravada na confirmação. */
    const val CONFIRMATION_DISCREPANCY = "payments.confirmation-discrepancy"

    /** Uma devolução e as ações dela (ator: o sistema; D3 da E01 do M7). */
    const val REFUND = "payments.refund"
    const val REQUEST_REFUND = "payments.refund.request"
    const val CONFIRM_REFUND = "payments.refund.confirm"
    const val FAIL_REFUND = "payments.refund.fail"

    /** A devolução recusada porque o pedido dela ao provedor nunca saiu, com prova (ator: o sistema; D4 da E16). */
    const val FAIL_UNSENT_REFUND = "payments.refund.fail-unsent"

    /** O pedido de devolução pela `PaymentsApi`: a devolução, a cadência e o pedido ao provedor (D1 da E16 do M7). */
    const val ORDER_REFUND = "payments.refund.order"

    /** A observação do provedor aplicada a uma devolução (ator: o sistema; D3 da E16 do M7). */
    const val APPLY_REFUND = "payments.refund.apply"

    /**
     * O resultado do estorno TEF reportado pelo terminal (E25 do M7; ator: quem reportou); a entidade é o reporte
     * gravado, com quem reportou no retrato.
     */
    const val REPORT_TEF_REFUND = "payments.refund.card-report"
    const val TEF_REFUND_REPORT = "payments.tef-refund-report"

    /** O estorno TEF vencido sem reporte pelo job `payments-tef-expiry` (E25 do M7; ator: o sistema). */
    const val EXPIRE_TEF_REFUND = "payments.refund.expire"

    /** A configuração de um provedor integrado; o id da entidade na trilha é o código do provedor. */
    const val PROVIDER_SETTINGS = "payments.provider-settings"
    const val UPDATE_PROVIDER_SETTINGS = "payments.provider-settings.update"
    const val CLEAR_PROVIDER_CREDENTIALS = "payments.provider-settings.clear-credentials"

    /** A geração de um segredo novo do webhook do provedor (D5 da E02 do M7); a trilha nunca leva o segredo. */
    const val GENERATE_WEBHOOK_SECRET = "payments.provider-settings.webhook-secret"

    /** Um pedido de escrita ao provedor e as ações dele (D6 e D7 da E14 do M7). */
    const val PROVIDER_REQUEST = "payments.request"

    /** O pedido enfileirado na transação de quem cria a intenção ou a devolução (ator: quem a criou, ou o sistema). */
    const val ENQUEUE_REQUEST = "payments.request.enqueue"
    const val RETRY_REQUEST = "payments.request.retry"
    const val DISMISS_REQUEST = "payments.request.dismiss"

    /** O resultado de um envio gravado pelo `PaymentRequestRecorder` (ator: o sistema). */
    const val SEND_REQUEST = "payments.request.send"

    /** Um token de cartão para garantia e as ações dele (D2 da E20 do M7); nunca o token nem o titular na trilha. */
    const val CARD_TOKEN = "payments.card-token"
    const val REGISTER_CARD_TOKEN = "payments.card-token.register"
    const val REMOVE_CARD_TOKEN = "payments.card-token.remove"

    /** O expurgo do token que passou do teto da retenção ou do prazo pelo fim do dono (ator: o sistema; D3 da E20). */
    const val PURGE_CARD_TOKEN = "payments.card-token.purge"

    /** O prazo de expurgo pelo fim do dono, gravado e limpo (a retenção pela finalidade; D3 da E20 do M7). */
    const val SCHEDULE_CARD_TOKEN_PURGE = "payments.card-token.schedule-purge"
    const val CANCEL_CARD_TOKEN_PURGE = "payments.card-token.cancel-purge"
}

/**
 * O retrato de um token de cartão para a trilha (D2 da E20 do M7): o dono, o provedor, o ambiente, a bandeira, os 4
 * últimos, a validade, a situação, o prazo de expurgo e o fim. **Nunca** o token do provedor nem o titular.
 */
internal fun CardToken.auditState(): Map<String, Any?> =
    mapOf(
        "ownerType" to owner.type.name,
        "ownerId" to owner.id.toString(),
        "provider" to provider.value,
        "environment" to environment.name,
        "brand" to brand,
        "last4" to last4,
        "expiryMonth" to expiryMonth,
        "expiryYear" to expiryYear,
        "status" to status.name,
        "purgeAfter" to purgeAfter?.toString(),
        "endedAt" to endedAt?.toString(),
    )

/**
 * O retrato da configuração de um provedor para a trilha (D7 da E01 do M7): sem `clientId` nem segredo, só se existem;
 * do webhook (D5 da E02 do M7), só se há segredo e a geração dele, nunca o segredo, o hash nem o id da credencial. A
 * [version] sobe a cada mudança gravada, inclusive a troca só do segredo ou só do `clientId`, que de outro modo não
 * apareceriam.
 */
internal data class PaymentProviderSettingsAuditState(
    val environment: String,
    val clientIdSet: Boolean,
    val secretSet: Boolean,
    val enabled: Boolean,
    val webhookSecretSet: Boolean,
    val webhookSecretGeneration: Long,
    val version: Long?,
)

internal fun PaymentProviderSettings.auditState() =
    PaymentProviderSettingsAuditState(
        environment = environment.name,
        clientIdSet = clientId != null,
        secretSet = clientSecret != null,
        enabled = enabled,
        webhookSecretSet = webhookSecretSet,
        webhookSecretGeneration = webhookSecretGeneration,
        version = version,
    )

/**
 * O retrato de uma devolução para a trilha: a intenção, o valor, a situação e o código estável da falha. Sem a
 * referência enviada ao provedor.
 */
internal fun PaymentRefund.auditState(): Map<String, Any?> =
    mapOf(
        "intentId" to intentId.value.toString(),
        "amount" to amount.amount.toPlainString(),
        "status" to status.name,
        "failureCode" to failureCode,
    )

/**
 * O retrato de uma divergência para a trilha: a intenção, o motivo, o valor observado, a devolução e a transação de
 * cartão, se for de uma. Sem o `endToEndId`.
 */
internal fun ConfirmationDiscrepancy.auditState(): Map<String, Any?> =
    mapOf(
        "intentId" to intentId.value.toString(),
        "kind" to kind.name,
        "observedAmount" to observedAmount.amount.toPlainString(),
        "refundId" to refundId?.toString(),
    ) + cardTransactionId?.let { mapOf("cardTransactionId" to it.toString()) }.orEmpty()

/**
 * O retrato de um pedido ao provedor para a trilha: a operação, o provedor, a situação, as tentativas, a marca de
 * escrita em curso e o código estável da última falha. Sem a referência idempotente, o id remoto, a tomada e o
 * ambiente.
 */
internal fun PaymentProviderRequest.auditState(): Map<String, Any?> =
    mapOf(
        "operation" to operation.name,
        "provider" to provider.value,
        "status" to status.name,
        "attempts" to attempts,
        "inFlight" to inFlight,
        "lastFailure" to lastFailure,
    )
