package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.TypedId
import com.zeny.hotel.shared.UuidV7
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * API pública do `payments` (H1 do M3, M3 E08): toda cobrança passa por uma intenção de pagamento ([start]) com a
 * finalidade e o destino **opacos** (o `payments` não conhece contas, comandas nem parcelas) e um provedor. O provedor
 * `MANUAL` (RF-PAG-03: maquininha não integrada, Pix ou dinheiro conferidos por quem opera) confirma na hora; os do
 * M7 (Pix com PSP, cartão integrado) confirmam depois. A intenção confirmada publica [PaymentSucceeded] pelo outbox, na
 * transação de quem a iniciou. **Não confere permissão** (quem chama já se autorizou); a escrita é auditada
 * (`payments.payment-intent.start`) em nome do ator corrente, ou do sistema.
 */
interface PaymentsApi {
    /**
     * Inicia a intenção e a submete ao provedor ([NewPaymentIntent.provider]): com o `MANUAL`, ela volta já
     * `SUCCEEDED`, com a referência informada ([NewPaymentIntent.reference]), e [PaymentSucceeded] fica no outbox da
     * transação de quem chama (desfeita, nada fica). Chame dentro da transação de escrita do caso de uso. Provedor
     * desconhecido: `IllegalArgumentException` (erro de programação). Valor não positivo ou referência fora do formato
     * (até 40 letras, dígitos, `.`, `_` ou `-`, com menos de 13 dígitos: nunca um número de cartão, RNF-10), ou
     * validade ([NewPaymentIntent.expiresAt]) no `MANUAL` ou que não seja depois de agora:
     * `400 PAYMENT_INTENT_INVALID`.
     */
    fun start(intent: NewPaymentIntent): PaymentIntentSummary

    /** A intenção; `null` se não existe. */
    fun intent(id: PaymentIntentId): PaymentIntentSummary?

    /**
     * Inicia uma cobrança Pix (D1 da E02 do M7): cria a intenção pendente no provedor Pix escolhido
     * (`zeny.payments.pix-provider`), com o `txid` gerado pelo servidor e a validade de agora mais
     * [PixChargeRequest.expiresIn], e enfileira a criação da cobrança no provedor. Nada sai para o provedor aqui: chame
     * dentro da transação de escrita do caso de uso e, depois que ela retorna (nunca num `afterCommit`),
     * [sendPixCharge]. Devolve a cobrança pendente, sem copia-e-cola. Sem provedor Pix escolhido, ou ele sem conexão
     * (desligado ou sem credencial): `422 PAYMENT_PIX_NOT_CONFIGURED`. Validade fora de 1 minuto a 7 dias, ou valor não
     * positivo: `400 PAYMENT_INTENT_INVALID`.
     */
    fun startPixCharge(request: PixChargeRequest): PixChargeView

    /**
     * Envia ao provedor a cobrança Pix da intenção [intentId] iniciada por [startPixCharge] e a devolve relida:
     * enviada, com o copia-e-cola; ainda pendente (o envio é repetido depois pelo job, com conciliação), ou com o
     * pedido recusado. **Fora de transação** (dentro de uma: `IllegalStateException`). Intenção sem cobrança Pix:
     * `IllegalArgumentException` (erro de programação).
     */
    fun sendPixCharge(intentId: PaymentIntentId): PixChargeView

    /** A cobrança Pix da intenção [intentId]; `null` se ela não existe ou não é uma cobrança Pix. */
    fun pixCharge(intentId: PaymentIntentId): PixChargeView?
}

/**
 * Uma cobrança Pix nova: a finalidade e o destino opacos (como em [NewPaymentIntent]), o valor (positivo) e a validade
 * contada de agora, de 1 minuto a 7 dias.
 */
data class PixChargeRequest(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val expiresIn: Duration,
)

/** A situação do envio da cobrança ao provedor: pendente (ou repetindo), enviada, recusada ou encerrada à mão. */
enum class PixChargeRequestStatus {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,
}

/**
 * Uma cobrança Pix: a intenção, o `txid`, o valor, a validade, o "copia e cola" (o conteúdo do QR, depois que o
 * provedor criou a cobrança), a situação da intenção ([status]) e a do envio ao provedor ([requestStatus]). [held]: a
 * intenção ainda `PENDING` está segurada por uma divergência de confirmação (o dinheiro chegou, mas não a confirma, à
 * espera da conciliação): mostrar o QR de novo convidaria a um segundo pagamento. Só mostre o QR com a intenção ainda
 * `PENDING` e não [held]. O `toString` não mostra o copia-e-cola.
 */
