package com.zeny.hotel.reservations

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.CardTokenTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.LocalDate
import java.util.Optional
import java.util.UUID

/**
 * Ataque do testador da etapa ao token de cartão pela reserva (E20 do M7): o PAN com um separador da regra repetido
 * no token, pela API inteira (o `@NoCardNumber` do corpo e o domínio), e o prazo de expurgo dado pelo ouvinte do
 * cancelamento em nome do sistema, não do operador que cancelou. O contexto é o do `ReservationCardTokensApiTest`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
class ReservationCardTokenStageAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotelApi: HotelApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val billing = support.billing
    private val cards = CardTokenTestSupport(jdbc)
    private val today: LocalDate get() = hotelApi.currentBusinessDate()

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    fun `a card number in the token with a repeated separator is 400 CARD_NUMBER_NOT_ACCEPTED and nothing is stored`() {
        val reservation = reservation()
        val statuses =
            listOf("4111__1111__1111__1111", "4111..1111..1111..1111", "4111--1111--1111--1111").associateWith {
                register(reservation, body(it)).status
            }

        statuses shouldBe statuses.mapValues { 400 }
        cards.rows(owner(reservation)) shouldBe 0
    }

    @Test
    fun `the purge deadline given after a cancellation by an operator is recorded in the name of the system`() {
        val reservation = reservation()
        val created = billing.run { register(reservation, body()).expect(201) }
        val id = CardTokenId(UUID.fromString(created["id"].asString()))
        val operator = actorsOf(REGISTER, id).single()

        support.cancel(reservation).status shouldBe 200
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until { cards.purgeAfter(id) != null }

        (operator != null) shouldBe true
        actorsOf(SCHEDULE, id) shouldBe listOf(null)
    }

    private fun reservation(): UUID {
        val (type, _) = support.inventory.roomTypeWithRooms(1, today)
        val plan = support.plan(listOf(type))
        support.setPrices(plan.id, listOf(type), today, today.plusDays(PRICED_DAYS))
        val booking =
            support.created(
                support.booking(
                    support.guest(),
                    support.reservation(type, plan.id, today.plusDays(5), today.plusDays(7)),
                ),
            )
        return UUID.fromString(booking["reservations"][0]["id"].asString())
    }

    private fun owner(reservation: UUID) = CardTokenOwner(CardTokenOwnerType.RESERVATION, reservation)

    private fun body(token: String = cards.newToken()): Map<String, Any?> =
        mapOf(
            "token" to token,
            "brand" to "visa",
            "last4" to "4242",
            "holderName" to "Maria da Silva",
            "expiryMonth" to 12,
            "expiryYear" to 2030,
        )

    private fun register(
        reservation: UUID,
        body: Map<String, Any?>,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/reservations/$reservation/card-tokens",
            iam.asAdmin(),
            body,
            idempotencyKey = UuidV7.generate().toString(),
        )

    private fun actorsOf(
        action: String,
        id: CardTokenId,
    ): List<UUID?> =
        jdbc
            .sql("SELECT user_id FROM audit.audit_entry WHERE action = :action AND entity_id = :id")
            .param("action", action)
            .param("id", id.value.toString())
            .query { rs, _ -> Optional.ofNullable(rs.getObject(1, UUID::class.java)) }
            .list()
            .map { it.orElse(null) }

    private companion object {
        const val REGISTER = "payments.card-token.register"
        const val SCHEDULE = "payments.card-token.schedule-purge"
        const val PRICED_DAYS = 10L
        const val TIMEOUT_SECONDS = 30L
    }
}
