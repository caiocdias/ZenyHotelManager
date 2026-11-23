package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * Porta de um provedor de pagamento (RF-PAG-06, ARCHITECTURE §12: porta no módulo e um adaptador por provedor, em
 * `infrastructure`). O provedor recebe a intenção já gravada (pendente) e a referência informada por quem opera, e
 * devolve o resultado: confirmado na hora (o `MANUAL`), pendente (o Pix e o cartão do M7, confirmados depois por
 * notificação ou consulta) ou recusado. Um provedor novo é um bean que implementa esta porta com um [code] próprio; o
 * boot recusa código repetido.
 */
interface PaymentProvider {
    val code: PaymentProviderCode

    fun start(
        intent: PaymentIntent,
        reference: String?,
    ): ProviderOutcome
}

/** O resultado de um provedor ao iniciar a intenção. */
sealed interface ProviderOutcome {
    /** Confirmado, com a referência do provedor. */
    data class Succeeded(
        val reference: String?,
    ) : ProviderOutcome

    /** A confirmar depois (M7), com a referência da cobrança no provedor. */
    data class Pending(
        val reference: String?,
    ) : ProviderOutcome

    /**
     * Recusado, com o **código estável** da falha (`PROVIDER_REJECTED`; maiúsculas, dígitos e `_`, até 40), nunca o
     * texto do provedor. O `MANUAL` nunca recusa.
     */
    data class Failed(
        val code: String,
    ) : ProviderOutcome
}

// ---- as capacidades (D8 da E01 do M7)

/**
 * Uma capacidade de um provedor integrado (D8 da E01 do M7). O adaptador implementa só as que o fornecedor tem (nunca
 * uma porta única com `UnsupportedOperationException`). Toda operação roda **fora de transação do banco**, lança
 * [PaymentProviderException] em falha (sem chamar nada se o provedor está sem configuração: `NOT_CONFIGURED`) e
 * registra cada chamada HTTP no [PaymentIntegrationLog]. O `correlationRef` é uma referência opaca nossa (o id do
 * pedido ou da intenção), nunca dado pessoal.
 *
 * **Contrato das escritas** ([PixChargeProvider.createCharge], [RefundProvider.refund],
 * [TerminalProvider.startOperation]; ARCHITECTURE §12.2): a chamada **inteira** da porta, inclusive a autenticação (o
 * token OAuth da E09), retries internos e redirecionamentos, termina antes de `connect-timeout + read-timeout` do
 * provedor contados do início da chamada; o que o adaptador lê antes do HTTP (a conexão, a credencial) consome a
 * `zeny.payments.requests.claim-margin`. É isso que garante que o prazo da tomada do pedido vence só depois de a
 * escrita terminar; um adaptador que não cumpre isso precisa de um prazo de tomada maior. Só `UNAVAILABLE` (conexão
 * recusada ou timeout de conexão) e `NOT_CONFIGURED` dizem que nada saiu.
 */
interface ProviderCapability {
    val code: PaymentProviderCode
}

/** Cobrança Pix imediata (o `cob` da API Pix do BCB). */
interface PixChargeProvider : ProviderCapability {
    /**
     * Cria a cobrança com o `txid` gerado pelo servidor (`PUT /cob/{txid}`). O `txid` é único por recebedor: repetir
     * o pedido com ele nunca cria uma segunda cobrança. Segue o contrato das escritas de [ProviderCapability].
     */
    fun createCharge(charge: NewPixCharge): PixChargeStatus

    /** Consulta a cobrança (`GET /cob/{txid}`). */
    fun charge(
        txid: String,
        correlationRef: String,
    ): PixChargeStatus
}

/** Devolução de um Pix recebido, pelo `endToEndId` dele. */
interface RefundProvider : ProviderCapability {
    /**
     * Pede a devolução com o id gerado pelo servidor (`PUT /pix/{e2eid}/devolucao/{id}`). Segue o contrato das
     * escritas de [ProviderCapability].
     */
    fun refund(refund: NewProviderRefund): ProviderRefundStatus