data class PixChargeView(
    val intentId: PaymentIntentId,
    val txid: String,
    val amount: Money,
    val expiresAt: Instant,
    val copyAndPaste: String?,
    val status: PaymentIntentStatus,
    val requestStatus: PixChargeRequestStatus,
    val held: Boolean = false,
) {
    override fun toString(): String =
        "PixChargeView(intentId=$intentId, status=$status, requestStatus=$requestStatus, held=$held, " +
            "hasCopyAndPaste=${copyAndPaste != null})"
}

/** Id de uma intenção de pagamento. */
@JvmInline
value class PaymentIntentId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): PaymentIntentId = PaymentIntentId(UuidV7.generate())
    }
}

/**
 * Código de um provedor de pagamento (porta `PaymentProvider`, um adaptador por provedor; RF-PAG-06): maiúsculas,
 * dígitos e `_`, até 30. No M3 só existe o [MANUAL]; o M7 acrescenta os do PSP Pix e do adquirente.
 */
@JvmInline
value class PaymentProviderCode(
    val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "Código de provedor fora do formato: $value" }
    }

    override fun toString(): String = value

    companion object {
        private val PATTERN = Regex("^[A-Z][A-Z0-9_]{0,29}$")

        /** Registro manual (RF-PAG-03): confirma na hora, com a referência informada por quem opera. */
        val MANUAL = PaymentProviderCode("MANUAL")
    }
}

/**
 * A finalidade da intenção, opaca para o `payments`: `<módulo>.<nome-kebab>` (`billing.folio-payment`,
 * `billing.folio-deposit`). Quem inicia a intenção a define e a lê de volta no evento.
 */
@JvmInline
value class PaymentPurpose(
    val value: String,
) {
    init {
        require(OPAQUE_CODE.matches(value)) { "Finalidade fora do formato: $value" }
    }

    override fun toString(): String = value
}

/** O destino do pagamento, opaco para o `payments`: o tipo (`<módulo>.<nome-kebab>`, como `billing.folio`) e o id. */
data class PaymentTarget(
    val type: String,
    val id: UUID,
) {
    init {
        require(OPAQUE_CODE.matches(type)) { "Tipo de destino fora do formato: $type" }
    }
}

private val OPAQUE_CODE = Regex("^[a-z][a-z0-9]*\\.[a-z][a-z0-9-]*$")

/**
 * Situação de uma intenção (D1 da E01 do M7): pendente no provedor, confirmada, recusada ou vencida sem pagamento. Só a
 * pendente muda (`PENDING → SUCCEEDED | FAILED | EXPIRED`); as outras três são finais. A devolução não muda a situação:
 * "devolvida parcial ou total" sai de [PaymentIntentSummary.refundedAmount].
 */
enum class PaymentIntentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    EXPIRED,
}

/**
 * Uma intenção nova: a finalidade, o destino, o valor (positivo) e o provedor. [reference] é o identificador que quem
 * opera informou no registro manual (NSU, autorização ou o identificador do Pix), opcional; nunca dado de cartão.
 * [expiresAt] é a validade escolhida por quem cria a intenção (a de uma cobrança Pix, por exemplo), nunca a do
 * provedor: depois dela a intenção pendente pode vencer (`EXPIRED`). Nula no `MANUAL`, que confirma na hora.
 */
data class NewPaymentIntent(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val provider: PaymentProviderCode,
    val reference: String? = null,
    val expiresAt: Instant? = null,
)

/**
 * Uma intenção de pagamento. [providerReference] é a referência que o provedor devolveu (no manual, a informada).
 * [refundedAmount] é a soma das devoluções confirmadas (zero se nenhuma): igual a [amount], a intenção está devolvida
 * por inteiro; entre zero e [amount], em parte.
 */
data class PaymentIntentSummary(
    val id: PaymentIntentId,
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val provider: PaymentProviderCode,
    val status: PaymentIntentStatus,
    val providerReference: String?,
    val createdAt: Instant,
    val succeededAt: Instant?,
    val expiresAt: Instant?,
    val refundedAmount: Money,
)
