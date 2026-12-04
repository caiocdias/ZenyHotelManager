package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.CardNumbers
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

/**
 * Operação de cartão num terminal Smart POS do adquirente (D3 da E18 do M7; o provedor falso a implementa). O pedido
 * ao terminal é uma order: criada com a referência idempotente do servidor, consultada pelo id que o adquirente deu a
 * ela (`orderId`) ou, para conciliar um resultado incerto, buscada pela nossa referência.
 */
interface TerminalProvider : ProviderCapability {
    /**
     * Envia ao terminal o pedido com a referência gerada pelo servidor (`external_reference` e chave idempotente
     * iguais a ela): repetir com a mesma referência nunca cria uma segunda order. Segue o contrato das escritas de
     * [ProviderCapability]. A resposta que não é a do pedido (outra referência, outro terminal, outro valor ou outra
     * captura) é `UNKNOWN_OUTCOME`. Com [TerminalCaptureMode.MANUAL] (a pré-autorização, E23 do M7), o adaptador sem
     * captura manual recusa antes do HTTP (`CAPABILITY_MISSING`): nunca a envia como venda.
     */
    fun startOperation(op: NewTerminalOperation): TerminalOperationStatus

    /** Consulta a order pelo id do adquirente. */
    fun operation(
        orderId: String,
        correlationRef: String,
    ): TerminalOperationStatus

    /**
     * Busca as orders de uma referência nossa: a conciliação do resultado incerto (a escrita pode ter sido gravada).
     * Zero, uma ou mais de uma; uma resposta que não se entende inteira é `UNKNOWN_OUTCOME`. Cada order vem como a
     * consulta a devolve, sem conferir que é a esperada: quem concilia confere.
     */
    fun operationsByReference(
        externalReference: String,
        correlationRef: String,
    ): List<TerminalOperationStatus>

    /**
     * Cancela no terminal a order [cancel] (`POST /v1/orders/{orderId}/cancel`, chave idempotente = `cancelId`, com o
     * cancelamento permitido também da order já no terminal): repetir com o mesmo `cancelId` nunca cancela duas vezes.
     * Segue o contrato das escritas de [ProviderCapability]. A order já final (`409`) é
     * [TerminalCancelResult.NotCancelable], nunca falha; a resposta que não é a order pedida é `UNKNOWN_OUTCOME`.
     */
    fun cancelOperation(cancel: TerminalOperationCancel): TerminalCancelResult

    /**
     * Captura, total ou parcialmente, a order de pré-autorização [capture] (`POST /v1/orders/{orderId}/capture`, chave
     * idempotente = `captureId`, corpo com o valor capturado; E26 do M7): repetir com o mesmo `captureId` nunca captura
     * duas vezes. Segue o contrato das escritas de [ProviderCapability]. O adaptador sem captura manual recusa antes do
     * HTTP (`CAPABILITY_MISSING`). A order fora da espera da captura (`409`) é [TerminalCaptureResult.NotCapturable],
     * nunca sucesso; a resposta que não é a captura pedida (outra order, situação que não aprovada, valor capturado
     * diferente do pedido, captura automática) é `UNKNOWN_OUTCOME`.
     */
    fun captureOperation(capture: TerminalOperationCapture): TerminalCaptureResult

    /**
     * Reembolsa por inteiro o pagamento da order [refund] (`POST /v1/orders/{orderId}/refund`, chave idempotente =
     * `refundId`, corpo vazio: só o reembolso total; E24 do M7): repetir com o mesmo `refundId` nunca reembolsa duas
     * vezes. Segue o contrato das escritas de [ProviderCapability]. A recusa do adquirente (`409`: a order fora da
     * janela ou já reembolsada) é [ProviderRefundState.NOT_DONE] sem id, nunca falha; a resposta que não é o reembolso
     * pedido (outra order, nenhum ou mais de um reembolso, outro valor) é `UNKNOWN_OUTCOME`.
     */
    fun refundOperation(refund: NewTerminalRefund): TerminalRefund
}

