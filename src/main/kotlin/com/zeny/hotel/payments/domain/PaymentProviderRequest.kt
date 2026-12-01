package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.UuidV7
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.util.UUID

/**
 * A escrita que um pedido leva ao provedor: criar a cobrança Pix, devolver um Pix, iniciar a operação (a order) no
 * terminal Smart POS da intenção (E18 do M7: um pedido por intenção, com a referência da intenção) ou cancelá-la, e,
 * da pré-autorização (E23 do M7, dono pré-autorização em vez de intenção), iniciar a order dela no terminal e
 * cancelá-la, e capturá-la (E26 do M7: o dono é a intenção de captura).
 */
enum class ProviderRequestOperation {
    CREATE_PIX_CHARGE,
    REFUND,
    START_TERMINAL_OPERATION,
    CANCEL_TERMINAL_OPERATION,
    START_TERMINAL_AUTHORIZATION,
    CANCEL_TERMINAL_AUTHORIZATION,
    CAPTURE_TERMINAL_AUTHORIZATION,
}

/** `SENT` e `DISMISSED` são finais; `FAILED` espera o `retry` ou o `dismiss` (D1 da E14 do M7). */
enum class ProviderRequestStatus { PENDING, SENT, FAILED, DISMISSED }

/**
 * Um pedido de escrita ao provedor de pagamento (D1 e D2 da E14 do M7, ARCHITECTURE §12): um por recurso (uma cobrança
 * por intenção, uma devolução por linha de devolução), com a referência idempotente gerada pelo servidor
 * ([idempotencyReference], o `txid` da intenção ou a referência da devolução), repetida em toda tentativa.
 *
 * Situação: `PENDING → SENT | FAILED`, `FAILED → PENDING` ([retry]) e `FAILED → DISMISSED` ([dismiss]); fora disso,
 * [PaymentRequestTransitionException] (o banco recusa também).
 *
 * A tomada: [inFlight] é a marca de escrita em curso, com o ambiente em que a escrita saiu ([claimedEnvironment]); ela
 * só some quando o id remoto é gravado ([markSent]) ou quando algo prova que nada saiu (`keepMark`/`clearMark` falsos).
 * [claimToken] e [claimedUntil] são o prazo de quem tomou o pedido agora, para a escrita ou a conciliação; quem os
 * grava é a persistência, por compare-and-set em transação própria, e a entidade só os reflete na leitura (salvo
 * [markInFlight], o espelho em memória). Toda gravação de resultado devolve o prazo.
 *
 * O dono do pedido é a intenção ([paymentIntentId]) ou, nas duas operações da pré-autorização (E23 do M7), a
 * pré-autorização ([cardAuthorizationId]): sempre exatamente um dos dois, fixo.
 *
 * O `toString` não mostra a referência nem o id remoto.
 */
