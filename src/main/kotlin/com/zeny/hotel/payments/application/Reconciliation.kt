package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** De onde vieram as transações do provedor de uma execução da conciliação (D2 e D3 da E05 do M7). */
enum class ReconciliationSource {
    /** A consulta por período pela porta `TransactionSource`. */
    PROVIDER,

    /** O extrato CSV enviado por quem opera. */
    STATEMENT,
}

/**
 * O resultado de um item da conciliação (D6 da E05 do M7). A lista pode crescer.
 */
enum class ReconciliationResult {
    /** Chave e valor iguais nos dois lados. */
    MATCHED,

    /** Chave igual, valor diferente. */
    AMOUNT_MISMATCH,

    /** Pagamento nosso, de provedor integrado, sem transação do provedor. */
    PAYMENT_WITHOUT_TRANSACTION,

    /** Transação do provedor sem pagamento nosso (inclui o Pix sem txid e o Pix pago de intenção vencida ou segura). */
    TRANSACTION_WITHOUT_PAYMENT,

    /** Venda TEF reportada pelo cliente e sem transação correspondente no extrato do adquirente. */
    TEF_UNVERIFIED_UNMATCHED,
}

/**
 * A chave estável e versionada de uma divergência (D7 da E05 do M7): a mesma divergência achada de novo numa execução
 * posterior tem a mesma chave e, por ela, já aparece resolvida. Do nosso lado: `v1:<result>:<id da intenção ou da
 * transação de cartão>`; do lado do provedor: `v1:<result>:<provider>:<acquirer ou ->:<kind>:<reference>:<data local
 * de occurred_at no fuso do hotel>` (o mesmo NSU em dois adquirentes, ou em duas datas, são divergências diferentes).
 * Mudar o formato exige outra versão (`v2`): a `v1` continua valendo para o que já está gravado.
 */
object DivergenceKey {
    private const val VERSION = "v1"

    /** A chave de uma divergência do nosso lado, pelo id da intenção (Pix) ou da transação de cartão. */
    fun ofRecorded(
        result: ReconciliationResult,
        id: UUID,
    ): String = "$VERSION:${result.name}:$id"

    /** A chave de uma divergência do lado do provedor; [occurredAt] vira a data local em [zone]. */
    @Suppress("LongParameterList") // as partes da chave
    fun ofProvider(
        result: ReconciliationResult,
        provider: PaymentProviderCode,
        acquirer: String?,
        kind: ProviderTransactionKind,
        reference: String,
        occurredAt: Instant,
        zone: ZoneId,
    ): String =
        "$VERSION:${result.name}:${provider.value}:${acquirer ?: "-"}:${kind.name}:$reference:" +
            occurredAt.atZone(zone).toLocalDate()
}

/** A resolução (ciência com motivo) de uma divergência, como a conciliação a mostra (D9 da E05 do M7). */
data class ReconciliationResolutionView(
    val id: UUID,
    val itemId: UUID,
    val reason: String,
    val resolvedBy: UUID,
    val resolvedAt: Instant,
)

/** Uma execução da conciliação, com as contagens (D7 da E05 do M7). */
data class ReconciliationRunView(
    val id: UUID,
    val provider: PaymentProviderCode,
    val acquirer: String?,
    val source: ReconciliationSource,
    val from: LocalDate,
    val to: LocalDate,
    val windowStart: Instant,
    val windowEnd: Instant,
    val transactionCount: Int,
    val outOfScopeCount: Int,
    val matchedCount: Int,
    val divergenceCount: Int,
    val executedAt: Instant,
)

/**
 * Um item da conciliação como está gravado (D7 da E05 do M7), com a resolução se a divergência já foi resolvida. O
 * lado do provedor ([providerReference], [providerOurReference], [providerAmount], [providerOccurredAt]) e o nosso
 * ([intentId], [cardTransactionId], [recordedAmount], [recordedAt]) são nulos quando o item é só de um lado.
 */
@Suppress("LongParameterList") // as colunas do item
data class ReconciliationItemView(
    val id: UUID,
    val result: ReconciliationResult,
    val divergenceKey: String?,
    val intentId: UUID?,
    val cardTransactionId: UUID?,
    val transactionKind: ProviderTransactionKind,
    val providerReference: String?,
    val providerOurReference: String?,
    val providerAmount: Money?,
    val providerOccurredAt: Instant?,
    val recordedAmount: Money?,
    val recordedAt: Instant?,
    val resolution: ReconciliationResolutionView?,
) {
    override fun toString(): String = "ReconciliationItemView(id=$id, result=$result)"
}

/** O que se concilia: o provedor, o período local inclusivo e, no TEF, o adquirente (D4 da E05 do M7). */
data class ReconciliationRequest(
    val provider: PaymentProviderCode,
    val acquirer: String?,
    val from: LocalDate,
    val to: LocalDate,
    val includeUnassigned: Boolean = false,
    val statementFormat: String? = null,
)

