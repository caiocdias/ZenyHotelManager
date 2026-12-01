package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O que a escrita no provedor devolveu e o pedido grava no `SENT`: o id remoto e, na criação da cobrança Pix, o
 * "copia e cola" (D2 da E02 do M7), que vai a `payments.pix_charge` na mesma transação. O `toString` não mostra o
 * copia-e-cola.
 */
data class ProviderWriteResult(
    val remoteRef: String,
    val copyAndPaste: String? = null,
) {
    override fun toString(): String =
        "ProviderWriteResult(remoteRef=$remoteRef, hasCopyAndPaste=${copyAndPaste != null})"
}

/**
 * Grava o resultado do envio de um pedido ao provedor (D6 da E14 do M7), cada método na sua transação e com uma
 * entrada `payments.request.send` (ator: o sistema). Fica num bean à parte de quem chama o provedor fora de transação:
 * a autoinvocação pularia o proxy, e com ele o `@Transactional` e o `@Audited`.
 *
 * Cada método relê o pedido com a linha travada e só se aplica se ele ainda está `PENDING` com o [UUID] `token` da
 * tomada desta execução; senão (o prazo venceu e outra execução tomou o pedido, ou ele já foi resolvido) não grava
 * nada, não vai à trilha e só registra no log. Devolve `true` se aplicou. Um pedido que passa a `FAILED` gera o alerta
 * do [PaymentRequestAlerts], depois do commit.
 */
@Component
class PaymentRequestRecorder(
    private val store: PaymentProviderRequestStore,
    private val pixCharges: PixChargeStore,
    private val audit: AuditContext,
    private val policy: PaymentRetryPolicy,
    private val alerts: PaymentRequestAlerts,
    private val clock: Clock,
) {
    /**
     * O provedor criou o recurso: `SENT` com o id remoto, sem a marca. Na cobrança Pix, o copia-e-cola do [result], se
     * veio, é gravado em `payments.pix_charge` na mesma transação (um por intenção: um segundo lança e desfaz o
     * `SENT`).
     */
    @Audited(PaymentsAudit.SEND_REQUEST)
    @Transactional
    fun sent(
        id: UUID,
        token: UUID,
        result: ProviderWriteResult,
    ): Boolean =
        change(id, token) { now ->
            markSent(result.remoteRef, now)
            val copyAndPaste = result.copyAndPaste
            if (operation == ProviderRequestOperation.CREATE_PIX_CHARGE && copyAndPaste != null) {
                pixCharges.add(
                    PixCharge(checkNotNull(paymentIntentId) { "Cobrança Pix sem intenção" }, copyAndPaste, now),
                )
            }
        }

    /**
     * A escrita (ou a conciliação) falhou com o [code] estável: conta a tentativa; a temporária reagenda pela política
     * até esgotar, a permanente falha já. A marca só some com [keepMark] falso (algo provou que nada saiu).
     */
    @Audited(PaymentsAudit.SEND_REQUEST)
    @Transactional
    fun failed(
        id: UUID,
        token: UUID,
        code: String,
        temporary: Boolean,
        keepMark: Boolean,
    ): Boolean = change(id, token) { recordFailure(code, keepMark, temporary, it, policy) }

    /** Falha nossa antes da chamada (`REQUEST_INVALID`, `CAPABILITY_MISSING`): `FAILED` sem a marca e sem tentativa. */
    @Audited(PaymentsAudit.SEND_REQUEST)
    @Transactional
    fun failedLocally(
        id: UUID,
        token: UUID,
        code: String,
    ): Boolean = change(id, token) { failLocally(code, it) }

    /**
     * Nada saiu (provedor sem configuração ou desligado): devolve o prazo sem gastar tentativa; a marca some só com
     * [clearMark] (o caminho da escrita), e fica na conciliação.
     */
    @Audited(PaymentsAudit.SEND_REQUEST)
    @Transactional
    fun released(
        id: UUID,
        token: UUID,
        clearMark: Boolean,
    ): Boolean = change(id, token) { releaseClaim(clearMark, it) }

    private fun change(
        id: UUID,
        token: UUID,
        transition: PaymentProviderRequest.(Instant) -> Unit,
    ): Boolean {
        val request = checkNotNull(store.findForUpdate(id)) { "Pedido ao provedor $id não encontrado" }
        if (request.status != ProviderRequestStatus.PENDING || request.claimToken != token) {
            log.info(
                "Pagamentos: pedido {} ({}, {}) está {} ou com outra tomada; o resultado do envio não é gravado",
                id,
                request.operation,
                request.provider.value,
                request.status,
            )
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.PROVIDER_REQUEST, id) { request.auditState() }
        request.transition(clock.instant().truncatedTo(ChronoUnit.MICROS))
        store.save(request)
        if (request.status == ProviderRequestStatus.FAILED) alerts.afterCommit(request)
        return true
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PaymentRequestRecorder::class.java)
    }
}
