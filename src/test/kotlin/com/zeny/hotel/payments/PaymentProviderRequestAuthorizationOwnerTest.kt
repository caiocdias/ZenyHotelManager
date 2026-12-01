package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * O pedido ao provedor com dono pré-autorização (D4 da E23 do M7) pela entidade e pelo store: nasce sem intenção, a
 * gravação idempotente devolve o mesmo pedido, e a busca por pré-autorização e operação não mistura as duas operações
 * nem as pré-autorizações.
 */
@IntegrationTest
class PaymentProviderRequestAuthorizationOwnerTest(
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
) {
    private val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private val provider = PaymentProviderCode("FAKE_PSP")

    @Test
    fun `the authorization requests are born without intent and with the authorization`() {
        val authorization = CardAuthorizationId.new()

        val start =
            PaymentProviderRequest.terminalAuthorization(
                authorization,
                provider,
                PaymentIdentifiers.newServerReference(),
                now,
            )
        val cancel =
            PaymentProviderRequest.terminalAuthorizationCancel(
                authorization,
                provider,
                PaymentIdentifiers.newServerReference(),
                now,
            )

        start.operation shouldBe ProviderRequestOperation.START_TERMINAL_AUTHORIZATION
        cancel.operation shouldBe ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION
        listOf(start, cancel).forEach {
            it.cardAuthorizationId shouldBe authorization
            it.paymentIntentId.shouldBeNull()
            it.refundId.shouldBeNull()
        }
    }

    @Test
    fun `the store records once and finds by authorization and operation`() {
        val authorization = insertAuthorization()
        val other = insertAuthorization()
        val reference = PaymentIdentifiers.newServerReference()

        val first = record(PaymentProviderRequest.terminalAuthorization(authorization, provider, reference, now))
        val again = record(PaymentProviderRequest.terminalAuthorization(authorization, provider, reference, now))

        again.id shouldBe first.id
        first.cardAuthorizationId shouldBe authorization
        first.paymentIntentId.shouldBeNull()
        store.findByAuthorization(authorization, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION)?.id shouldBe
            first.id
        store.findByAuthorization(authorization, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION).shouldBeNull()
        store.findByAuthorization(other, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION).shouldBeNull()

        val cancel =
            record(
                PaymentProviderRequest.terminalAuthorizationCancel(
                    authorization,
                    provider,
                    PaymentIdentifiers.newServerReference(),
                    now,
                ),
            )
        store
            .findByAuthorization(authorization, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION)
            .shouldNotBeNull()
            .id shouldBe cancel.id
    }

    private fun record(request: PaymentProviderRequest): PaymentProviderRequest =
        checkNotNull(transactions.execute { store.recordIfAbsent(request) })

    private fun insertAuthorization(): CardAuthorizationId {
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 100.00, 'TEF', 'PENDING',
                    now() + interval '1 day', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        return CardAuthorizationId(id)
    }
}
