package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PixChargeRequest
import com.zeny.hotel.payments.PixChargeRequestStatus
import com.zeny.hotel.payments.PixChargeView
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O copia-e-cola de uma cobrança Pix, gravado com o `SENT` do pedido. O `toString` não mostra o copia-e-cola. */
data class PixCharge(
    val intentId: PaymentIntentId,
    val copyAndPaste: String,
    val createdAt: Instant,
) {
    override fun toString(): String = "PixCharge(intentId=$intentId, createdAt=$createdAt)"
}

/**
 * A cobrança Pix de uma intenção como está gravada: o pedido da criação ([requestId], com o `txid`, a situação dele e a
 * marca de escrita em curso, [requestInFlight], com o ambiente dela, [requestEnvironment]), o ambiente atual do
 * provedor ([providerEnvironment], o da conexão vigente) e o copia-e-cola, se o provedor já o deu. O `toString` não
 * mostra o copia-e-cola.
 */
data class PixChargeRecord(
    val requestId: UUID,
    val txid: String,
    val requestStatus: ProviderRequestStatus,
    val copyAndPaste: String?,
    val requestInFlight: Boolean = false,
    val requestEnvironment: PaymentProviderEnvironment? = null,
    val providerEnvironment: PaymentProviderEnvironment? = null,
) {
    override fun toString(): String =
        "PixChargeRecord(requestId=$requestId, requestStatus=$requestStatus, hasCopyAndPaste=${copyAndPaste != null})"
}

/**
 * A cadência da verificação de uma cobrança pela consulta ao provedor (D6 da E02 do M7): quando verificar de novo,
 * quantas verificações já houve e o instante do aviso (webhook) ainda não atendido. Sem dado do provedor.
 */
data class PixChargeCheck(
    val intentId: PaymentIntentId,
    val nextCheckAt: Instant,
    val checks: Int,
    val requestedAt: Instant?,
)

/** As cobranças Pix (`payments.pix_charge`, *append-only*) e a cadência delas, na transação corrente. */
interface PixChargeStore {
    /** A cobrança Pix da intenção: o pedido da criação e o copia-e-cola; `null` se a intenção não tem o pedido. */
    fun find(intentId: PaymentIntentId): PixChargeRecord? = findAll(listOf(intentId))[intentId]

    /** As cobranças das intenções [intentIds] numa consulta só (E33 do M7); as sem o pedido ficam de fora. */
    fun findAll(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, PixChargeRecord>

    /** Grava o copia-e-cola da cobrança; um por intenção (o segundo lança). */
    fun add(charge: PixCharge)

    /**
     * Se a intenção tem uma divergência que segura a intenção pendente (`HOLDING_PENDING` dos tipos de divergência: o
     * dinheiro chegou, mas não a confirma, à espera da conciliação) e a resolução da E29 não a liberou: a
     * confirmada e a encerrada sem transação de dinheiro sem dono (D3).
     */
    fun held(intentId: PaymentIntentId): Boolean = intentId in heldOf(listOf(intentId))

    /** As intenções de [intentIds] seguras como em [held], numa consulta só (E33 do M7). */
    fun heldOf(intentIds: Collection<PaymentIntentId>): Set<PaymentIntentId>

    /** A cadência da intenção; `null` se não há. */
    fun checkOf(intentId: PaymentIntentId): PixChargeCheck?

    /** Grava a cadência da intenção, nova ou por cima da que existe. */
    fun saveCheck(check: PixChargeCheck)

    /**
     * Marca o aviso do webhook (D5 da E02 do M7): `requested_at` e `next_check_at` = [now] na cadência das intenções
     * do [provider] com os [txids] que estão `PENDING`, ou `EXPIRED` desde [expiredSince] e sem a divergência
     * `PAID_AFTER_EXPIRY` gravada (aviso tardio). Devolve as intenções marcadas; as demais (desconhecidas, concluídas,
     * vencidas há mais tempo) ficam como estão.
     */
    fun markRequested(
        provider: PaymentProviderCode,
        txids: Set<String>,
        now: Instant,
        expiredSince: Instant,
    ): List<PaymentIntentId>

    /**
     * Registra uma verificação feita (D6 da E02 do M7): `checks + 1` e o [nextCheckAt]; com [served], limpa o aviso
     * (`requested_at`) só se ele é de antes do início da verificação ([startedAt]): um aviso que chegou durante ela
     * continua pendente.
     */
    fun recordCheck(
        intentId: PaymentIntentId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    )

    /** Limpa o aviso pendente da intenção, se ele é de até [before]; um aviso posterior fica. */
    fun clearRequested(
        intentId: PaymentIntentId,
        before: Instant,
    )

    /**
     * As intenções cuja verificação está devida em [now] (D6 da E02 do M7), as mais atrasadas primeiro (por
     * `next_check_at` e id), até [limit]: as `PENDING` (com [polling] falso, só as avisadas pelo webhook e as já
     * vencidas) e as `EXPIRED` com aviso pendente (aviso tardio). As concluídas ficam de fora.
     */
    fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
    ): List<PaymentIntentId>
}