@Entity
@Table(name = "provider_request", schema = "payments")
@Suppress("TooManyFunctions", "LongParameterList") // uma função por transição; os dados fixos do pedido
class PaymentProviderRequest private constructor(
    @Id
    val id: UUID,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    val operation: ProviderRequestOperation,
    @Column(name = "provider", nullable = false, updatable = false)
    private val providerValue: String,
    @Column(name = "payment_intent_id", updatable = false)
    private val paymentIntentIdValue: UUID?,
    @Column(name = "card_authorization_id", updatable = false)
    private val cardAuthorizationIdValue: UUID?,
    @Column(name = "refund_id", updatable = false)
    val refundId: UUID?,
    @Column(name = "idempotency_reference", nullable = false, updatable = false)
    val idempotencyReference: String,
    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Instant,
) {
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ProviderRequestStatus = ProviderRequestStatus.PENDING
        protected set

    @Column(nullable = false)
    var attempts: Int = 0
        protected set

    @Column(name = "next_attempt_at", nullable = false)
    var nextAttemptAt: Instant = createdAt
        protected set

    @Column(name = "in_flight", nullable = false)
    var inFlight: Boolean = false
        protected set

    @Column(name = "claim_token")
    var claimToken: UUID? = null
        protected set

    @Column(name = "claimed_until")
    var claimedUntil: Instant? = null
        protected set

    @Enumerated(EnumType.STRING)
    @Column(name = "claimed_environment")
    var claimedEnvironment: PaymentProviderEnvironment? = null
        protected set

    @Column(name = "remote_ref")
    var remoteRef: String? = null
        protected set

    /** O código estável da última falha (o nome do `ProviderFailure` ou um código local), nunca texto do provedor. */
    @Column(name = "last_failure")
    var lastFailure: String? = null
        protected set

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = createdAt
        protected set

    @Column(name = "sent_at")
    var sentAt: Instant? = null
        protected set

    @Version
    @Column(nullable = false)
    var version: Long = 0
        protected set

    val provider: PaymentProviderCode get() = PaymentProviderCode(providerValue)

    /** A intenção dona do pedido; `null` no pedido da pré-autorização. */
    val paymentIntentId: PaymentIntentId? get() = paymentIntentIdValue?.let(::PaymentIntentId)

    /** A pré-autorização dona do pedido; `null` no pedido da intenção. */
    val cardAuthorizationId: CardAuthorizationId? get() = cardAuthorizationIdValue?.let(::CardAuthorizationId)

    /**
     * A tomada para a escrita **só no objeto em memória**, com o [token], o prazo [until] e o [environment] da conexão:
     * o espelho do `tryClaimWrite` da persistência, que é quem a grava (compare-and-set em transação própria). Pedido
     * que não está pendente: [PaymentRequestTransitionException]; já marcado: `IllegalStateException`.
     */
    fun markInFlight(
        token: UUID,
        until: Instant,
        environment: PaymentProviderEnvironment,
    ) {
        requirePending(ProviderRequestStatus.PENDING)
        check(!inFlight) { "Pedido $id já tem escrita em curso" }
        inFlight = true
        claimedEnvironment = environment
        claimToken = token
        claimedUntil = until
    }

    /** O provedor criou o recurso: grava o id remoto, limpa a marca e devolve o prazo. */
    fun markSent(
        remoteRef: String,
        now: Instant,
    ) {
        requirePending(ProviderRequestStatus.SENT)
        require(remoteRef.isNotBlank()) { "Id remoto vazio" }
        this.remoteRef = remoteRef
        status = ProviderRequestStatus.SENT
        sentAt = now
        updatedAt = now
        dropMark()
        releaseDeadline()
    }

    /**
     * Uma tentativa falhou, com o [code] estável (fora do formato, `IllegalArgumentException`), e conta como tentativa
     * (houve chamada), como na FNRH. Temporária: reagenda pela [policy], até a [PaymentRetryPolicy.maxAttempts]-ésima,
     * que vira `FAILED`; permanente: `FAILED` já. Devolve o prazo sempre; a marca só some com [keepMark] falso. `true`
     * se o pedido falhou (o alerta é de quem chamou).
     */
    fun recordFailure(
        code: String,
        keepMark: Boolean,
        temporary: Boolean,
        now: Instant,
        policy: PaymentRetryPolicy,
    ): Boolean {
        require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        val failed = !temporary || attempts + 1 >= policy.maxAttempts
        requirePending(if (failed) ProviderRequestStatus.FAILED else ProviderRequestStatus.PENDING)
        lastFailure = code
        updatedAt = now
        attempts++
        if (temporary) nextAttemptAt = now.plus(policy.delayAfter(attempts))
        if (failed) status = ProviderRequestStatus.FAILED
        if (!keepMark) dropMark()
        releaseDeadline()
        return failed
    }

    /**
     * Falha nossa antes da chamada, com o [code] local estável (`REQUEST_INVALID`, `CAPABILITY_MISSING`): `FAILED` já,
     * sem contar tentativa (nada saiu), sem a marca e sem o prazo.
     */
    fun failLocally(
        code: String,
        now: Instant,
    ) {
        require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        requirePending(ProviderRequestStatus.FAILED)
        lastFailure = code
        status = ProviderRequestStatus.FAILED
        updatedAt = now
        dropMark()
        releaseDeadline()
    }

    /**
     * Devolve o prazo sem gastar tentativa (nada saiu: provedor sem configuração). Com [clearMark], limpa também a
     * marca (o caminho da escrita, antes da chamada); sem ele, a marca fica (a conciliação).
     */
    fun releaseClaim(
        clearMark: Boolean,
        now: Instant,
    ) {
        requirePending(ProviderRequestStatus.PENDING)
        updatedAt = now
        if (clearMark) dropMark()
        releaseDeadline()
    }

    /**
     * Volta um `FAILED` à fila, sem tentativas e já devido. **Preserva a marca** e o ambiente dela: com a marca, a
     * próxima execução concilia antes de qualquer reenvio.
     */
    fun retry(now: Instant) {
        requireFailed(ProviderRequestStatus.PENDING)
        status = ProviderRequestStatus.PENDING
        attempts = 0
        lastFailure = null
        nextAttemptAt = now
        updatedAt = now
    }

    /** Encerra à mão um `FAILED` (um `PENDING` não: poderia abandonar uma escrita em curso sem conciliação). */
    fun dismiss(now: Instant) {
        requireFailed(ProviderRequestStatus.DISMISSED)
        status = ProviderRequestStatus.DISMISSED
        updatedAt = now
    }

    private fun dropMark() {
        inFlight = false
        claimedEnvironment = null
    }

    private fun releaseDeadline() {
        claimToken = null
        claimedUntil = null
    }

    private fun requirePending(target: ProviderRequestStatus) {
        if (status != ProviderRequestStatus.PENDING) throw PaymentRequestTransitionException(status, target)
    }

    private fun requireFailed(target: ProviderRequestStatus) {
        if (status != ProviderRequestStatus.FAILED) throw PaymentRequestTransitionException(status, target)
    }

    override fun toString(): String =
        "PaymentProviderRequest(id=$id, operation=$operation, provider=$providerValue, status=$status, " +
            "attempts=$attempts, inFlight=$inFlight)"

    companion object {
        private val SERVER_REFERENCE = Regex("^[a-z]{${PaymentIdentifiers.SERVER_REFERENCE_LENGTH}}$")

        /** O pedido de criar a cobrança Pix da intenção, com o `txid` dela ([reference]). */
        fun charge(
            intentId: PaymentIntentId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(ProviderRequestOperation.CREATE_PIX_CHARGE, intentId, null, null, provider, reference, now)

        /** O pedido de devolver a linha [refundId] da intenção, com a referência da devolução ([reference]). */
        fun refund(
            intentId: PaymentIntentId,
            refundId: UUID,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(ProviderRequestOperation.REFUND, intentId, null, refundId, provider, reference, now)

        /**
         * O pedido de iniciar a operação no terminal da intenção, com a referência dela ([reference], a que vai à order
         * como `external_reference` e chave idempotente).
         */
        fun terminalOperation(
            intentId: PaymentIntentId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(ProviderRequestOperation.START_TERMINAL_OPERATION, intentId, null, null, provider, reference, now)

        /**
         * O pedido de cancelar no terminal a order da intenção vencida, com a referência do cancelamento ([reference],
         * a chave idempotente dele, nova: não é a da order).
         */
        fun terminalCancel(
            intentId: PaymentIntentId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(ProviderRequestOperation.CANCEL_TERMINAL_OPERATION, intentId, null, null, provider, reference, now)

        /**
         * O pedido de iniciar a order de pré-autorização no terminal (E23 do M7), com a referência dela ([reference],
         * o `external_reference` e a chave idempotente: gerada pelo servidor).
         */
        fun terminalAuthorization(
            authorizationId: CardAuthorizationId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(
                ProviderRequestOperation.START_TERMINAL_AUTHORIZATION,
                null,
                authorizationId,
                null,
                provider,
                reference,
                now,
            )

        /** O pedido de cancelar no terminal a order da pré-autorização, com a referência do cancelamento. */
        fun terminalAuthorizationCancel(
            authorizationId: CardAuthorizationId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(
                ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION,
                null,
                authorizationId,
                null,
                provider,
                reference,
                now,
            )

        /**
         * O pedido de capturar a order de pré-autorização no terminal (E26 do M7) pela intenção de captura [intentId],
         * com a referência da captura ([reference], a chave idempotente: a `provider_reference` da intenção).
         */
        fun terminalCapture(
            intentId: PaymentIntentId,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest =
            create(
                ProviderRequestOperation.CAPTURE_TERMINAL_AUTHORIZATION,
                intentId,
                null,
                null,
                provider,
                reference,
                now,
            )

        @Suppress("LongParameterList") // o dono (um dos dois), a devolução e os dados fixos do pedido
        private fun create(
            operation: ProviderRequestOperation,
            intentId: PaymentIntentId?,
            authorizationId: CardAuthorizationId?,
            refundId: UUID?,
            provider: PaymentProviderCode,
            reference: String,
            now: Instant,
        ): PaymentProviderRequest {
            require(provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem pedido ao provedor" }
            require(SERVER_REFERENCE.matches(reference)) { "Referência idempotente fora do padrão do servidor" }
            return PaymentProviderRequest(
                UuidV7.generate(),
                operation,
                provider.value,
                intentId?.value,
                authorizationId?.value,
                refundId,
                reference,
                now,
            )
        }
    }
}

/**
 * Transição fora do ciclo de vida do pedido ao provedor (D1 da E14 do M7): `409 PAYMENT_REQUEST_INVALID_TRANSITION`. A
 * mensagem só cita as situações.
 */
class PaymentRequestTransitionException(
    val from: ProviderRequestStatus,
    val to: ProviderRequestStatus,
) : ConflictException(
        PaymentsErrorCodes.PAYMENT_REQUEST_INVALID_TRANSITION,
        "O pedido ao provedor de pagamento não passa de $from para $to.",
    )
