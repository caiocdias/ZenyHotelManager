package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import java.time.Duration
import java.time.Instant

/**
 * O cartão TEF pela [PaymentsApi] (D2 e D3 da E03 do M7): iniciar a intenção, reportar o aprovado (`RECORDED`, a
 * intenção `SUCCEEDED` sem `providerReference`, um evento) e o recusado (`DECLINED`, a intenção `FAILED` com
 * `TEF_DECLINED`), a idempotência por terminal e NSU normalizados, os conflitos, o valor diferente e a leitura. O NSU e
 * a autorização nunca vão à trilha nem ao log.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@RecordApplicationEvents
class CardPaymentsTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = CardPaymentsTestSupport(payments, jdbc)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo
    @Autowired
    private lateinit var events: ApplicationEvents

    @Test
    fun `starting a card intent creates a pending TEF intent with the default validity`() {
        val before = Instant.now()

        val view = payments.startCardIntent(request())

        view.status shouldBe PaymentIntentStatus.PENDING
        view.mode shouldBe CardMode.TEF
        view.amount shouldBe Money.of(AMOUNT)
        val intent = payments.intent(view.intentId).shouldNotBeNull()
        intent.provider shouldBe PaymentProviderCode.TEF
        intent.status shouldBe PaymentIntentStatus.PENDING
        intent.providerReference.shouldBeNull()
        intent.expiresAt shouldBe view.expiresAt
        // A validade padrão (PT15M), de agora.
        view.expiresAt.isAfter(before.plus(Duration.ofMinutes(14))) shouldBe true
        view.expiresAt.isBefore(Instant.now().plus(Duration.ofMinutes(16))) shouldBe true
    }

    @Test
    fun `the validity of the intent is the one asked for, from 1 to 60 minutes`() {
        val view = payments.startCardIntent(request(expiresIn = Duration.ofMinutes(5)))

        view.expiresAt.isBefore(Instant.now().plus(Duration.ofMinutes(6))) shouldBe true
        listOf(Duration.ZERO, Duration.ofSeconds(59), Duration.ofMinutes(61)).forEach { invalid ->
            shouldThrow<InvalidInputException> { payments.startCardIntent(request(expiresIn = invalid)) }.code shouldBe
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        }
        shouldThrow<InvalidInputException> { payments.startCardIntent(request(amount = "0.00")) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_INTENT_INVALID
    }

    @Test
    fun `an approved report records the sale, confirms the intent without a reference and publishes one event`(
        output: CapturedOutput,
    ) {
        val intent = support.intent()
        val nsu = support.newNsu()
        val authorization = "AUTHZ" + support.newNsu().take(AUTH_TAIL)
        val logStart = output.all.length

        payments.reportCardResult(intent, support.approved(nsu = nsu, authorization = authorization)) shouldBe
            CardReportOutcome.RECORDED

        val summary = payments.intent(intent).shouldNotBeNull()
        summary.status shouldBe PaymentIntentStatus.SUCCEEDED
        summary.providerReference.shouldBeNull()
        summary.succeededAt.shouldNotBeNull()
        val transaction = payments.cardTransactions(intent).single()
        transaction.intentId shouldBe intent
        transaction.mode shouldBe CardMode.TEF
        transaction.kind shouldBe CardTransactionKind.SALE
        transaction.source shouldBe CardTransactionSource.CLIENT_REPORT
        transaction.terminalId shouldBe CardPaymentsTestSupport.TERMINAL
        transaction.acquirer shouldBe "STONE"
        transaction.nsu shouldBe nsu
        transaction.authorizationCode shouldBe authorization
        transaction.brand shouldBe "VISA"
        transaction.last4 shouldBe "1234"
        transaction.amount shouldBe Money.of(AMOUNT)
        transaction.result shouldBe CardResult.APPROVED
        transaction.outcome shouldBe CardReportOutcome.RECORDED
        transaction.declineCode.shouldBeNull()
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
        // A trilha existe e não leva o NSU nem a autorização; nem o log.
        val trail = trailOf(intent)
        trail shouldHaveSize 2
        trail.forEach {
            it shouldNotContain nsu
            it shouldNotContain authorization
        }
        output.all.substring(logStart) shouldNotContain nsu
        output.all.substring(logStart) shouldNotContain authorization
    }

    @Test
    fun `a declined report records the refusal and fails the intent with TEF_DECLINED`() {
        val intent = support.intent()

        payments.reportCardResult(intent, support.declined(nsu = support.newNsu(), code = "05")) shouldBe
            CardReportOutcome.DECLINED

        val summary = payments.intent(intent).shouldNotBeNull()
        summary.status shouldBe PaymentIntentStatus.FAILED
        failureCode(intent) shouldBe "TEF_DECLINED"
        val transaction = payments.cardTransactions(intent).single()
        transaction.result shouldBe CardResult.DECLINED
        transaction.outcome shouldBe CardReportOutcome.DECLINED
        transaction.declineCode shouldBe "05"
        failedEvents(intent) shouldBe 1
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 0
    }

    @Test
    fun `a declined report again, with or without NSU, is DECLINED with no new row and no new event`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.declined(nsu = nsu)) shouldBe CardReportOutcome.DECLINED

        payments.reportCardResult(intent, support.declined(nsu = nsu)) shouldBe CardReportOutcome.DECLINED
        payments.reportCardResult(intent, support.declined(nsu = null)) shouldBe CardReportOutcome.DECLINED
        payments.reportCardResult(intent, support.declined(nsu = support.newNsu())) shouldBe CardReportOutcome.DECLINED

        support.transactionCount(intent) shouldBe 1
        failedEvents(intent) shouldBe 1
    }

    @Test
    fun `a declined report without NSU is recorded and fails the intent`() {
        val intent = support.intent()

        payments.reportCardResult(intent, support.declined(nsu = null, code = null)) shouldBe
            CardReportOutcome.DECLINED

        payments
            .cardTransactions(intent)
            .single()
            .nsu
            .shouldBeNull()
        payments.intent(intent).shouldNotBeNull().status shouldBe PaymentIntentStatus.FAILED
    }

    @Test
    fun `the same approved report again gives the same result with no second event, even in another spelling`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.approved(nsu = nsu, brand = "VISA")) shouldBe
            CardReportOutcome.RECORDED

        payments.reportCardResult(intent, support.approved(nsu = nsu, brand = "VISA")) shouldBe
            CardReportOutcome.RECORDED
        // Maiúsculas e espaços nas pontas não distinguem o mesmo NSU, a mesma autorização nem a mesma bandeira.
        payments.reportCardResult(
            intent,
            support.approved(
                nsu = " ${nsu.lowercase()} ",
                authorization = " auth01 ",
                brand = " visa ",
                acquirer = "stone",
            ),
        ) shouldBe CardReportOutcome.RECORDED

        support.transactionCount(intent) shouldBe 1
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
        trailOf(intent) shouldHaveSize 2
    }

    @Test
    fun `the same terminal and NSU with other data is a conflict and writes nothing`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.approved(nsu = nsu, brand = "VISA"))

        conflictOf { payments.reportCardResult(intent, support.approved(nsu = nsu, brand = "MASTERCARD")) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT
        conflictOf { payments.reportCardResult(intent, support.approved(nsu = nsu, authorization = "OTHER")) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT
        conflictOf { payments.reportCardResult(intent, support.declined(nsu = nsu)) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT

        support.transactionCount(intent) shouldBe 1
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
    }

    @Test
    fun `the same terminal and NSU for another intent is a conflict, and the other intent stays pending`() {
        val first = support.intent()
        val second = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(first, support.approved(nsu = nsu))

        conflictOf { payments.reportCardResult(second, support.approved(nsu = nsu)) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT

        support.transactionCount(second) shouldBe 0
        payments.intent(second).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        support.publications(PaymentSucceeded::class.java, second) shouldBe 0
    }

    @Test
    fun `the same NSU in two terminals is two transactions and two payments`() {
        val first = support.intent()
        val second = support.intent()
        val nsu = support.newNsu()

        payments.reportCardResult(first, support.approved(nsu = nsu, terminal = "T-01")) shouldBe
            CardReportOutcome.RECORDED
        payments.reportCardResult(second, support.approved(nsu = nsu, terminal = "T-02")) shouldBe
            CardReportOutcome.RECORDED

        support.transactionCount(first) shouldBe 1
        support.transactionCount(second) shouldBe 1
        support.publications(PaymentSucceeded::class.java, first) shouldBe 1
        support.publications(PaymentSucceeded::class.java, second) shouldBe 1
    }

    @Test
    fun `a replay of a RECORDED report with another amount is a conflict, never an amount mismatch`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.approved(nsu = nsu)) shouldBe CardReportOutcome.RECORDED

        conflictOf { payments.reportCardResult(intent, support.approved(nsu = nsu, amount = "149.99")) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT

        support.transactionCount(intent) shouldBe 1
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
    }

    @Test
    fun `the same pair against another intent of another amount is a conflict, never an amount mismatch`() {
        val first = support.intent()
        val other = support.intent(amount = "80.00")
        val nsu = support.newNsu()
        payments.reportCardResult(first, support.approved(nsu = nsu))

        conflictOf { payments.reportCardResult(other, support.approved(nsu = nsu, amount = "80.00")) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT
        conflictOf { payments.reportCardResult(other, support.approved(nsu = nsu)) } shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT

        support.transactionCount(other) shouldBe 0
        payments.intent(other).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `the terminal is the same in lower and upper case`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.approved(nsu = nsu, terminal = "t-01")) shouldBe
            CardReportOutcome.RECORDED

        payments.reportCardResult(intent, support.approved(nsu = nsu, terminal = "T-01")) shouldBe
            CardReportOutcome.RECORDED

        payments.cardTransactions(intent).single().terminalId shouldBe "T-01"
        support.transactionCount(intent) shouldBe 1
    }

    @Test
    fun `the generic start refuses the TEF provider, which only startCardIntent opens`() {
        shouldThrow<IllegalArgumentException> {
            payments.start(
                NewPaymentIntent(
                    PaymentPurpose("test.payment"),
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(AMOUNT),
                    PaymentProviderCode.TEF,
                ),
            )
        }
    }

    @Test
    fun `an amount different from the intent is refused with CARD_AMOUNT_MISMATCH and nothing is written`() {
        val intent = support.intent()

        listOf("149.99", "150.01", "1.00").forEach { amount ->
            shouldThrow<BusinessRuleException> {
                payments.reportCardResult(intent, support.approved(amount = amount))
            }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH
        }
        shouldThrow<BusinessRuleException> {
            payments.reportCardResult(intent, support.declined(amount = "149.99"))
        }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH

        support.transactionCount(intent) shouldBe 0
        payments.intent(intent).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        payments.cardTransactions(intent).shouldBeEmpty()
    }

    @Test
    fun `the report of an unknown intent, or of an intent that is not TEF, is a programming error`() {
        val manual =
            payments
                .start(
                    NewPaymentIntent(
                        PaymentPurpose("test.payment"),
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of(AMOUNT),
                        PaymentProviderCode.MANUAL,
                    ),
                ).id

        shouldThrow<IllegalArgumentException> {
            payments.reportCardResult(PaymentIntentId(UuidV7.generate()), support.approved())
        }
        shouldThrow<IllegalArgumentException> { payments.reportCardResult(manual, support.approved()) }
        support.transactionCount(manual) shouldBe 0
    }

    @Test
    fun `the card transactions of an intent without any, or of an unknown one, are empty`() {
        payments.cardTransactions(support.intent()).shouldBeEmpty()
        payments.cardTransactions(PaymentIntentId(UuidV7.generate())).shouldBeEmpty()
    }

    private fun request(
        amount: String = AMOUNT,
        expiresIn: Duration? = null,
    ) = CardIntentRequest(
        PaymentPurpose("test.payment"),
        PaymentTarget("test.target", UuidV7.generate()),
        Money.of(amount),
        CardMode.TEF,
        expiresIn,
    )

    /** Os [PaymentFailed] publicados para a intenção (sem consumidor, o outbox não os guarda). */
    private fun failedEvents(intent: PaymentIntentId): Long =
        events.stream(PaymentFailed::class.java).filter { it.intentId == intent.value }.count()

    private fun conflictOf(call: () -> Unit) = shouldThrow<ConflictException> { call() }.code

    private fun failureCode(intent: PaymentIntentId): String? =
        jdbc
            .sql("SELECT failure_reason FROM payments.payment_intent WHERE id = :id")
            .param("id", intent.value)
            .query(String::class.java)
            .single()

    /** As entradas da trilha do reporte e da transação gravada por ele, como texto (retratos e ids). */
    private fun trailOf(intent: PaymentIntentId): List<String> =
        jdbc
            .sql(
                "SELECT concat(action, ' ', entity_type, ' ', CAST(before_state AS text), ' ', " +
                    "CAST(after_state AS text)) FROM audit.audit_entry " +
                    "WHERE action = 'payments.card.report' AND (CAST(after_state AS text) LIKE :intent " +
                    "OR entity_id = :id) ORDER BY occurred_at, id",
            ).param("intent", "%${intent.value}%")
            .param("id", intent.value.toString())
            .query(String::class.java)
            .list()
            .filterNotNull()

    private companion object {
        const val AUTH_TAIL = 6
    }
}
