package com.zeny.hotel.billing.domain

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.DepositReleaseAction
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.sum

/**
 * O pedido de recebimento da captura mais recente de uma caução integrada: a situação do pedido e a da cobrança (a da
 * intenção de captura).
 */
data class DepositCaptureReceipt(
    val id: ReceiptRequestId,
    val status: ReceiptRequestStatus,
    val chargeStatus: ReceiptChargeStatus,
)

/**
 * Uma caução integrada da conta como o acerto a vê (M7 E27, D2): o pedido, o modo, a situação lida do `payments` (já
 * com a validade aplicada), o pré-autorizado e o já capturado; [holdsValue] diz se ela ainda segura valor no cartão
 * (a regra do encerramento: `AUTHORIZED`, e no Smart POS a vencida sem liberação pedida). [captureReceipt] é o pedido
 * de recebimento da captura mais recente (nulo sem captura) e [releasePending], a liberação Smart POS pedida e ainda
 * não concluída.
 */
data class SettlementDeposit(
    val id: CardAuthorizationRequestId,
    val mode: CardMode,
    val status: CardAuthorizationRequestStatus,
    val amount: Money,
    val capturedAmount: Money,
    val holdsValue: Boolean,
    val captureReceipt: DepositCaptureReceipt? = null,
    val releasePending: Boolean = false,
)

/** Uma captura a pedir: [amount] da caução [depositId]. */
data class PlannedCapture(
    val depositId: CardAuthorizationRequestId,
    val mode: CardMode,
    val amount: Money,
)

/** Uma liberação: pelo servidor no Smart POS, ou só listada para o terminal no TEF. */
data class PlannedRelease(
    val depositId: CardAuthorizationRequestId,
    val mode: CardMode,
    val action: DepositReleaseAction,
)

/**
 * O plano do acerto de uma conta: as capturas, as liberações e o que sobra ([remaining]: o saldo menos o capturado;
 * positivo, o devido que as cauções não cobrem; negativo, o crédito da conta).
 */
data class DepositSettlementPlan(
    val captures: List<PlannedCapture>,
    val releases: List<PlannedRelease>,
    val remaining: Money,
)

/**
 * O que segura o acerto de uma conta (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS`): os pedidos de caução, de recebimento e de
 * reembolso ainda em andamento. Vazio, o acerto segue.
 */
data class DepositSettlementHolds(
    val cardAuthorizationRequestIds: List<CardAuthorizationRequestId>,
    val receiptRequestIds: List<ReceiptRequestId>,
    val refundRequestIds: List<RefundRequestId> = emptyList(),
) {
    fun isEmpty(): Boolean =
        cardAuthorizationRequestIds.isEmpty() && receiptRequestIds.isEmpty() && refundRequestIds.isEmpty()

    /** Os de [other] somados a estes (o Pix e o reembolso entram por aqui, na Task 3). */
    operator fun plus(other: DepositSettlementHolds) =
        DepositSettlementHolds(
            cardAuthorizationRequestIds + other.cardAuthorizationRequestIds,
            receiptRequestIds + other.receiptRequestIds,
            refundRequestIds + other.refundRequestIds,
        )
}

/**
 * O cálculo do acerto da caução por cartão antes do check-out (M7 E27, D2 e D3), puro: só soma, subtrai e compara
 * valores já arredondados (nunca arredonda).
 */
object FolioDepositSettlementRules {
    /**
     * Com o saldo [balance] da conta (travada por quem chama), as cauções [deposits] por id crescente: cada
     * `AUTHORIZED` com valor ainda pré-autorizado (o pré-autorizado menos o capturado) captura o menor entre o devido
     * restante e esse valor (a sobra da captura parcial o próprio `payments` libera); coberto o devido (ou com saldo
     * zero ou credor), cada caução que ainda segura valor é liberada: [DepositReleaseAction.SERVER_RELEASE] no Smart
     * POS, [DepositReleaseAction.TERMINAL_RELEASE] no TEF (o terminal libera e o cliente reporta). A caução vencida do
     * TEF não segura nada e fica de fora.
     */
    fun plan(
        balance: Money,
        deposits: List<SettlementDeposit>,
    ): DepositSettlementPlan {
        var due = if (balance.isPositive()) balance else Money.ZERO
        val captures = mutableListOf<PlannedCapture>()
        val releases = mutableListOf<PlannedRelease>()
        for (deposit in deposits.sortedBy { it.id.value.toString() }) {
            val available = deposit.amount - deposit.capturedAmount
            if (deposit.status == CardAuthorizationRequestStatus.AUTHORIZED && due.isPositive() &&
                available.isPositive()
            ) {
                val amount = minOf(due, available)
                captures += PlannedCapture(deposit.id, deposit.mode, amount)
                due -= amount
            } else if (deposit.holdsValue) {
                releases += PlannedRelease(deposit.id, deposit.mode, releaseActionOf(deposit.mode))
            }
        }
        return DepositSettlementPlan(captures, releases, balance - captures.map { it.amount }.sum())
    }

    /**
     * O que segura o acerto entre as cauções [deposits] (D2): a caução `PENDING`; a captura cujo pedido de recebimento
     * ainda espera a cobrança (`AWAITING_PAYMENT` com a cobrança `PENDING`: a recusada, vencida ou falha não segura,
     * M2) ou está "a alocar" (`UNALLOCATED`); e a liberação Smart POS pedida e não concluída.
     */
    fun inProgress(deposits: List<SettlementDeposit>): DepositSettlementHolds {
        val sorted = deposits.sortedBy { it.id.value.toString() }
        return DepositSettlementHolds(
            sorted
                .filter { it.status == CardAuthorizationRequestStatus.PENDING || it.releasePending }
                .map { it.id },
            sorted.mapNotNull { deposit -> deposit.captureReceipt?.takeIf { it.inProgress() }?.id },
        )
    }

    private fun DepositCaptureReceipt.inProgress(): Boolean =
        status == ReceiptRequestStatus.UNALLOCATED ||
            (status == ReceiptRequestStatus.AWAITING_PAYMENT && chargeStatus == ReceiptChargeStatus.PENDING)

    private fun releaseActionOf(mode: CardMode): DepositReleaseAction =
        when (mode) {
            CardMode.SMART_POS -> DepositReleaseAction.SERVER_RELEASE
            CardMode.TEF -> DepositReleaseAction.TERMINAL_RELEASE
        }
}
