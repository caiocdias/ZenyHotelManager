package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.DomainException
import com.zeny.hotel.shared.ErrorKind
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

/**
 * A autorização do `retry` e do `dismiss` dos pedidos ao provedor (E14 do M7), atacada pelo testador: a outra permissão
 * do módulo (`payments.settings.manage`), mesmo no escopo `ALL`, e a `payments.integration.manage` num escopo que o
 * catálogo não aceita (`OWN`, recusado já na concessão) não reenviam nem encerram: `PERMISSION_DENIED`, sem efeito e
 * sem trilha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class PaymentRequestsAuthorizationTest(
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val iam: IamTestSupport,
    @Autowired jdbc: JdbcClient,
    @Autowired intents: PaymentIntentStore,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Test
    fun `retry and dismiss refuse the settings permission of payments, without effect nor trail`() {
        val settingsAdmin = iam.createUserWith(TestGrant(permission(PaymentsPermissions.SETTINGS_MANAGE), ALL)).id

        assertDenied(settingsAdmin)
    }

    @Test
    fun `integration manage cannot be granted in the OWN scope, so retry and dismiss have no partial scope`() {
        val grant = TestGrant(permission(PaymentsPermissions.INTEGRATION_MANAGE), PermissionScope.OWN)

        shouldThrow<IllegalArgumentException> { iam.createUserWith(grant) }
    }

    private fun assertDenied(user: UserId) {
        val request = failedRequest()
        listOf<Pair<String, (UUID) -> Unit>>(
            "retry" to { requests.retry(it) },
            "dismiss" to { requests.dismiss(it) },
        ).forEach { (name, action) ->
            withClue(name) {
                val error = actingAs(user) { shouldThrow<DomainException> { action(request) } }
                error.kind shouldBe ErrorKind.PERMISSION_DENIED
                error.code.value shouldBe "PERMISSION_DENIED"
            }
        }
        val row = checkNotNull(store.find(request))
        row.status shouldBe ProviderRequestStatus.FAILED
        row.inFlight shouldBe true
        row.lastFailure shouldBe "VALIDATION"
        fixtures.trail("payments.request.retry", request).shouldBeEmpty()
        fixtures.trail("payments.request.dismiss", request).shouldBeEmpty()
    }

    private fun failedRequest(): UUID {
        val id = requests.enqueueCharge(fixtures.pending("10.00").id).id
        val now = fixtures.now()
        checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), PaymentProviderEnvironment.HOMOLOGATION))
        transactions.executeWithoutResult {
            val request = checkNotNull(store.findForUpdate(id))
            request.recordFailure("VALIDATION", keepMark = true, temporary = false, now, PaymentRetryPolicy())
            store.save(request)
        }
        return id
    }

    private fun permission(code: PermissionCode) = PaymentsPermissions.permissions.single { it.code == code }

    private fun <T> actingAs(
        user: UserId,
        block: () -> T,
    ): T {
        val jwt =
            Jwt
                .withTokenValue("token")
                .header("alg", "none")
                .subject(user.toString())
                .claim("sid", UuidV7.generate().toString())
                .build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
        try {
            return block()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private companion object {
        val ALL = PermissionScope.ALL
    }
}
