package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.notifications.NotificationRecipients
import com.zeny.hotel.notifications.NotificationsApi
import com.zeny.hotel.notifications.NotificationsTypes
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.CardNumbers
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.reset
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * O alerta de falha no envio ao provedor (D6 da E14 do M7): um pedido que passa a `FAILED` notifica
 * (`notifications.integration-failure`) quem tem `payments.integration.manage`, e só depois do commit, com a operação,
 * o provedor e o código, sem referência nem dado pessoal. Se o `notifications` lança, o `FAILED` e a tentativa ficam
 * gravados e o log traz só a classe da exceção.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans que o teste usa
class PaymentRequestAlertsTest(
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val iam: IamTestSupport,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo lateinit
    @MockitoSpyBean
    private lateinit var notifications: NotificationsApi

    @AfterEach
    fun tearDown() {
        reset(notifications)
    }

    @Test
    fun `a FAILED request alerts the holders of payments integration manage, and nobody without it`() {
        val manager = user(PaymentsPermissions.INTEGRATION_MANAGE)
        val settingsOnly = user(PaymentsPermissions.SETTINGS_MANAGE)
        val (id, token) = claimedForWrite()

        recorder.failed(id, token, "VALIDATION", temporary = false, keepMark = true) shouldBe true

        val alert = alertsOf(manager).single()
        alert.first shouldBe TITLE
        alert.second shouldBe "Provedor PIX_TEST: criação da cobrança Pix — falhou (VALIDATION)"
        alert.second shouldNotContain checkNotNull(store.find(id)).idempotencyReference
        alertsOf(settingsOnly).shouldBeEmpty()
    }

    @Test
    fun `the alert names the refund and the local failure code`() {
        val manager = user(PaymentsPermissions.INTEGRATION_MANAGE)
        val refund = refunds.request(fixtures.succeeded("10.00").id, Money.of("4.00"))
        val id = requests.enqueueRefund(refund.id).id
        val now = Instant.now()
        val token = checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), HOMOLOGATION))

        recorder.failedLocally(id, token, "REQUEST_INVALID") shouldBe true

        alertsOf(manager).single().second shouldBe "Provedor PIX_TEST: devolução — falhou (REQUEST_INVALID)"
    }

    @Test
    fun `the alert goes out only after the commit, and a rolled back result alerts nobody`() {
        val manager = user(PaymentsPermissions.INTEGRATION_MANAGE)
        val (committed, committedToken) = claimedForWrite()

        transactions.executeWithoutResult {
            recorder.failed(committed, committedToken, "FORBIDDEN", temporary = false, keepMark = true)
            alertsOf(manager).shouldBeEmpty()
        }
        alertsOf(manager) shouldHaveSize 1

        val (rolledBack, rolledBackToken) = claimedForWrite()
        transactions.executeWithoutResult { status ->
            recorder.failed(rolledBack, rolledBackToken, "FORBIDDEN", temporary = false, keepMark = true)
            status.setRollbackOnly()
        }
        alertsOf(manager) shouldHaveSize 1
        checkNotNull(store.find(rolledBack)).status shouldBe ProviderRequestStatus.PENDING
    }

    @Test
    fun `a failure that is still retrying, a sent request and a release alert nobody`() {
        val manager = user(PaymentsPermissions.INTEGRATION_MANAGE)
        val (retrying, retryingToken) = claimedForWrite()
        recorder.failed(retrying, retryingToken, "UNAVAILABLE", temporary = true, keepMark = false) shouldBe true
        val (released, releasedToken) = claimedForWrite()
        recorder.released(released, releasedToken, clearMark = true) shouldBe true

        alertsOf(manager).shouldBeEmpty()
    }

    @Test
    fun `when the alert fails the FAILED and the attempt stay saved and the log has only the exception class`(
        output: CapturedOutput,
    ) {
        val manager = user(PaymentsPermissions.INTEGRATION_MANAGE)
        val (id, token) = claimedForWrite()
        doThrow(IllegalStateException("notificação indisponível SEGREDO-456"))
            .`when`(notifications)
            .notify(
                NotificationsTypes.INTEGRATION_FAILURE,
                TITLE,
                "Provedor PIX_TEST: criação da cobrança Pix — falhou (UNAUTHORIZED)",
                NotificationRecipients.withPermission(PaymentsPermissions.INTEGRATION_MANAGE),
            )

        recorder.failed(id, token, "UNAUTHORIZED", temporary = false, keepMark = true) shouldBe true

        val request = checkNotNull(store.find(id))
        request.status shouldBe ProviderRequestStatus.FAILED
        request.attempts shouldBe 1
        request.lastFailure shouldBe "UNAUTHORIZED"
        alertsOf(manager).shouldBeEmpty()
        val warn = output.all.lines().filter { "alerta do pedido" in it }
        warn shouldHaveSize 1
        warn.single() shouldContain "WARN"
        // O log passa por CardNumbers.mask: um UUIDv7 aleatório às vezes forma candidato a PAN (Luhn) e sai mascarado.
        warn.single() shouldContain CardNumbers.mask(id.toString())
        warn.single() shouldContain "CREATE_PIX_CHARGE"
        warn.single() shouldContain "IllegalStateException"
        warn.single() shouldNotContain "SEGREDO"
        warn.single() shouldNotContain request.idempotencyReference
    }

    private fun user(permission: PermissionCode): TestUser =
        iam.createUserWith(TestGrant(PaymentsPermissions.permissions.single { it.code == permission }, ALL))

    /** Os alertas de falha de integração do [user]: título e texto, na ordem de criação. */
    private fun alertsOf(user: TestUser): List<Pair<String, String>> =
        jdbc
            .sql(
                "SELECT title, body FROM notifications.notification " +
                    "WHERE type = 'notifications.integration-failure' AND recipient_id = :user ORDER BY id",
            ).param("user", user.id.value)
            .query { rs, _ -> rs.getString("title") to rs.getString("body") }
            .list()

    private fun claimedForWrite(): Pair<UUID, UUID> {
        val id = requests.enqueueCharge(fixtures.pending("10.00").id).id
        val now = Instant.now()
        return id to checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), HOMOLOGATION))
    }

    private companion object {
        const val TITLE = "Falha no envio ao provedor de pagamento"
        val HOMOLOGATION = PaymentProviderEnvironment.HOMOLOGATION
    }
}