/**
 * A cobrança Pix (D1 da E02 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: [start] cria a intenção pendente
 * pelo domínio, no provedor Pix escolhido, com a cadência de verificação e o pedido da criação na transação de quem
 * chama; [send] envia o pedido fora de transação, pelo [PaymentRequestSender], e relê a cobrança. Não confere permissão
 * (como o resto da `PaymentsApi`).
 */
@Service
@Suppress("LongParameterList") // as portas da cobrança
class PaymentPixCharges(
    private val intents: PaymentIntentStore,
    private val charges: PixChargeStore,
    private val requests: PaymentRequests,
    private val sender: PaymentRequestSender,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
    private val properties: PaymentsProperties = PaymentsProperties(),
) {
    /**
     * Inicia a cobrança: confere a validade (1 minuto a 7 dias, senão `400 PAYMENT_INTENT_INVALID`) e o provedor Pix
     * escolhido com conexão (senão `422 PAYMENT_PIX_NOT_CONFIGURED`); grava a intenção pendente com o `txid` gerado
     * pelo servidor e a validade, a cadência (primeira verificação depois de `zeny.payments.pix.min-check-delay`) e o
     * pedido da criação.
     */
    @Audited(PaymentsAudit.START_PIX_CHARGE)
    @Transactional
    fun start(request: PixChargeRequest): PixChargeView {
        requireValidity(request.expiresIn)
        val provider = configuredProvider()
        val now = now()
        val intent =
            PaymentIntent.start(
                request.purpose,
                request.target,
                request.amount,
                provider,
                currentActor.currentOrNull()?.userId,
                now,
                now + request.expiresIn,
            )
        intent.markPending(PaymentIdentifiers.newServerReference())
        audit.created(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intents.add(intent)
        intents.flush()
        charges.saveCheck(PixChargeCheck(intent.id, now + properties.pix.minCheckDelay, 0, null))
        val enqueued = requests.enqueueCharge(intent.id)
        // A cobrança acabou de nascer: nenhuma divergência a segura ainda.
        return intent.view(checkNotNull(intent.providerReference), null, enqueued.status, held = false)
    }

    /** Envia o pedido da cobrança da intenção [intentId], fora de transação, e devolve a cobrança relida. */
    fun send(intentId: PaymentIntentId): PixChargeView {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da cobrança Pix não pode rodar dentro de uma transação."
        }
        val charge = requireNotNull(charges.find(intentId)) { "Intenção $intentId sem cobrança Pix" }
        sender.send(charge.requestId)
        return checkNotNull(view(intentId)) { "Cobrança Pix da intenção $intentId não relida" }
    }

    /** A cobrança Pix da intenção [intentId]; `null` se ela não existe ou não é uma cobrança Pix. */
    @Transactional(readOnly = true)
    fun pixCharge(intentId: PaymentIntentId): PixChargeView? = view(intentId)

    /** As cobranças de [intentIds] como em [pixCharge]: três consultas, qualquer que seja o número (E33 do M7). */
    @Transactional(readOnly = true)
    fun pixCharges(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, PixChargeView> {
        val found = charges.findAll(intentIds)
        if (found.isEmpty()) return emptyMap()
        val held = charges.heldOf(found.keys)
        return intents.intents(found.keys).associate { intent ->
            val charge = found.getValue(intent.id)
            intent.id to intent.view(charge.txid, charge.copyAndPaste, charge.requestStatus, intent.id in held)
        }
    }

    private fun view(intentId: PaymentIntentId): PixChargeView? {
        val intent = intents.intent(intentId)
        val charge = intent?.let { charges.find(intentId) }
        return charge?.let { intent.view(it.txid, it.copyAndPaste, it.requestStatus, charges.held(intentId)) }
    }

    private fun configuredProvider(): PaymentProviderCode {
        val code = providers.pix()?.code
        if (code == null || connections.current(code) == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_PIX_NOT_CONFIGURED,
                "Não há provedor Pix configurado e ligado para cobrar.",
            )
        }
        return code
    }

    private fun requireValidity(expiresIn: Duration) {
        if (expiresIn < MIN_VALIDITY || expiresIn > MAX_VALIDITY) {
            val message = "A validade da cobrança Pix vai de 1 minuto a 7 dias."
            throw InvalidInputException(
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                message,
                listOf(FieldViolation("expiresIn", PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
            )
        }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun PaymentIntent.view(
        txid: String,
        copyAndPaste: String?,
        requestStatus: ProviderRequestStatus,
        held: Boolean,
    ) = PixChargeView(
        intentId = id,
        txid = txid,
        amount = amount,
        expiresAt = checkNotNull(expiresAt) { "Cobrança Pix sem validade" },
        copyAndPaste = copyAndPaste,
        status = status,
        requestStatus = PixChargeRequestStatus.valueOf(requestStatus.name),
        // Só a pendente é segurada: a divergência de uma intenção já concluída não muda o que se mostra. A exceção é a
        // encerrada (`FAILED`) pela resolução da E29 com dinheiro sem dono: `held` segue verdadeiro (o aviso).
        held = held && (status == PaymentIntentStatus.PENDING || status == PaymentIntentStatus.FAILED),
    )

    private companion object {
        val MIN_VALIDITY: Duration = Duration.ofMinutes(1)
        val MAX_VALIDITY: Duration = Duration.ofDays(7)
    }
}