/**
 * As transações recebidas do provedor num período, para a conciliação (E05 do M7; o provedor falso a implementa).
 *
 * [transactions] devolve as transações do intervalo `[from, to)`: o Pix recebido e o cartão aprovado no período
 * (inclusive o já estornado, com o valor original), só com valor positivo. É uma **leitura**: segue o contrato de
 * leitura de [ProviderCapability] (falha fechada com [PaymentProviderException]) e a resposta incompleta, fora do
 * formato ou com mais de 50 páginas falha **inteira**, sem resultado parcial. O prazo total da leitura, somando as
 * páginas, é `zeny.payments.reconciliation.read-deadline`; estourado, falha. [correlationRef] é o id da execução, para
 * o registro de integração. Roda fora de transação do banco.
 */
interface TransactionSource : ProviderCapability {
    fun transactions(
        from: Instant,
        to: Instant,
        correlationRef: String,
    ): List<ProviderTransaction>
}

// ---- os tipos neutros da porta

/** Os formatos dos identificadores trocados com os provedores (Global Constraints e D10 da E01 do M7). */
object ProviderIds {
    private val TXID = Regex("^[a-zA-Z0-9]{26,35}$")
    private val SERVER_REFERENCE = Regex("^[a-z]{${PaymentIdentifiers.SERVER_REFERENCE_LENGTH}}$")
    private val RETURN_ID = Regex("^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$")
    private val COPY_AND_PASTE = Regex("^[\\x20-\\x7E]{1,512}$")
    private val ORDER_ID = Regex("^ORD[0-9A-Z]{1,32}$")
    private val PAYMENT_ID = Regex("^[A-Z0-9]{1,40}$")
    private val REMOTE_TERMINAL_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val TERMINAL_REFUND_ID = Regex("^[A-Za-z0-9_-]{1,35}$")

    /** O `txid` de uma cobrança imediata da API Pix do BCB: 26 a 35 letras ou dígitos. */
    fun isTxid(value: String): Boolean = TXID.matches(value)

    /** Uma referência gerada pelo servidor ([PaymentIdentifiers.newServerReference]): 32 letras minúsculas. */
    fun isServerReference(value: String): Boolean = SERVER_REFERENCE.matches(value)

    /** O `rtrId` de uma devolução Pix: `D` + ISPB (8 dígitos) + data e hora (12 dígitos) + 11 letras ou dígitos. */
    fun isReturnId(value: String): Boolean = RETURN_ID.matches(value)

    /** O "copia e cola" de uma cobrança Pix: 1 a 512 caracteres ASCII imprimíveis (de espaço a `~`). */
    fun isCopyAndPaste(value: String): Boolean = COPY_AND_PASTE.matches(value)

    /** O id de uma order do adquirente: `ORD` + 1 a 32 letras maiúsculas ou dígitos. */
    fun isOrderId(value: String): Boolean = ORDER_ID.matches(value)

    /** O id de um pagamento dentro da order: 1 a 40 letras maiúsculas ou dígitos. */
    fun isPaymentId(value: String): Boolean = PAYMENT_ID.matches(value)

    /** O id do terminal no adquirente: 1 a 64 letras, dígitos, `-` ou `_`. */
    fun isRemoteTerminalId(value: String): Boolean = REMOTE_TERMINAL_ID.matches(value)

