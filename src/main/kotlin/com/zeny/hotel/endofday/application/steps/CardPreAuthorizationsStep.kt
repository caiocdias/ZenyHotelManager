package com.zeny.hotel.endofday.application.steps

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardPreAuthorizationStatus
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.endofday.application.CardPreAuthorizationsProperties
import com.zeny.hotel.endofday.application.EndOfDayStepContext
import com.zeny.hotel.endofday.application.EndOfDayStepHandler
import com.zeny.hotel.endofday.application.EndOfDayStepOutcome
import com.zeny.hotel.endofday.domain.EndOfDaySchedule
import com.zeny.hotel.hotel.HotelApi
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/**
 * A sexta etapa do fechamento (RF-FEC-01, M7 E28): **aponta** as cauções de cartão que vencem antes do próximo
 * fechamento. O servidor não renova nenhuma (a manual e a TEF são reportadas pelo cliente ou pelo operador; a Smart POS
 * pede uma order nova com o cartão no terminal): a etapa levanta uma pendência por caução que precisa de ação e o motor
 * avisa as pendências dela agrupadas por tipo (`notifications.end-of-day-pending`, RF-NOT-01).
 *
 * A janela vai de agora (inclusive) ao vencimento do próximo fechamento (o da data seguinte, no horário e no fuso do
 * hotel, [EndOfDaySchedule.dueAt]; já passado, agora) mais o `warning-horizon` (`to` exclusive): a execução de uma data
 * cobre até onde a da seguinte começa a cobrir, sem buraco entre elas. Se uma leitura chega ao corte de [READ_LIMIT],
 * uma pendência [KIND_TRUNCATED] (sem referência) avisa que pode haver caução fora da lista.
 *
 * Três tipos de pendência, todos com a conta, o modo, a situação e a validade na mensagem, e **nunca** NSU,
 * autorização, bandeira, 4 últimos dígitos nem terminal (RN-13, RNF-10):
 * - [KIND_MANUAL]: a caução manual (M3) que vence na janela e ainda não venceu (a vencida o emissor já liberou); a
 *   referência é o id da caução;
 * - [KIND_INTEGRATED]: a caução integrada aprovada que vence na janela e sem liberação pedida; a referência é o id do
 *   pedido de caução;
 * - [KIND_EXPIRED_HOLDING]: a Smart POS vencida que ainda segura valor, sem liberação pedida (a order reserva o valor
 *   até ser cancelada); a referência é o id do pedido.
 *
 * Só lê o domínio e não chama provedor. Idempotente pela data: uma falha da leitura falha a etapa, e a pendência da
 * tentativa falha é desfeita com a transação dela. `DONE` com ao menos uma pendência, senão
 * [EndOfDayStepOutcome.NOT_APPLICABLE].
 */
@Component
class CardPreAuthorizationsStep(
    private val billing: BillingApi,
    private val hotel: HotelApi,
    private val clock: Clock,
    private val properties: CardPreAuthorizationsProperties,
) : EndOfDayStepHandler {
    override val name: String = NAME
    override val position: Int = POSITION

    override fun execute(context: EndOfDayStepContext): EndOfDayStepOutcome {
        val from = clock.instant()
        val to = windowEnd(context.businessDate, from)
        var raised = 0
        val manual = billing.cardPreAuthorizationsExpiring(from, to)
        manual
            .filter { it.status != CardPreAuthorizationStatus.EXPIRED }
            .forEach {
                val text = message(KIND_MANUAL, it.folioId, "MANUAL", it.status, it.expiresAt)
                context.issues.raise(KIND_MANUAL, it.id.toString(), text)
                raised++
            }
        val integrated = billing.cardAuthorizationRequestsExpiring(from, to)
        integrated.forEach {
            val kind =
                if (it.status == CardAuthorizationRequestStatus.EXPIRED) KIND_EXPIRED_HOLDING else KIND_INTEGRATED
            val text = message(kind, it.folioId, it.mode.name, it.status, it.validUntil)
            context.issues.raise(kind, it.id.toString(), text)
            raised++
        }
        if (manual.size >= READ_LIMIT || integrated.size >= READ_LIMIT) {
            context.issues.raise(KIND_TRUNCATED, null, "$KIND_TRUNCATED: leitura cortada no limite de $READ_LIMIT")
            raised++
        }
        return if (raised == 0) EndOfDayStepOutcome.NOT_APPLICABLE else EndOfDayStepOutcome.DONE
    }

    /**
     * O fim (exclusive) da janela (D2): o vencimento do próximo fechamento, o da data seguinte a [businessDate]
     * ([EndOfDaySchedule.dueAt]; um fechamento atrasado, já depois dele, usa [now]), mais o horizonte do aviso.
     */
    private fun windowEnd(
        businessDate: LocalDate,
        now: Instant,
    ): Instant {
        val nextDue =
            EndOfDaySchedule.dueAt(businessDate.plusDays(1), hotel.operationalSettings().endOfDayTime, hotel.timezone())
        return maxOf(nextDue, now).plus(properties.warningHorizon)
    }

    /** `"<kind>: conta <id>, <modo>, <situação>, validade <instante ISO-8601 UTC>"`: só ids, códigos e instantes. */
    private fun message(
        kind: String,
        folio: FolioId,
        mode: String,
        status: Enum<*>,
        validUntil: Instant,
    ): String = "$kind: conta $folio, $mode, $status, validade $validUntil"

    companion object {
        /** O nome publicado da etapa: nunca muda. */
        const val NAME = "card-pre-authorizations"

        /** A posição: depois da expiração das provisórias. */
        const val POSITION = 600

        /** A caução manual a vencer na janela. */
        const val KIND_MANUAL = "CARD_PRE_AUTHORIZATION_EXPIRING"

        /** A caução integrada aprovada a vencer na janela, sem liberação pedida. */
        const val KIND_INTEGRATED = "CARD_AUTHORIZATION_EXPIRING"

        /** A leitura chegou ao corte: pode haver caução a apontar que não veio (referência nula). */
        const val KIND_TRUNCATED = "CARD_AUTHORIZATIONS_TRUNCATED"

        /** O corte das duas leituras do `billing` (`MAX_EXPIRING`). */
        const val READ_LIMIT = 1000

        /** A caução Smart POS vencida que ainda segura valor, sem liberação pedida. */
        const val KIND_EXPIRED_HOLDING = "CARD_AUTHORIZATION_EXPIRED_HOLDING"
    }
}
