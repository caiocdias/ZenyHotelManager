package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.reset
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID

/**
 * O job `payments-tef-expiry` isola cada pré-autorização (E19 do M7): a exceção na expiração de uma não impede a das
 * outras. A mesma configuração do `TefExpiryJobTest` (o espião no [PaymentIntentService]), o mesmo contexto.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardAuthorizationExpiryIsolationTest(
    @Autowired private val job: TefExpiryJob,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo lateinit
    @MockitoSpyBean
    private lateinit var expirations: PaymentIntentService

    @AfterEach
    fun tearDown() {
        reset(expirations)
    }

    @Test
    fun `an exception on one authorization does not stop the others`() {
        val broken = support.start(expiresIn = Duration.ofMinutes(1))
        val healthy = support.start(expiresIn = Duration.ofMinutes(1))
        clock.ahead(Duration.ofMinutes(2)) {
            // Só as deste teste: as vencidas de outros testes no banco compartilhado vêm antes na fila do lote.
            parkOthers(listOf(broken, healthy))
            doThrow(IllegalStateException("falha de teste")).`when`(expirations).expireCardAuthorization(broken)

            job.run()

            support.statusOf(broken) shouldBe "PENDING"
            support.statusOf(healthy) shouldBe "EXPIRED"
        }
    }

    private fun parkOthers(mine: List<CardAuthorizationId>) {
        jdbc
            .sql("SELECT id FROM payments.card_authorization WHERE status = 'PENDING' AND report_expires_at <= :now")
            .param("now", clock.instant().atOffset(ZoneOffset.UTC))
            .query(UUID::class.java)
            .list()
            .filterNotNull()
            .map(::CardAuthorizationId)
            .filter { it !in mine }
            .forEach { expirations.expireCardAuthorization(it) }
    }
}