/**
 * As janelas da execução (D4 da E05 do M7): a estrita (`[from 00:00, to+1 00:00)` no fuso do hotel), a que cada item
 * pertence, e a estendida pela tolerância de borda, onde se buscam os dois lados.
 */
data class ReconciliationWindow(
    val strictStart: Instant,
    val strictEnd: Instant,
    val extendedStart: Instant,
    val extendedEnd: Instant,
    val zone: ZoneId,
)

/**
 * Um pagamento nosso candidato à conciliação (D5 da E05 do M7): a intenção `SUCCEEDED` do Pix ou a transação de cartão
 * `RECORDED`. [key] é o endToEndId (Pix), o id do pagamento no adquirente (Smart POS) ou o NSU (TEF); [recordedAt] é o
 * instante da confirmação ou do reporte; [terminal] e [authorization] desempatam o TEF.
 */
@Suppress("LongParameterList") // as colunas do candidato
data class RecordedPayment(
    val kind: ProviderTransactionKind,
    val key: String,
    val intentId: UUID,
    val cardTransactionId: UUID?,
    val amount: Money,
    val recordedAt: Instant,
    val terminal: String?,
    val authorization: String?,
    val tef: Boolean,
    val acquirerAssigned: Boolean,
    val alreadyReconciled: Boolean,
) {
    override fun toString(): String = "RecordedPayment(kind=$kind, intentId=$intentId)"
}

/** Um item a gravar: o resultado e os dois lados (o do provedor e o nosso), nulos quando faltam (D7). */
data class ReconciliationItemDraft(
    val id: UUID,
    val result: ReconciliationResult,
    val divergenceKey: String?,
    val kind: ProviderTransactionKind,
    val recorded: RecordedPayment?,
    val provider: ProviderTransaction?,
)

/** O que se grava de uma execução (D7 da E05 do M7). */
@Suppress("LongParameterList") // as colunas da execução
data class ReconciliationRunDraft(
    val id: UUID,
    val request: ReconciliationRequest,
    val source: ReconciliationSource,
    val window: ReconciliationWindow,
    val transactionCount: Int,
    val outOfScopeCount: Int,
    val matchedCount: Int,
    val divergenceCount: Int,
    val executedAt: Instant,
    val executedBy: UserId?,
)

/**
 * A persistência da conciliação (D7 da E05 do M7), na transação corrente. Execução, itens e resoluções só recebem
 * `INSERT` (*append-only*, RN-03). As listas vão da mais nova à mais antiga (UUIDv7), por cursor.
 */
interface ReconciliationStore {
    /** Os pagamentos nossos do provedor [provider] (e do [acquirer], no TEF) confirmados em `[from, to)`. */
    fun candidates(
        provider: PaymentProviderCode,
        acquirer: String?,
        from: Instant,
        to: Instant,
    ): List<RecordedPayment>

    fun add(
        run: ReconciliationRunDraft,
        items: List<ReconciliationItemDraft>,
    )

    fun run(runId: UUID): ReconciliationRunView?

    fun runs(
        after: UUID?,
        limit: Int,
    ): List<ReconciliationRunView>

    /** Os itens divergentes (qualquer resultado menos `MATCHED`) da execução, com a resolução se houver. */
    fun divergentItems(
        runId: UUID,
        after: UUID?,
        limit: Int,
    ): List<ReconciliationItemView>

    fun item(itemId: UUID): ReconciliationItemView?

    /** A execução a que o item [itemId] pertence (a prova da E29 confere a porta); `null` se o item não existe. */
    fun runOfItem(itemId: UUID): ReconciliationRunView?

    /**
     * Todos os itens da execução [runId] cuja nossa referência do provedor (o `txid`, a `external_reference`) é
     * [ourReference], de qualquer resultado e sem paginação: a referência é única por intenção (E29 do M7).
     */
    fun itemsByOurReference(
        runId: UUID,
        ourReference: String,
    ): List<ReconciliationItemView>

    /** A última data conciliada pelo job (execução pela porta de um dia, sem usuário) do provedor. */
    fun lastJobDate(provider: PaymentProviderCode): LocalDate?

    /**
     * Grava a resolução da divergência do item [itemId], pela `divergence_key` dele. Item sem chave (`MATCHED`):
     * `IllegalArgumentException`; chave já resolvida (índice único, inclusive na corrida): `DuplicateKeyException`.
     */
    fun addResolution(
        id: UUID,
        itemId: UUID,
        reason: String,
        resolvedBy: UserId,
        resolvedAt: Instant,
    ): ReconciliationResolutionView
}

/** O classificador puro da conciliação (D4 a D6 da E05 do M7): sem banco, sem relógio. */
internal object ReconciliationClassifier {
    private data class Pair(
        val recorded: RecordedPayment,
        val provider: ProviderTransaction,
    )

