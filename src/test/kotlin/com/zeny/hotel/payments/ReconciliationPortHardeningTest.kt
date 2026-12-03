package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource

/**
 * Ataque do testador à leitura pela porta (D2 da E05 do M7): um id de pagamento do Smart POS com 13 dígitos ou mais
 * que não é número de cartão passa na porta (`^[A-Z0-9]{1,40}$`), mas o `CHECK` do item exige menos de 13 dígitos na
 * referência de cartão. A execução tem de responder `201` (D7 literal) ou `502` sem nada gravado (leitura fora do
 * formato, D2), nunca `500`. Mesmas anotações do `ReconciliationApiTest`, para dividir o contexto.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.reconciliation.read-deadline=PT5S"])
@Suppress("LongParameterList") // os beans do apoio
class ReconciliationPortHardeningTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) : FakePspIntegrationTest() {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)
    private val harness = FakePspTransactionHarness()

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a Smart POS payment id with 13 digits that is not a card number is 201 or 502, never 500`(): Unit =
        with(iam) {
            val day = support.day(394)
            harness.stubPixPage(0, 1, emptyList())
            harness.stubCardPage(
                0,
                1,
                listOf(
                    FakePspTransactionHarness.cardItem(
                        "1234567890123",
                        "approved",
                        "25.00",
                        support.at(day, 15, 0).toString(),
                    ),
                ),
            )
            enableFakePsp()
            val manager =
                createUserWith(
                    TestGrant(
                        PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE },
                        PermissionScope.ALL,
                    ),
                ).id.value
            val before = runCount()

            val body = mapOf("provider" to "FAKE_PSP", "from" to "$day", "to" to "$day")
            val response = call(POST, PATH, asUser(manager), body)

            withClue(response.getContentAsString(Charsets.UTF_8)) {
                response.status shouldBeIn listOf(CREATED, BAD_GATEWAY)
            }
            if (response.status == BAD_GATEWAY) {
                response.problem(BAD_GATEWAY, "RECONCILIATION_SOURCE_FAILED")
                runCount() shouldBe before
            }
        }

    private fun runCount(): Long =
        jdbc.sql("SELECT count(*) FROM payments.reconciliation_run").query(Long::class.java).single()

    private companion object {
        const val PATH = "/api/v1/payments/reconciliations"
        const val CREATED = 201
        const val BAD_GATEWAY = 502
    }
}
