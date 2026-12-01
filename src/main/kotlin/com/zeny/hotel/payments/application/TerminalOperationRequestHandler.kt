package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * O início da operação no terminal da intenção (`START_TERMINAL_OPERATION`, D4 da E18 do M7): pelo provedor da intenção
 * ([PaymentProviders.terminals], nunca a seleção `card-provider`, RF-PAG-06), com a referência do pedido (a da
 * intenção), o id do terminal **gravado na criação da intenção** (mesmo que a configuração tenha sido repontada) e o
 * valor da intenção. Só sai com a intenção ainda `PENDING` e não vencida (antes de qualquer chamada: `REQUEST_INVALID`,
 * ou `UNKNOWN_OUTCOME` com a marca de escrita em curso, que ela mantém).
 * O id remoto do pedido é o id da order.
 *
 * A conciliação busca as orders da referência do pedido ([TerminalProvider.operationsByReference]) e só aceita
 * exatamente uma que case (referência, terminal e valor): com a intenção `PENDING` e não vencida, nenhuma order é
 * [Reconciliation.NotFound] (o reenvio é seguro); duas ou mais, ou uma que não casa, [Reconciliation.Ambiguous]. Com a
 * intenção que já não pode receber a order (fora de `PENDING` ou vencida), a busca ainda consulta e só uma order que
 * casa grava `SENT` (a order existe e quem a verifica é a consulta); o resto é [Reconciliation.Ambiguous], nunca
 * `NotFound`: o reenvio cairia em `REQUEST_INVALID` e apagaria a marca de escrita em curso.
 */
@Component
class TerminalOperationRequestHandler(
    private val intents: PaymentIntentStore,
    private val operations: TerminalOperationStore,
    private val providers: PaymentProviders,
    private val clock: Clock,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.START_TERMINAL_OPERATION

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val intent = intentOf(request)
        if (!acceptsOrder(intent)) throw refusal(request)
        val terminal = terminalRefOf(request)
        val created =
            capability(request).startOperation(
                NewTerminalOperation(request.idempotencyReference, terminal, intent.amount, request.id.toString()),
            )
        return ProviderWriteResult(created.orderId)
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation {
        val intent = intentOf(request)
        val terminal = terminalRefOf(request)
        val provider = capability(request)
        val open = acceptsOrder(intent)
        val result =
            reconciling(request) {
                val found = provider.operationsByReference(request.idempotencyReference, request.id.toString())
                val matching = found.singleOrNull()?.takeIf { it.matches(request, terminal, intent) }
                when {
                    matching != null -> Reconciliation.Found(ProviderWriteResult(matching.orderId))
                    found.isEmpty() -> Reconciliation.NotFound
                    else -> Reconciliation.Ambiguous
                }
            }
        // Só a intenção que ainda pode receber a order admite o reenvio: fora disso, quem decide é a verificação.
        return if (result is Reconciliation.NotFound && !open) Reconciliation.Ambiguous else result
    }

    private fun TerminalOperationStatus.matches(
        request: PaymentProviderRequest,
        terminal: String,
        intent: PaymentIntent,
    ) = externalReference == request.idempotencyReference && terminalRef == terminal && amount == intent.amount

    /**
     * A recusa do envio a uma intenção que já não pode receber a order. Sem a marca, nada saiu: `REQUEST_INVALID`, a
     * falha local. Com a marca (o reenvio depois de a busca não achar nada, e a intenção fechou ou venceu nesse meio),
     * uma escrita anterior pode existir: `UNKNOWN_OUTCOME`, que mantém a marca para a conciliação seguinte e a
     * verificação (a falha local a apagaria).
     */
    private fun refusal(request: PaymentProviderRequest): RuntimeException =
        if (request.inFlight) {
            PaymentProviderException(ProviderFailure.UNKNOWN_OUTCOME, null, SEND_OPERATION)
        } else {
            LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        }

    /** A intenção ainda pode receber a order: `PENDING` e com a validade por vir. */
    private fun acceptsOrder(intent: PaymentIntent): Boolean {
        val expiresAt = intent.expiresAt
        return intent.status == PaymentIntentStatus.PENDING && expiresAt != null && clock.instant() < expiresAt
    }

    private fun intentOf(request: PaymentProviderRequest) =
        intents.intent(request.requireIntent()) ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    /** O id do terminal gravado na criação da intenção. */
    private fun terminalRefOf(request: PaymentProviderRequest): String =
        operations.find(request.requireIntent())?.terminalRef
            ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    private fun capability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)

    private companion object {
        /** A operação da porta, no texto fixo da falha. */
        const val SEND_OPERATION = "startOperation"
    }
}