    fun classify(
        recorded: List<RecordedPayment>,
        provided: List<ProviderTransaction>,
        request: ReconciliationRequest,
        window: ReconciliationWindow,
    ): List<ReconciliationItemDraft> {
        val inExtended = provided.filter { it.occurredAt >= window.extendedStart && it.occurredAt < window.extendedEnd }
        val pairs = pairUp(recorded, inExtended)
        val pairedRecorded = pairs.map { it.recorded }.toSet()
        val pairedProvided = pairs.map { it.provider }.toSet()
        val items = mutableListOf<ReconciliationItemDraft>()
        // O par pertence à janela do nosso lado: um Pix confirmado às 23:58 e visto pelo provedor às 00:01 casa só na
        // execução do dia dele, sem MATCHED em dobro no dia seguinte.
        pairs.filter { inStrict(it.recorded.recordedAt, window) }.forEach {
            items += paired(it)
        }
        recorded
            .filter { it !in pairedRecorded && inStrict(it.recordedAt, window) }
            .forEach { unmatchedRecorded(it, request)?.let(items::add) }
        inExtended
            .filter { it !in pairedProvided && inStrict(it.occurredAt, window) }
            .forEach { items += unmatchedProvided(it, request, window) }
        return items
    }

    private fun inStrict(
        instant: Instant,
        window: ReconciliationWindow,
    ) = instant >= window.strictStart && instant < window.strictEnd

    private fun paired(pair: Pair): ReconciliationItemDraft {
        val matched = pair.recorded.amount == pair.provider.amount
        val result = if (matched) ReconciliationResult.MATCHED else ReconciliationResult.AMOUNT_MISMATCH
        val key = if (matched) null else DivergenceKey.ofRecorded(result, ownId(pair.recorded))
        return ReconciliationItemDraft(UuidV7.generate(), result, key, pair.recorded.kind, pair.recorded, pair.provider)
    }

    private fun unmatchedRecorded(
        payment: RecordedPayment,
        request: ReconciliationRequest,
    ): ReconciliationItemDraft? {
        val result =
            if (payment.tef) {
                // Já conferida numa execução anterior, ou sem adquirente sem o pedido: não é divergência.
                if (payment.alreadyReconciled || !(payment.acquirerAssigned || request.includeUnassigned)) return null
                ReconciliationResult.TEF_UNVERIFIED_UNMATCHED
            } else {
                ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION
            }
        return ReconciliationItemDraft(
            UuidV7.generate(),
            result,
            DivergenceKey.ofRecorded(result, ownId(payment)),
            payment.kind,
            payment,
            null,
        )
    }

    private fun unmatchedProvided(
        transaction: ProviderTransaction,
        request: ReconciliationRequest,
        window: ReconciliationWindow,
    ): ReconciliationItemDraft {
        val result = ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT
        val key =
            DivergenceKey.ofProvider(
                result,
                request.provider,
                request.acquirer,
                transaction.kind,
                transaction.reference,
                transaction.occurredAt,
                window.zone,
            )
        return ReconciliationItemDraft(UuidV7.generate(), result, key, transaction.kind, null, transaction)
    }

    private fun ownId(payment: RecordedPayment): UUID = payment.cardTransactionId ?: payment.intentId

    /**
     * Casa pela chave; uma chave com mais de um candidato de qualquer lado só casa se o terminal (e depois a
     * autorização)
     * do extrato deixa exatamente um par, nos dois sentidos. Ambíguo: ninguém casa (falha fechada).
     */
    private fun pairUp(
        recorded: List<RecordedPayment>,
        provided: List<ProviderTransaction>,
    ): List<Pair> {
        val ours = recorded.groupBy { it.kind to it.key }
        val result = mutableListOf<Pair>()
        provided.groupBy { it.kind to it.reference }.forEach { (key, theirs) ->
            val mine = ours[key] ?: return@forEach
            if (mine.size == 1 && theirs.size == 1) {
                result += Pair(mine.single(), theirs.single())
                return@forEach
            }
            val candidates = theirs.associateWith { narrow(it, mine) }
            candidates.forEach { (transaction, options) ->
                val only = options.singleOrNull() ?: return@forEach
                val claimers = theirs.filter { only in candidates.getValue(it) }
                if (claimers.size == 1) result += Pair(only, transaction)
            }
        }
        return result
    }

    private fun narrow(
        transaction: ProviderTransaction,
        options: List<RecordedPayment>,
    ): List<RecordedPayment> {
        var narrowed = options
        if (transaction.terminal != null) {
            narrowed = narrowed.filter { it.terminal.equals(transaction.terminal, ignoreCase = true) }
        }
        if (narrowed.size > 1 && transaction.authorization != null) {
            narrowed = narrowed.filter { it.authorization.equals(transaction.authorization, ignoreCase = true) }
        }
        return narrowed
    }
}