    /** Consulta a devolução (`GET /pix/{e2eid}/devolucao/{id}`). */
    fun refundStatus(
        endToEndId: String,
        refundId: String,
        correlationRef: String,
    ): ProviderRefundStatus
}

/** Operação de cartão num terminal Smart POS do adquirente (o provedor falso a implementa na E03). */
interface TerminalProvider : ProviderCapability {
    /**
     * Envia ao terminal o pedido com o id gerado pelo servidor. Segue o contrato das escritas de [ProviderCapability].
     */
    fun startOperation(operation: NewTerminalOperation): TerminalOperationStatus

    /** Consulta o pedido. */
    fun operation(
        operationId: String,
        correlationRef: String,
    ): TerminalOperationStatus
}

/** As transações do provedor num período, para a conciliação (o provedor falso a implementa na E05). */
interface TransactionSource : ProviderCapability {
    fun transactions(
        from: Instant,
        to: Instant,
    ): List<ProviderTransaction>
}

// ---- os tipos neutros da porta

/** Os formatos dos identificadores trocados com os provedores (Global Constraints e D10 da E01 do M7). */
object ProviderIds {
    private val TXID = Regex("^[a-zA-Z0-9]{26,35}$")
    private val SERVER_REFERENCE = Regex("^[a-z]{${PaymentIdentifiers.SERVER_REFERENCE_LENGTH}}$")
    private val RETURN_ID = Regex("^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$")
    private val COPY_AND_PASTE = Regex("^[\\x20-\\x7E]{1,512}$")

    /** O `txid` de uma cobrança imediata da API Pix do BCB: 26 a 35 letras ou dígitos. */
    fun isTxid(value: String): Boolean = TXID.matches(value)

    /** Uma referência gerada pelo servidor ([PaymentIdentifiers.newServerReference]): 32 letras minúsculas. */
    fun isServerReference(value: String): Boolean = SERVER_REFERENCE.matches(value)

    /** O `rtrId` de uma devolução Pix: `D` + ISPB (8 dígitos) + data e hora (12 dígitos) + 11 letras ou dígitos. */
    fun isReturnId(value: String): Boolean = RETURN_ID.matches(value)

    /** O "copia e cola" de uma cobrança Pix: 1 a 512 caracteres ASCII imprimíveis (de espaço a `~`). */
    fun isCopyAndPaste(value: String): Boolean = COPY_AND_PASTE.matches(value)
}

/** Uma cobrança Pix nova: o `txid` gerado pelo servidor, o valor (positivo) e a validade contada da criação. */
data class NewPixCharge(
    val txid: String,
    val amount: Money,
    val expiresIn: Duration,
    val correlationRef: String,
) {
    init {
        require(ProviderIds.isServerReference(txid)) { "txid fora do padrão do servidor" }
        require(amount.isPositive()) { "Valor da cobrança não positivo" }
        require(expiresIn.seconds > 0) { "Validade da cobrança não positiva" }
    }
}

/** A situação do registro da cobrança no provedor (o `status` da API Pix). */
enum class PixChargeState {
    /** Gerada, ainda não paga nem removida (`ATIVA`). */
    ACTIVE,

    /** Paga (`CONCLUIDA`): não aceita outro pagamento. */
    COMPLETED,

    /** Removida a pedido do recebedor (`REMOVIDA_PELO_USUARIO_RECEBEDOR`). */
    REMOVED_BY_RECEIVER,

    /** Removida pelo PSP (`REMOVIDA_PELO_PSP`). */
    REMOVED_BY_PROVIDER,
}

/**
 * Uma cobrança como o provedor a devolve: o `txid`, a situação, o valor original, o "copia e cola" (o conteúdo do QR,
 * quando o provedor o dá) e, só quando paga, o pagamento único dela. Uma cobrança paga sem pagamento, ou com pagamento
 * sem estar paga, não existe (`IllegalArgumentException`): o adaptador a trata como resposta ambígua. O "copia e cola"
 * **não** é validado aqui (ruling da revisão da Task 1 da E02 do M7): esta é também a resposta da consulta que
 * confirma, e um copia-e-cola fora do padrão não pode impedir a confirmação de uma cobrança paga. Quem o grava confere
 * o formato ([ProviderIds.isCopyAndPaste], no handler de `CREATE_PIX_CHARGE`); a consulta de confirmação o ignora.
 */
