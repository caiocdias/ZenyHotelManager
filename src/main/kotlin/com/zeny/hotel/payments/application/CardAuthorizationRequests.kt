package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** A operação de um pedido com dono pré-autorização, como a API a mostra (D7 da E26 do M7). A lista pode crescer. */
enum class CardAuthorizationRequestOperationView {
    START_TERMINAL_AUTHORIZATION,
    CANCEL_TERMINAL_AUTHORIZATION,
}

/**
 * Um pedido ao provedor com dono pré-autorização como a API o mostra (D7 da E26 do M7): sem a referência idempotente
 * nem o id remoto (o da order), só a marca de escrita em curso ([inFlight]).
 */
data class CardAuthorizationRequestView(
    val id: UUID,
    val operation: CardAuthorizationRequestOperationView,
    val provider: String,
    val authorizationId: UUID,
    val status: PaymentRequestStatusView,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val inFlight: Boolean,
    val lastFailure: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val sentAt: Instant?,
)

/**
 * Os pedidos de escrita ao provedor com dono pré-autorização (o início e o cancelamento da order, D7 da E26 do M7): a
 * lista, o reenvio e o encerramento à mão de um pedido que falhou, com as mesmas regras e trilha dos pedidos de
 * intenção ([PaymentRequests]). Exige `payments.integration.manage`; o id de um pedido com dono intenção é `404
 * PAYMENT_REQUEST_NOT_FOUND`, como o de dono pré-autorização na API dos pedidos de intenção.
 */
@Service
class CardAuthorizationRequests(
    private val requests: PaymentProviderRequestStore,
    private val authorization: Authorization,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /** Uma página por id crescente (do mais antigo ao mais novo); o cursor é o id do último devolvido. */
    @Transactional(readOnly = true)
    fun list(
        status: PaymentRequestStatusView?,
        page: PageParams,
    ): CursorPage<CardAuthorizationRequestView> {
        authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        val rows =
            requests.pageByAuthorization(status?.let { ProviderRequestStatus.valueOf(it.name) }, after, page.limit + 1)
        return CursorPage
            .fromRows(rows, page.limit) { PageCursor.of(it.id.toString()) }
            .map { it.view() }
    }

    /** Volta um pedido `FAILED` à fila, sem tentativas e com a marca, se houver. */
    @Audited(PaymentsAudit.RETRY_REQUEST)
    @Transactional
    fun retry(id: UUID): CardAuthorizationRequestView = change(id) { retry(now()) }

    /** Encerra à mão um pedido `FAILED`. */
    @Audited(PaymentsAudit.DISMISS_REQUEST)
    @Transactional
    fun dismiss(id: UUID): CardAuthorizationRequestView = change(id) { dismiss(now()) }

    private fun change(
        id: UUID,
        transition: PaymentProviderRequest.() -> Unit,
    ): CardAuthorizationRequestView {
        authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)
        val request =
            requests.findForUpdate(id)?.takeIf { it.cardAuthorizationId != null }
                ?: throw NotFoundException(
                    PaymentsErrorCodes.PAYMENT_REQUEST_NOT_FOUND,
                    "Pedido ao provedor de pagamento não encontrado.",
                )
        audit.track(PaymentsAudit.PROVIDER_REQUEST, id) { request.auditState() }
        request.transition()
        requests.save(request)
        return request.view()
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun PaymentProviderRequest.view() =
        CardAuthorizationRequestView(
            id = id,
            operation = CardAuthorizationRequestOperationView.valueOf(operation.name),
            provider = provider.value,
            authorizationId = checkNotNull(cardAuthorizationId) { "Pedido $id sem pré-autorização" }.value,
            status = PaymentRequestStatusView.valueOf(status.name),
            attempts = attempts,
            nextAttemptAt = nextAttemptAt,
            inFlight = inFlight,
            lastFailure = lastFailure,
            createdAt = createdAt,
            updatedAt = updatedAt,
            sentAt = sentAt,
        )
}