    /**
     * O id do reembolso de uma order no adquirente: 1 a 35 letras, dígitos, `-` ou `_` (cabe no `remote_ref`), nunca
     * com cara de número de cartão.
     */
    fun isTerminalRefundId(value: String): Boolean =
        TERMINAL_REFUND_ID.matches(value) && !CardNumbers.looksLikeCardNumber(value)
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

/**
 * Como a order do terminal captura o valor (E23 do M7): [AUTOMATIC] é a venda (a captura é a aprovação); [MANUAL] é a
 * pré-autorização, que reserva o valor e espera a captura ou o cancelamento.
 */
enum class TerminalCaptureMode { AUTOMATIC, MANUAL }

/**
 * Um pedido novo ao terminal: a referência gerada pelo servidor ([operationId], `[a-z]{32}`; é o `external_reference`
 * e a chave idempotente), o id do terminal no adquirente ([terminalRef], o gravado na criação da intenção), o valor
 * (positivo) e a captura ([capture]: a venda da E18 é [TerminalCaptureMode.AUTOMATIC]).
 */
data class NewTerminalOperation(
    val operationId: String,
    val terminalRef: String,
    val amount: Money,
    val correlationRef: String,
    val capture: TerminalCaptureMode = TerminalCaptureMode.AUTOMATIC,
) {
    init {
        require(ProviderIds.isServerReference(operationId)) { "Id do pedido fora do padrão do servidor" }
        require(ProviderIds.isRemoteTerminalId(terminalRef)) { "Id do terminal fora do padrão" }
        require(amount.isPositive()) { "Valor do pedido não positivo" }
    }
}

/**
 * O cancelamento de uma order no terminal: o id da order ([orderId], nunca com cara de número de cartão), a referência
 * do pedido de cancelamento ([cancelId], gerada pelo servidor: é a chave idempotente) e a de correlação do registro.
 */
data class TerminalOperationCancel(
    val orderId: String,
    val cancelId: String,
    val correlationRef: String,
) {
    init {
        require(ProviderIds.isOrderId(orderId) && !CardNumbers.looksLikeCardNumber(orderId)) {
            "Id da order fora do padrão"
        }
        require(ProviderIds.isServerReference(cancelId)) { "Id do cancelamento fora do padrão do servidor" }
    }
}

/** O que o adquirente respondeu ao cancelamento da order. */
sealed interface TerminalCancelResult {
    /** `200`: a order foi cancelada. */
    data class Canceled(
        val status: TerminalOperationStatus,
    ) : TerminalCancelResult

    /** `202`: o cancelamento foi aceito com a order já no terminal (o terminal a retira). */
    data class Accepted(
        val status: TerminalOperationStatus,
    ) : TerminalCancelResult

    /** `409`: a order já está final (processada, por exemplo): não há o que cancelar. */
    data object NotCancelable : TerminalCancelResult
}

/**
 * A captura da order de pré-autorização [orderId] (E26 do M7): a referência da captura ([captureId], gerada pelo
 * servidor: é a chave idempotente), o valor capturado ([amount], positivo; no máximo o pré-autorizado, o que o
 * adquirente confere) e a referência de correlação do registro.
 */
data class TerminalOperationCapture(
    val orderId: String,
    val captureId: String,
    val amount: Money,
    val correlationRef: String,
) {
    init {
        require(ProviderIds.isOrderId(orderId) && !CardNumbers.looksLikeCardNumber(orderId)) {
            "Id da order fora do padrão"
        }
        require(ProviderIds.isServerReference(captureId)) { "Id da captura fora do padrão do servidor" }
        require(amount.isPositive()) { "Valor da captura não positivo" }
    }
}

/** O que o adquirente respondeu à captura da order. */
sealed interface TerminalCaptureResult {
    /**
     * `200`: a order foi capturada: aprovada, captura manual, `amount` o pré-autorizado e o pagamento com o valor
     * capturado.
     */
    data class Captured(
        val status: TerminalOperationStatus,
    ) : TerminalCaptureResult

    /** `409`: a order não está esperando a captura (já capturada, cancelada ou vencida). */
    data object NotCapturable : TerminalCaptureResult
}

/**
 * O reembolso total da order [orderId] (E24 do M7): o id do reembolso gerado pelo servidor ([refundId], `[a-z]{32}`: é
 * a chave idempotente), o valor (positivo, o da devolução) e a referência de correlação do registro.
 */
data class NewTerminalRefund(
    val orderId: String,
    val refundId: String,
    val amount: Money,
    val correlationRef: String,
) {
    init {
        require(ProviderIds.isOrderId(orderId) && !CardNumbers.looksLikeCardNumber(orderId)) {
            "Id da order fora do padrão"
        }
        require(ProviderIds.isServerReference(refundId)) { "Id do reembolso fora do padrão do servidor" }
        require(amount.isPositive()) { "Valor do reembolso não positivo" }
    }
}

/**
 * O reembolso de uma order como o adquirente o devolve (`transactions.refunds[]`, só um): o id dele no adquirente
 * ([ProviderIds.isTerminalRefundId]; nulo só na recusa sem id, [ProviderRefundState.NOT_DONE]), o valor e a situação.
 */
data class TerminalRefund(
    val providerRefundId: String?,
    val amount: Money,
    val state: ProviderRefundState,
) {
    init {
        require(providerRefundId?.let(ProviderIds::isTerminalRefundId) ?: (state == ProviderRefundState.NOT_DONE)) {
            "Id do reembolso fora do padrão"
        }
        require(amount.isPositive()) { "Valor do reembolso não positivo" }
    }
}

/** A situação de um pedido ao terminal (a da order, fechada; o que não se mapeia é `UNKNOWN_OUTCOME`). */
enum class TerminalOperationState {
    /** `created` ou `at_terminal`: não decidido (uma recusa de pagamento dentro da order não decide nada). */
    PENDING,