data class PixChargeStatus(
    val txid: String,
    val state: PixChargeState,
    val amount: Money,
    val copyAndPaste: String?,
    val payment: PixPayment?,
) {
    init {
        require(ProviderIds.isTxid(txid)) { "txid fora do padrão do BCB" }
        require((state == PixChargeState.COMPLETED) == (payment != null)) { "Pagamento incoerente com a situação" }
    }

    /** Sem o "copia e cola" (traz a chave do recebedor). */
    override fun toString(): String = "PixChargeStatus(txid=$txid, state=$state, amount=$amount)"
}

/** O pagamento de uma cobrança: o `endToEndId` (padrão estrito do BCB), o valor (positivo) e o instante dele. */
data class PixPayment(
    val endToEndId: String,
    val amount: Money,
    val paidAt: Instant,
) {
    init {
        require(PaymentIdentifiers.isEndToEndId(endToEndId)) { "endToEndId fora do padrão" }
        require(amount.isPositive()) { "Valor pago não positivo" }
    }
}

/** Uma devolução nova: o `endToEndId` do Pix recebido, o id gerado pelo servidor e o valor (positivo). */
data class NewProviderRefund(
    val endToEndId: String,
    val refundId: String,
    val amount: Money,
    val correlationRef: String,
) {
    init {
        require(PaymentIdentifiers.isEndToEndId(endToEndId)) { "endToEndId fora do padrão" }
        require(ProviderIds.isServerReference(refundId)) { "Id da devolução fora do padrão do servidor" }
        require(amount.isPositive()) { "Valor da devolução não positivo" }
    }
}

/** A situação de uma devolução no provedor (o `status` da API Pix). */
enum class ProviderRefundState {
    /** `EM_PROCESSAMENTO`. */
    PROCESSING,

    /** `DEVOLVIDO`. */
    REFUNDED,

    /** `NAO_REALIZADO`: o motivo (texto livre do provedor) nunca é lido. */
    NOT_DONE,
}

/** Uma devolução como o provedor a devolve: o nosso id, o `rtrId` do BCB, a situação e o valor. */
data class ProviderRefundStatus(
    val refundId: String,
    val returnId: String,
    val state: ProviderRefundState,
    val amount: Money,
) {
    init {
        require(ProviderIds.isServerReference(refundId)) { "Id da devolução fora do padrão do servidor" }
        require(ProviderIds.isReturnId(returnId)) { "rtrId fora do padrão" }
        require(amount.isPositive()) { "Valor da devolução não positivo" }
    }
}

/** Um pedido novo ao terminal: o id gerado pelo servidor, o terminal e o valor (positivo). A E03 o completa. */
data class NewTerminalOperation(
    val operationId: String,
    val terminalId: String,
    val amount: Money,
    val correlationRef: String,
) {
    init {
        require(ProviderIds.isServerReference(operationId)) { "Id do pedido fora do padrão do servidor" }
        require(amount.isPositive()) { "Valor do pedido não positivo" }
    }
}

/** A situação de um pedido ao terminal. */
enum class TerminalOperationState {
    PENDING,
    APPROVED,
    DECLINED,
    CANCELED,
}

/** Um pedido ao terminal como o provedor o devolve. */
data class TerminalOperationStatus(
    val operationId: String,
    val state: TerminalOperationState,
    val amount: Money,
)

/** Uma transação do provedor para a conciliação (E05): a referência dele, o valor e o instante. */
data class ProviderTransaction(
    val reference: String,
    val amount: Money,
    val occurredAt: Instant,
)

// ---- os provedores registrados

