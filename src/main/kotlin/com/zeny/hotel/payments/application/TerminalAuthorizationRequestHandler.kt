package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * O início da order de pré-autorização no terminal (`START_TERMINAL_AUTHORIZATION`, D6 e D8 da E23 do M7): pelo
 * provedor do pedido ([PaymentProviders.terminals], nunca a seleção `card-provider`, RF-PAG-06), com a referência do
 * pedido, o id do terminal **gravado na criação da pré-autorização** e o valor dela, sempre `MANUAL`
 * ([TerminalCaptureMode]). Só sai com a pré-autorização ainda `PENDING` e com a janela do pedido por vir (antes de
 * qualquer chamada: `REQUEST_INVALID`, ou `UNKNOWN_OUTCOME` com a marca de escrita em curso, que ela mantém). O id
 * remoto do pedido é o id da order.
 *
 * A conciliação busca as orders da referência do pedido ([TerminalProvider.operationsByReference]) e só aceita
 * exatamente uma que case (referência, terminal, valor e `capture_mode` manual): achada, é [Reconciliation.Found] (a
 * order existe, aprovada ou não: quem a verifica é a consulta); nenhuma é [Reconciliation.NotFound] (o reenvio é
 * seguro) só com a pré-autorização ainda `PENDING` na janela, e [Reconciliation.Ambiguous] fora dela (o reenvio cairia
 * em `REQUEST_INVALID` e apagaria a marca). Uma order que não casa (outro terminal, valor ou `capture_mode`, outra
 * referência) ou duas ou mais seguram a pré-autorização ([TerminalHoldReason.MISMATCH]) e são
 * [Reconciliation.Ambiguous].
 */
@Component
class TerminalAuthorizationRequestHandler(
    private val authorizations: CardAuthorizationStore,
    private val terminals: TerminalAuthorizationStore,
    private val providers: PaymentProviders,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) : ProviderRequestHandler {
    private val writes = TransactionTemplate(transactionManager)

    override val operation = ProviderRequestOperation.START_TERMINAL_AUTHORIZATION

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val authorization = authorizationOf(request)
        if (!acceptsOrder(authorization)) throw refusal(request)
        val terminal = terminalRefOf(authorization)
        val created =
            capability(request).startOperation(
                NewTerminalOperation(
                    request.idempotencyReference,
                    terminal,
                    authorization.amount,
                    request.id.toString(),
                    TerminalCaptureMode.MANUAL,
                ),
            )
        return ProviderWriteResult(created.orderId)
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation {
        val authorization = authorizationOf(request)
        val terminal = terminalRefOf(authorization)
        val provider = capability(request)
        val open = acceptsOrder(authorization)
        val result =
            reconciling(request) {
                val found = provider.operationsByReference(request.idempotencyReference, request.id.toString())
                val matching = found.singleOrNull()?.takeIf { it.matches(request, terminal, authorization) }
                when {
                    matching != null -> {
                        Reconciliation.Found(ProviderWriteResult(matching.orderId))
                    }

                    found.isEmpty() -> {
                        Reconciliation.NotFound
                    }

                    else -> {
                        hold(authorization)
                        Reconciliation.Ambiguous
                    }
                }
            }
        // Só a pré-autorização que ainda pode receber a order admite o reenvio: fora disso, quem decide é a
        // verificação.
        return if (result is Reconciliation.NotFound && !open) Reconciliation.Ambiguous else result
    }

    private fun TerminalOperationStatus.matches(
        request: PaymentProviderRequest,
        terminal: String,
        authorization: CardAuthorization,
    ) = externalReference == request.idempotencyReference &&
        terminalRef == terminal &&
        amount == authorization.amount &&
        capture == TerminalCaptureMode.MANUAL

    /** Segura a pré-autorização: a order achada não é a do pedido, e nada sai nem se confirma às cegas. */
    private fun hold(authorization: CardAuthorization) {
        writes.executeWithoutResult { terminals.hold(authorization.id, TerminalHoldReason.MISMATCH) }
    }

    /**
     * A recusa do envio a uma pré-autorização que já não pode receber a order. Sem a marca, nada saiu:
     * `REQUEST_INVALID`, a falha local. Com a marca (o reenvio depois de a busca não achar nada, e a janela passou ou a
     * pré-autorização mudou nesse meio), uma escrita anterior pode existir: `UNKNOWN_OUTCOME`, que mantém a marca para
     * a conciliação seguinte e a verificação (a falha local a apagaria).
     */
    private fun refusal(request: PaymentProviderRequest): RuntimeException =
        if (request.inFlight) {
            PaymentProviderException(ProviderFailure.UNKNOWN_OUTCOME, null, SEND_OPERATION)
        } else {
            LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        }

    /** A pré-autorização ainda pode receber a order: `PENDING` e com a janela do pedido por vir. */
    private fun acceptsOrder(authorization: CardAuthorization): Boolean =
        authorization.status == CardAuthorizationStatus.PENDING && clock.instant() < authorization.reportExpiresAt

    private fun authorizationOf(request: PaymentProviderRequest): CardAuthorization {
        val id = request.cardAuthorizationId ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        return authorizations.find(id) ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
    }

    /** O id do terminal gravado na criação da pré-autorização. */
    private fun terminalRefOf(authorization: CardAuthorization): String =
        terminals.find(authorization.id)?.terminalRef
            ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    private fun capability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)

    private companion object {
        /** A operação da porta, no texto fixo da falha. */
        const val SEND_OPERATION = "startOperation"
    }
}
