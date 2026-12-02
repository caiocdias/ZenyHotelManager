package com.zeny.hotel.frontdesk.web

import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.DepositCapture
import com.zeny.hotel.billing.DepositRefundSuggestion
import com.zeny.hotel.billing.DepositRelease
import com.zeny.hotel.billing.DepositReleaseAction
import com.zeny.hotel.billing.FolioDepositSettlement
import com.zeny.hotel.frontdesk.application.DepositSettlementCommand
import com.zeny.hotel.frontdesk.application.DepositSettlementOutcome
import com.zeny.hotel.shared.DocumentNumber
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

// --- Pedido ---------------------------------------------------------------------------------------------------------

@Schema(
    description =
        "O acerto da caução antes do check-out (corpo opcional): o valor do late check-out que foi cotado ao hóspede " +
            "(`GET /api/v1/reservations/{id}/early-late-quote`, RN-11). Sem ele, nenhum late é lançado.",
)
data class DepositSettlementRequest(
    @field:Schema(
        description =
            "O valor do late check-out cotado (positivo, até duas casas); conferido com o da política vigente. " +
                "Nulo: sem late.",
        nullable = true,
        example = "80.00",
    )
    val lateCheckOutFee: Money? = null,
) {
    fun toCommand(): DepositSettlementCommand {
        if (lateCheckOutFee != null && !lateCheckOutFee.isPositive()) {
            val message = "O valor do late check-out precisa ser positivo."
            throw InvalidInputException(
                ErrorCodes.VALIDATION_FAILED,
                message,
                listOf(FieldViolation("lateCheckOutFee", POSITIVE, message)),
            )
        }
        return DepositSettlementCommand(lateCheckOutFee)
    }

    companion object {
        /** O código da restrição como o da Bean Validation (`@Positive`). */
        private const val POSITIVE = "POSITIVE"

        /** Sem corpo: sem late. */
        val NONE = DepositSettlementRequest()
    }
}

// --- Resposta -------------------------------------------------------------------------------------------------------

private const val GROWS = "A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar."

@Schema(
    description =
        "Uma captura pedida pelo acerto. No TEF, a captura é feita no terminal e reportada em " +
            "`POST /api/v1/folios/{folioId}/receipt-requests/{receiptRequestId}/card-result`; no Smart POS, ela é " +
            "enviada ao terminal depois da transação e confirmada pela consulta ao provedor.",
)
data class DepositSettlementCaptureResponse(
    val cardAuthorizationRequestId: UUID,
    @field:Schema(description = "O pedido de recebimento da captura (`AWAITING_PAYMENT` até a confirmação).")
    val receiptRequestId: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "Como o cartão é passado. $GROWS")
    val mode: CardMode,
    val amount: Money,
) {
    companion object {
        fun of(capture: DepositCapture) =
            DepositSettlementCaptureResponse(
                capture.cardAuthorizationRequestId.value,
                capture.receiptRequestId.value,
                capture.mode,
                capture.amount,
            )
    }
}

@Schema(description = "Uma caução que sobra, liberada pelo acerto (ou, no TEF, a liberar no terminal).")
data class DepositSettlementReleaseResponse(
    val cardAuthorizationRequestId: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "Como o cartão é passado. $GROWS")
    val mode: CardMode,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "`SERVER_RELEASE`: o servidor pediu a liberação (Smart POS; o cancelamento da order sai depois da " +
                "transação e a consulta ao provedor a confirma). `TERMINAL_RELEASE`: libere no terminal TEF e " +
                "reporte em `POST /api/v1/folios/{folioId}/card-authorization-requests/{id}/release-result`. $GROWS",
    )
    val action: DepositReleaseAction,
) {
    companion object {
        fun of(release: DepositRelease) =
            DepositSettlementReleaseResponse(release.cardAuthorizationRequestId.value, release.mode, release.action)
    }
}

@Schema(
    description =
        "Uma devolução sugerida do excedente da conta credora: peça-a em `POST /api/v1/folios/{folioId}/" +
            "refund-requests` com o `paymentId` e o `amount` (o acerto não pede reembolso).",
)
data class DepositSettlementRefundSuggestionResponse(
    @field:Schema(description = "O recebimento Pix integrado da conta a devolver.")
    val paymentId: UUID,
    @field:Schema(description = "O valor a devolver: o menor entre o excesso restante e o reembolsável do recebimento.")
    val amount: Money,
) {
    companion object {
        fun of(suggestion: DepositRefundSuggestion) =
            DepositSettlementRefundSuggestionResponse(suggestion.paymentId.value, suggestion.amount)
    }
}

@Schema(description = "O acerto de uma conta da reserva.")
data class DepositSettlementFolioResponse(
    val folioId: UUID,
    @field:Schema(description = "Número legível da conta, como `C-2026-000123`.")
    val number: DocumentNumber,
    @field:Schema(description = "O saldo da conta lido com ela travada, já com os lançamentos do acerto.")
    val balance: Money,
    val captures: List<DepositSettlementCaptureResponse>,
    val releases: List<DepositSettlementReleaseResponse>,
    @field:Schema(
        description =
            "Na conta credora, as devoluções do excedente pelos recebimentos Pix integrados, do mais antigo ao mais " +
                "novo; vazia nas outras.",
    )
    val refundSuggestions: List<DepositSettlementRefundSuggestionResponse>,
    @field:Schema(
        description =
            "O que as cauções e as sugestões não cobrem: positivo, o devido a receber pelo caminho de hoje; " +
                "negativo, o crédito a reembolsar pelo caminho de hoje; zero, nada.",
    )
    val remaining: Money,
) {
    companion object {
        fun of(folio: FolioDepositSettlement) =
            DepositSettlementFolioResponse(
                folio.folioId.value,
                folio.number,
                folio.balance,
                folio.captures.map(DepositSettlementCaptureResponse::of),
                folio.releases.map(DepositSettlementReleaseResponse::of),
                folio.refundSuggestions.map(DepositSettlementRefundSuggestionResponse::of),
                folio.remaining,
            )
    }
}

@Schema(
    description =
        "O acerto da caução feito: as cobranças da noite da chegada lançadas (ou já lançadas), o late lançado (nulo " +
            "sem late) e o acerto de cada conta da reserva. Nenhum dado do hóspede nem do cartão.",
)
data class DepositSettlementResponse(
    val postedChargeIds: List<UUID>,
    @field:Schema(nullable = true)
    val latePostingId: UUID?,
    val folios: List<DepositSettlementFolioResponse>,
) {
    companion object {
        fun of(outcome: DepositSettlementOutcome) =
            DepositSettlementResponse(
                outcome.postedCharges.map { it.id.value },
                outcome.lateCheckOut?.id?.value,
                outcome.folios.map(DepositSettlementFolioResponse::of),
            )
    }
}