/**
 * Os provedores registrados, por código; código repetido impede o boot (D8 da E01 do M7). Os adaptadores integrados
 * ficam **sempre** registrados: a escolha por propriedade (`zeny.payments.pix-provider` e
 * `zeny.payments.card-provider`; vazia = capacidade desligada) vale só para as **operações novas** ([pix], [card]). A
 * consulta, a devolução e a conciliação de uma intenção vão pelo provedor dela ([refunds], [transactions]), para trocar
 * de provedor não abandonar as intenções pendentes do anterior (RF-PAG-06). O boot recusa uma escolha com código fora
 * do formato, sem adaptador ou sem a capacidade.
 */
@Component
class PaymentProviders(
    providers: List<PaymentProvider>,
    capabilities: List<ProviderCapability> = emptyList(),
    properties: PaymentsProperties = PaymentsProperties(),
) {
    private val byCode: Map<PaymentProviderCode, PaymentProvider> =
        unique("Provedor de pagamento", providers) { it.code }
    private val pixByCode = unique("Cobrança Pix", capabilities.filterIsInstance<PixChargeProvider>()) { it.code }
    private val refundsByCode = unique("Devolução", capabilities.filterIsInstance<RefundProvider>()) { it.code }
    private val terminalsByCode = unique("Terminal", capabilities.filterIsInstance<TerminalProvider>()) { it.code }
    private val transactionsByCode =
        unique("Transações", capabilities.filterIsInstance<TransactionSource>()) { it.code }

    private val pix: PixChargeProvider? = selected("pix-provider", properties.pixProvider, pixByCode)
    private val card: TerminalProvider? = selected("card-provider", properties.cardProvider, terminalsByCode)

    /** O provedor do código; desconhecido é erro de programação. */
    fun of(code: PaymentProviderCode): PaymentProvider =
        requireNotNull(byCode[code]) { "Provedor de pagamento desconhecido: $code" }

    val codes: Set<PaymentProviderCode> get() = byCode.keys

    /** O provedor escolhido para as cobranças Pix novas; `null` se nenhum. */
    fun pix(): PixChargeProvider? = pix

    /** O provedor escolhido para as operações novas de cartão no terminal; `null` se nenhum. */
    fun card(): TerminalProvider? = card

    /**
     * A cobrança Pix pelo provedor de [code] (o da intenção), escolhido ou não; `null` se ele não cobra. É por onde o
     * pedido de uma intenção já criada vai, para trocar de provedor não abandoná-lo (RF-PAG-06).
     */
    fun pixCharges(code: PaymentProviderCode): PixChargeProvider? = pixByCode[code]

    /** A devolução pelo provedor de [code] (o da intenção), escolhido ou não; `null` se ele não devolve. */
    fun refunds(code: PaymentProviderCode): RefundProvider? = refundsByCode[code]

    /** As transações do provedor de [code], escolhido ou não; `null` se ele não as dá. */
    fun transactions(code: PaymentProviderCode): TransactionSource? = transactionsByCode[code]

    private companion object {
        fun <T> unique(
            what: String,
            found: List<T>,
            code: (T) -> PaymentProviderCode,
        ): Map<PaymentProviderCode, T> =
            found.groupBy(code).mapValues { (key, all) ->
                check(all.size == 1) { "$what: provedor $key registrado ${all.size} vezes" }
                all.single()
            }

        /** A escolha da propriedade: vazia é nenhuma; fora do formato, sem adaptador ou sem capacidade, o boot cai. */
        fun <T> selected(
            property: String,
            value: String?,
            byCode: Map<PaymentProviderCode, T>,
        ): T? {
            val wanted = value?.trim()?.ifEmpty { null } ?: return null
            val code =
                requireNotNull(runCatching { PaymentProviderCode(wanted) }.getOrNull()) {
                    "zeny.payments.$property fora do formato de código de provedor"
                }
            return checkNotNull(byCode[code]) {
                "zeny.payments.$property=$code: nenhum adaptador registrado com essa capacidade (o FAKE_PSP exige " +
                    "zeny.payments.allow-fake-provider=true)"
            }
        }
    }
}
