package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.PageParams
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * O caminho da resolução das intenções seguras já finais (E40 do M7), na ordem da E29: a primeira fase da
 * [HeldIntentSettlements] confere as regras e a aprovação (sem tocar o provedor), a consulta nova ao adquirente do
 * Smart POS roda **fora de transação** pelo [HeldIntentActions.consult] e a escrita relê tudo sob a trava. O Pix não
 * consulta nada.
 */
@Service
class HeldIntentSettlementActions(
    private val settlements: HeldIntentSettlements,
    private val held: HeldIntentActions,
) {
    /** As intenções seguras já finais e sem resolução, por cursor. */
    fun list(page: PageParams): CursorPage<FinalHeldIntentView> = settlements.list(page)

    /** Resolve a intenção segura já final [intentId]; consulta o adquirente no Smart POS. */
    fun settle(
        intentId: PaymentIntentId,
        reason: String,
        approvalToken: String?,
    ): HeldIntentSettlementView {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A consulta ao adquirente não pode rodar dentro de uma transação."
        }
        val consulted = settlements.settlementTarget(intentId, reason, approvalToken)?.let(held::consult)
        return settlements.settle(intentId, reason, approvalToken, consulted)
    }
}