    /** `processed`, com o pagamento `processed`. */
    APPROVED,

    /** `failed`. */
    DECLINED,

    /** `canceled` ou `expired`. */
    CANCELED,

    /** `refunded`: o pagamento `processed` reembolsado por inteiro (E24 do M7), com o reembolso. */
    REFUNDED,

    /**
     * A pré-autorização aprovada (E23 do M7): só com a captura [TerminalCaptureMode.MANUAL], sempre com o pagamento, e
     * **não final**: a order ainda espera a captura ou o cancelamento.
     */
    AUTHORIZED,
}

/**
 * Uma order como o provedor a devolve (D3 da E18): o id dela, a nossa referência (`externalReference`, como o provedor
 * a devolveu, para quem concilia conferir), o terminal, a situação, se é final (só [TerminalOperationState.PENDING] e
 * [TerminalOperationState.AUTHORIZED] não são), a captura ([capture], lida da resposta), o valor da operação, só quando
 * aprovada, autorizada ou reembolsada, o pagamento único e, só com o pagamento, o reembolso único dele ([refund], E24
 * do M7; obrigatório e devolvido na reembolsada). Aprovada, autorizada ou reembolsada sem pagamento, pagamento sem uma
 * delas, reembolsada sem o reembolso devolvido, reembolso sem pagamento, ou autorizada sem a captura manual, não existe
 * (`IllegalArgumentException`): o adaptador a trata como resposta ambígua. Nenhum campo de número de cartão: o id da
 * order e o do pagamento que parecem um PAN são recusados.
 */
data class TerminalOperationStatus(
    val orderId: String,
    val externalReference: String,
    val terminalRef: String,
    val state: TerminalOperationState,
    val final: Boolean,
    val amount: Money,
    val payment: TerminalPayment?,
    val refund: TerminalRefund? = null,
    val capture: TerminalCaptureMode = TerminalCaptureMode.AUTOMATIC,
) {
    init {
        require(ProviderIds.isOrderId(orderId) && !CardNumbers.looksLikeCardNumber(orderId)) {
            "Id da order fora do padrão"
        }
        require(externalReference.isNotEmpty() && externalReference.length <= MAX_REFERENCE) {
            "Referência externa fora do padrão"
        }
        require(ProviderIds.isRemoteTerminalId(terminalRef)) { "Id do terminal fora do padrão" }
        require(amount.isPositive()) { "Valor da operação não positivo" }
        require(final == (state !in OPEN)) { "Final incoerente com a situação" }
        require(state != TerminalOperationState.AUTHORIZED || capture == TerminalCaptureMode.MANUAL) {
            "Autorizada sem captura manual"
        }
        require((state in WITH_PAYMENT) == (payment != null)) { "Pagamento incoerente com a situação" }
        // Na captura manual (E26), o pagamento é o capturado: nunca maior que o pré-autorizado. Na venda, o
        // desencontro de valores é da verificação (MISMATCH), não do adaptador.
        require(capture != TerminalCaptureMode.MANUAL || payment == null || payment.amount <= amount) {
            "Pagamento maior que o valor da order pré-autorizada"
        }
        require(refund == null || payment != null) { "Reembolso sem pagamento" }
        require((state == TerminalOperationState.REFUNDED) == (refund?.state == ProviderRefundState.REFUNDED)) {
            "Reembolso incoerente com a situação"
        }
    }

    private companion object {
        const val MAX_REFERENCE = 64
        val WITH_PAYMENT =
            setOf(TerminalOperationState.APPROVED, TerminalOperationState.REFUNDED, TerminalOperationState.AUTHORIZED)

        /** As situações em que a order ainda espera: o terminal ou, na pré-autorização, a captura ou o cancelamento. */
        val OPEN = setOf(TerminalOperationState.PENDING, TerminalOperationState.AUTHORIZED)
    }
}

/**
 * O pagamento aprovado de uma order (RNF-10: só o que o M3 aceita da resposta do adquirente): o id (nunca com cara de
 * número de cartão), o valor do pagamento (o `amount`, nunca o `paid_amount`), a bandeira, os 4 últimos dígitos e a
 * autorização (cada um nulo se fora do formato do M3: nunca derruba a confirmação) e o instante da aprovação.
 */
data class TerminalPayment(
    val paymentId: String,
    val amount: Money,
    val brand: String?,
    val last4: String?,
    val authorizationCode: String?,
    val approvedAt: Instant,
) {
    init {
        require(ProviderIds.isPaymentId(paymentId) && !CardNumbers.looksLikeCardNumber(paymentId)) {
            "Id do pagamento fora do padrão"
        }
        require(amount.isPositive()) { "Valor do pagamento não positivo" }
        require(brand == null || BRAND.matches(brand)) { "Bandeira fora do padrão" }
        require(last4 == null || LAST4.matches(last4)) { "Últimos dígitos fora do padrão" }
        require(authorizationCode == null || isAuthorization(authorizationCode)) { "Autorização fora do padrão" }
    }

    companion object {
        private val BRAND = Regex("^[A-Z][A-Z ]{0,19}$")
        private val LAST4 = Regex("^[0-9]{4}$")
        private val AUTHORIZATION = Regex("^[A-Z0-9]{1,20}$")
        private const val MAX_AUTHORIZATION_DIGITS = 12

        /** A autorização do M3: até 20 letras maiúsculas e dígitos, com no máximo 12 dígitos. */
        fun isAuthorization(value: String): Boolean =
            AUTHORIZATION.matches(value) && value.count { it in '0'..'9' } <= MAX_AUTHORIZATION_DIGITS
    }
}

/** O tipo de uma [ProviderTransaction]: o Pix recebido ou a transação de cartão. */
enum class ProviderTransactionKind { PIX, CARD }

/**
 * Uma transação recebida do provedor (da porta [TransactionSource] ou do extrato CSV), normalizada para a conciliação
 * (D1 da E05 do M7); só entram as de valor positivo. [reference]: no [ProviderTransactionKind.PIX], o `endToEndId`;
 * no [ProviderTransactionKind.CARD], o id do pagamento no adquirente (Smart POS) ou o NSU (TEF), em maiúsculas, e nunca
 * com cara de número de cartão. [ourReference]: no Pix, o `txid` (pode faltar: Pix direto na chave); no Smart POS, o
 * `external_reference`. [terminal] e [authorization] vêm só do extrato, quando o formato os mapeia.
 */
data class ProviderTransaction(
    val kind: ProviderTransactionKind,
    val reference: String,
    val amount: Money,
    val occurredAt: Instant,
    val ourReference: String? = null,
    val terminal: String? = null,
    val authorization: String? = null,
) {
    init {
        require(isReference(kind, reference)) { "Referência da transação fora do padrão" }
        require(amount.isPositive()) { "Valor da transação não positivo" }
        require(ourReference == null || isOurReference(ourReference)) { "Referência nossa fora do padrão" }
        require(terminal == null || isTerminal(terminal)) { "Terminal fora do padrão" }
        require(authorization == null || isAuthorization(authorization)) { "Autorização fora do padrão" }
    }

    companion object {
        private val CARD_REFERENCE = Regex("^[A-Z0-9]{1,40}$")
        private val OUR_REFERENCE = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val TERMINAL = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val AUTHORIZATION = Regex("^[A-Z0-9]{1,20}$")

        /** A referência no formato do [kind]: o `endToEndId` no Pix; o id ou NSU em maiúsculas no cartão. */
        fun isReference(
            kind: ProviderTransactionKind,
            value: String,
        ): Boolean =
            when (kind) {
                ProviderTransactionKind.PIX -> PaymentIdentifiers.isEndToEndId(value)
                ProviderTransactionKind.CARD -> CARD_REFERENCE.matches(value) && !CardNumbers.looksLikeCardNumber(value)
            }

        fun isOurReference(value: String): Boolean =
            OUR_REFERENCE.matches(value) && !CardNumbers.looksLikeCardNumber(value)

        fun isTerminal(value: String): Boolean = TERMINAL.matches(value) && !CardNumbers.looksLikeCardNumber(value)

        fun isAuthorization(value: String): Boolean =
            AUTHORIZATION.matches(value) && !CardNumbers.looksLikeCardNumber(value)
    }
}

// ---- os provedores registrados

/**
 * Os provedores registrados, por código; código repetido impede o boot (D8 da E01 do M7). Os adaptadores integrados
 * ficam **sempre** registrados: a escolha por propriedade (`zeny.payments.pix-provider` e
 * `zeny.payments.card-provider`; vazia = capacidade desligada) vale só para as **operações novas** ([pix], [card]). A
 * consulta, a devolução e a conciliação de uma intenção vão pelo provedor dela ([refunds], [transactions]), para trocar
 * de provedor não abandonar as intenções pendentes do anterior (RF-PAG-06). O boot recusa uma escolha com código fora
 * do formato, sem adaptador ou sem a capacidade, e um Pix sem webhook (o `ITAU`) com o polling desligado.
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

    init {
        // Um PSP sem webhook (o ITAU, E09) só confirma pela consulta: sem o polling, a cobrança nunca seria paga.
        check(pix !is IntegratedPaymentProvider || pix.acceptsWebhook || properties.pix.pollingEnabled) {
            "zeny.payments.pix-provider=${pix?.code}: o provedor não recebe webhook e exige " +
                "zeny.payments.pix.polling-enabled=true"
        }
    }

    /** O provedor do código; desconhecido é erro de programação. */
    fun of(code: PaymentProviderCode): PaymentProvider =
        requireNotNull(byCode[code]) { "Provedor de pagamento desconhecido: $code" }

