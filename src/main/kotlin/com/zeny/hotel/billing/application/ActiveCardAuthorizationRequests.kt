package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.IntegratedDepositExpiry
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.PaymentsApi
import org.springframework.stereotype.Component
import java.time.Instant
import com.zeny.hotel.billing.CardMode as BillingCardMode

/**
 * Os pedidos de caução integrada de uma conta que ainda seguram valor no cartão (E04 do M7, D7b), para o encerramento:
 * **toda** pré-autorização `PENDING` (o `payments` ainda a aprova depois da janela do reporte: o reporte TEF antes do
 * job, a consulta do Smart POS sem conferir a janela), a `AUTHORIZED` e, só no Smart POS, a vencida pela validade (lida
 * `EXPIRED`, com `validUntil`) sem liberação pedida: a order ainda reserva o valor até ser liberada (E26 D6). No TEF, a
 * vencida não bloqueia (regra do M3: o emissor já liberou). Liberada, capturada ou recusada, não segura nada.
 */
@Component
class ActiveCardAuthorizationRequests(
    private val requests: CardAuthorizationRequestStore,
    private val payments: PaymentsApi,
) {
    fun of(folioId: FolioId): List<CardAuthorizationRequestId> =
        requests
            .allOf(folioId)
            .filter {
                val id = CardAuthorizationId(it.cardAuthorizationId)
                val read =
                    checkNotNull(payments.cardAuthorization(id)) { "Pré-autorização ${it.cardAuthorizationId} ausente" }
                read.status == CardAuthorizationStatus.PENDING || holdsValue(read)
            }.map { it.id }

    /**
     * As cauções integradas perto do vencimento para o fechamento do dia (M7 E28, D3 b e c): da leitura do `payments`
     * (as gravadas `AUTHORIZED` de validade antes de [to]), as de pedido de caução, sem liberação pedida no terminal,
     * que são `AUTHORIZED` com a validade de [from] (inclusive) a [to] (exclusive) ou Smart POS vencidas que ainda
     * seguram valor ([holdsValue]).
     * Em ordem de validade e id, até [MAX_EXPIRING].
     */
    fun expiring(
        from: Instant,
        to: Instant,
    ): List<IntegratedDepositExpiry> {
        val reads = payments.cardAuthorizationsValidUntilBefore(to, MAX_EXPIRING)
        val requestOf = requests.ofAuthorizations(reads.map { it.id.value }).associateBy { it.cardAuthorizationId }
        return reads
            .mapNotNull { read -> requestOf[read.id.value]?.let { read to it } }
            .filter { (read, _) -> expires(read, from) }
            .map { (read, request) ->
                IntegratedDepositExpiry(
                    request.id,
                    request.folioId,
                    BillingCardMode.valueOf(read.mode.name),
                    CardAuthorizationRequestStatus.valueOf(read.status.name),
                    checkNotNull(read.validUntil) { "Pré-autorização ${read.id} autorizada sem validade" },
                )
            }.sortedWith(compareBy({ it.validUntil }, { it.id.value.toString() }))
    }

    /** A `AUTHORIZED` de validade a partir de [from] sem liberação pedida, ou a vencida que ainda segura valor. */
    private fun expires(
        read: CardAuthorizationView,
        from: Instant,
    ): Boolean =
        when (read.status) {
            CardAuthorizationStatus.AUTHORIZED -> {
                checkNotNull(read.validUntil) >= from &&
                    payments.cardAuthorizationTerminal(read.id)?.releaseStatus == null
            }

            else -> {
                holdsValue(read)
            }
        }

    /**
     * Se a pré-autorização [read] ainda segura valor no cartão, fora a `PENDING` (também lida pelo acerto da caução, M7
     * E27): a `AUTHORIZED` e, só no Smart POS, a vencida sem liberação pedida.
     */
    fun holdsValue(read: CardAuthorizationView): Boolean =
        when (read.status) {
            CardAuthorizationStatus.AUTHORIZED -> true
            CardAuthorizationStatus.EXPIRED -> read.holdsTerminalOrder(read.id)
            else -> false
        }

    /** A vencida do Smart POS (com `validUntil`) sem liberação pedida ainda reserva o valor na order. */
    private fun CardAuthorizationView.holdsTerminalOrder(id: CardAuthorizationId): Boolean =
        mode == CardMode.SMART_POS &&
            validUntil != null &&
            payments.cardAuthorizationTerminal(id)?.releaseStatus == null

    private companion object {
        const val MAX_EXPIRING = 1000
    }
}
