package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.application.ParsedStatement
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationItemView
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationRunView
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Apoio dos testes da conciliação (E05 do M7): intenções Pix confirmadas e vendas de cartão gravadas direto por SQL,
 * num dia passado e fechado (o hotel é único e a data operacional corrente é a do teste), e a execução pelo serviço.
 * Cada teste usa um dia só dele ([day]), para o que os outros gravaram não entrar na janela.
 */
class ReconciliationTestSupport(
    private val jdbc: JdbcClient,
    private val hotel: HotelApi,
    val service: ReconciliationService,
    val store: ReconciliationStore,
) {
    val zone get() = hotel.timezone()

    /** O dia local [daysBack] dias antes da data operacional: fechado e só do teste que o pediu. */
    fun day(daysBack: Int): LocalDate = hotel.currentBusinessDate().minusDays(daysBack.toLong())

    fun at(
        day: LocalDate,
        hour: Int,
        minute: Int,
    ): Instant = day.atTime(hour, minute).atZone(zone).toInstant()

    /** Um endToEndId válido e único. */
    fun newEndToEndId(): String =
        "E" + (1..8).map { ('0'..'9').random() }.joinToString("") +
            "20261201" + "1005" + (1..11).map { ('a'..'z').random() }.joinToString("")

    fun newNsu(): String = (1..14).map { ('A'..'Z').random() }.joinToString("")

    /** Uma intenção Pix confirmada em [at], com o [endToEndId]; devolve o id da intenção. */
    fun pix(
        endToEndId: String,
        amount: String,
        at: Instant,
        provider: String = FAKE_PSP,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, end_to_end_id, created_at, succeeded_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), :amount, :provider, 'SUCCEEDED',
                    :reference, :endToEndId, :created, :at, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("amount", BigDecimal(amount))
            .param("provider", provider)
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("endToEndId", endToEndId)
            .param("created", at.minusSeconds(60).atOffset(ZoneOffset.UTC))
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }

    private fun succeededIntent(
        provider: String,
        amount: String,
        at: Instant,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), :amount, :provider, 'SUCCEEDED',
                    :reference, :created, :at, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("amount", BigDecimal(amount))
            .param("provider", provider)
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("created", at.minusSeconds(60).atOffset(ZoneOffset.UTC))
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }

    /** Uma venda TEF `RECORDED` reportada em [at]; devolve o id da transação de cartão. */
    @Suppress("LongParameterList") // as colunas que variam
    fun tefSale(
        nsu: String,
        amount: String,
        at: Instant,
        terminal: String = "T-01",
        acquirer: String? = "STONE",
        authorization: String? = null,
    ): UUID {
        val intent = succeededIntent("TEF", amount, at)
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer, nsu,
                    authorization_code, amount, result, outcome, reported_at)
                VALUES (:id, :intent, 'TEF', 'SALE', 'CLIENT_REPORT', :terminal, :acquirer, :nsu, :authorization,
                    :amount, 'APPROVED', 'RECORDED', :at)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("terminal", terminal)
            .param("acquirer", acquirer, Types.VARCHAR)
            .param("nsu", nsu)
            .param("authorization", authorization, Types.VARCHAR)
            .param("amount", BigDecimal(amount))
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }

    /** Uma venda Smart POS `RECORDED` com o id do pagamento no adquirente [paymentId], achada em [at]. */
    fun smartPosSale(
        paymentId: String,
        amount: String,
        at: Instant,
        provider: String = FAKE_PSP,
    ): UUID {
        val intent = succeededIntent(provider, amount, at)
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer,
                    provider_payment_id, amount, result, outcome, reported_at)
                VALUES (:id, :intent, 'SMART_POS', 'SALE', 'PROVIDER', 'POS1', :provider, :payment, :amount,
                    'APPROVED', 'RECORDED', :at)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("provider", provider)
            .param("payment", paymentId)
            .param("amount", BigDecimal(amount))
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }

    fun pixTransaction(
        endToEndId: String,
        amount: String,
        at: Instant,
        txid: String? = null,
    ) = ProviderTransaction(ProviderTransactionKind.PIX, endToEndId, Money.of(amount), at, ourReference = txid)

    fun cardTransaction(
        reference: String,
        amount: String,
        at: Instant,
        terminal: String? = null,
    ) = ProviderTransaction(ProviderTransactionKind.CARD, reference, Money.of(amount), at, terminal = terminal)

    fun reconcile(
        request: ReconciliationRequest,
        transactions: List<ProviderTransaction>,
        source: ReconciliationSource =
            if (request.statementFormat == null) ReconciliationSource.PROVIDER else ReconciliationSource.STATEMENT,
    ): ReconciliationRunView =
        service.reconcile(UuidV7.generate(), request, ParsedStatement(transactions, 0), source, null)

    fun items(run: ReconciliationRunView): List<ReconciliationItemView> =
        generateSequence(store.divergentItems(run.id, null, PAGE)) { previous ->
            previous.takeIf { it.size == PAGE }?.let { store.divergentItems(run.id, it.last().id, PAGE) }
        }.flatten().toList()

    fun count(
        run: ReconciliationRunView,
        result: String,
    ): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.reconciliation_item WHERE run_id = :run AND result = :result")
            .param("run", run.id)
            .param("result", result)
            .query(Int::class.java)
            .single()

    companion object {
        const val FAKE_PSP = "FAKE_PSP"
        private const val PAGE = 100
    }
}