    val codes: Set<PaymentProviderCode> get() = byCode.keys

    /** O provedor escolhido para as cobranças Pix novas; `null` se nenhum. */
    fun pix(): PixChargeProvider? = pix

    /** O provedor escolhido para as operações novas de cartão no terminal; `null` se nenhum. */
    fun card(): TerminalProvider? = card

    /**
     * O terminal pelo provedor de [code] (o da intenção), escolhido ou não; `null` se ele não opera terminal. É por
     * onde o envio, a consulta e a conciliação de uma operação já criada vão, para trocar `card-provider` não
     * abandonar a pendente (RF-PAG-06).
     */
    fun terminals(code: PaymentProviderCode): TerminalProvider? = terminalsByCode[code]

    /**
     * A cobrança Pix pelo provedor de [code] (o da intenção), escolhido ou não; `null` se ele não cobra. É por onde o
     * pedido de uma intenção já criada vai, para trocar de provedor não abandoná-lo (RF-PAG-06).
     */
    fun pixCharges(code: PaymentProviderCode): PixChargeProvider? = pixByCode[code]

    /** A devolução pelo provedor de [code] (o da intenção), escolhido ou não; `null` se ele não devolve. */
    fun refunds(code: PaymentProviderCode): RefundProvider? = refundsByCode[code]

    /** As transações do provedor de [code], escolhido ou não; `null` se ele não as dá. */
    fun transactions(code: PaymentProviderCode): TransactionSource? = transactionsByCode[code]

    /** Os códigos registrados, por qualquer adaptador ou capacidade (para validar o provedor de um extrato). */
    val knownCodes: Set<PaymentProviderCode>
        get() = byCode.keys + pixByCode.keys + refundsByCode.keys + terminalsByCode.keys + transactionsByCode.keys

    /** Os códigos dos provedores que dão as transações de um período (a conciliação pela porta). */
    val transactionCodes: Set<PaymentProviderCode> get() = transactionsByCode.keys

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
