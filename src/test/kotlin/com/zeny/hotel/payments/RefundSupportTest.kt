package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * `PaymentsApi.refundSupport` (D5 da E03 do M7): se o `payments` devolve um recebimento pelo provedor da intenção. Pix
 * confirmado com `endToEndId` e o provedor com conexão: `SUPPORTED`; com o provedor desligado ou sem credencial:
 * `PROVIDER_NOT_CONFIGURED`; o TEF confirmado é `SUPPORTED` (E25, `PROVIDER_NOT_CONFIGURED` com o TEF desligado) e o
 * não confirmado, o `MANUAL`, o Pix sem `endToEndId` e a intenção não confirmada: `NOT_SUPPORTED`.
 * Não grava nada (nenhuma devolução, cadência, pedido nem trilha).
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans da leitura e do apoio
class RefundSupportTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    private val cards = CardPaymentsTestSupport(payments, jdbc)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a confirmed pix of a provider with a connection is supported`() {
        payments.refundSupport(fakePspIntent(PaymentIntentStatus.SUCCEEDED)) shouldBe RefundSupport.SUPPORTED
    }

    @Test
    fun `a confirmed pix of a provider turned off or without credential is provider not configured`() {
        val intent = fakePspIntent(PaymentIntentStatus.SUCCEEDED)

        assertSoftly {
            withClue("desligado, com credencial") {
                jdbc.sql("UPDATE payments.provider_settings SET enabled = FALSE WHERE code = 'FAKE_PSP'").update()
                payments.refundSupport(intent) shouldBe RefundSupport.PROVIDER_NOT_CONFIGURED
            }
            withClue("sem credencial") {
                jdbc.resetFakePspSettings()
                payments.refundSupport(intent) shouldBe RefundSupport.PROVIDER_NOT_CONFIGURED
            }
        }
    }

    @Test
    fun `a card received on the TEF terminal is supported, and provider not configured with the TEF switched off`() {
        val intent = cards.intent()
        payments.reportCardResult(intent, cards.approved()) shouldBe CardReportOutcome.RECORDED

        assertSoftly {
            payments.refundSupport(intent) shouldBe RefundSupport.SUPPORTED
            properties.withTef(false) { payments.refundSupport(intent) } shouldBe RefundSupport.PROVIDER_NOT_CONFIGURED
        }
    }

    @Test
    fun `a TEF card not confirmed is not supported`() {
        val intent = cards.intent()

        payments.refundSupport(intent) shouldBe RefundSupport.NOT_SUPPORTED
    }

    @Test
    fun `a terminal card intent without a terminal operation is not supported`() {
        // A venda que a verificação pela consulta grava (E18): a intenção do provedor de cartão confirmada sem
        // endToEndId, com a transação de cartão SMART_POS do provedor.
        val intent = fakePspIntent(PaymentIntentStatus.SUCCEEDED, endToEndId = null)
        jdbc
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer,
                    amount, result, outcome, provider_payment_id, reported_at)
                VALUES (:id, :intent, 'SMART_POS', 'SALE', 'PROVIDER', 'POS-1', 'FAKE_PSP', 150.00, 'APPROVED',
                    'RECORDED', :payment, now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("intent", intent.value)
            .param(
                "payment",
                "PAY" +
                    UuidV7
                        .generate()
                        .toString()
                        .replace("-", "")
                        .uppercase()
                        .take(20),
            ).update() shouldBe 1

        payments.refundSupport(intent) shouldBe RefundSupport.NOT_SUPPORTED
    }

    @Test
    fun `a manual payment is not supported`() {
        val manual =
            checkNotNull(
                transactions.execute {
                    payments
                        .start(
                            NewPaymentIntent(
                                PaymentIntentFixtures.PURPOSE,
                                PaymentTarget("test.target", UuidV7.generate()),
                                Money.of("150.00"),
                                PaymentProviderCode.MANUAL,
                                "AUT1",
                            ),
                        ).id
                },
            )

        payments.refundSupport(manual) shouldBe RefundSupport.NOT_SUPPORTED
    }

    @Test
    fun `a pix that is not a received payment is not supported`() {
        assertSoftly {
            withClue("confirmada sem endToEndId") {
                payments.refundSupport(fakePspIntent(PaymentIntentStatus.SUCCEEDED, endToEndId = null)) shouldBe
                    RefundSupport.NOT_SUPPORTED
            }
            withClue("pendente") {
                payments.refundSupport(fakePspIntent(PaymentIntentStatus.PENDING)) shouldBe RefundSupport.NOT_SUPPORTED
            }
            withClue("recusada") {
                payments.refundSupport(fakePspIntent(PaymentIntentStatus.FAILED)) shouldBe RefundSupport.NOT_SUPPORTED
            }
        }
    }

    @Test
    fun `an unknown intent is a programming error`() {
        shouldThrow<IllegalArgumentException> { payments.refundSupport(PaymentIntentId(UuidV7.generate())) }
    }

    @Test
    fun `asking records nothing`() {
        val intent = fakePspIntent(PaymentIntentStatus.SUCCEEDED)
        val before = rows()

        payments.refundSupport(intent)

        rows() shouldBe before
    }

    private fun rows(): List<Int> =
        listOf("payments.refund", "payments.refund_check", "payments.provider_request", "audit.audit_entry").map {
            jdbc.sql("SELECT count(*) FROM $it").query(Int::class.java).single()
        }

    private fun fakePspIntent(
        status: PaymentIntentStatus,
        endToEndId: String? = PaymentIntentFixtures.endToEndId(),
    ): PaymentIntentId =
        checkNotNull(
            transactions.execute {
                val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
                val created =
                    PaymentIntent.start(
                        PaymentIntentFixtures.PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of("150.00"),
                        FAKE_PSP,
                        null,
                        now,
                        now + Duration.ofDays(1),
                    )
                val reference = PaymentIdentifiers.newServerReference()
                created.markPending(reference)
                when (status) {
                    PaymentIntentStatus.PENDING -> Unit
                    PaymentIntentStatus.SUCCEEDED -> created.markSucceeded(reference, now, endToEndId)
                    PaymentIntentStatus.FAILED -> created.markFailed("PROVIDER_REJECTED", now)
                    PaymentIntentStatus.EXPIRED -> created.expire(now)
                }
                intents.add(created)
                intents.flush()
                created.id
            },
        )
}
