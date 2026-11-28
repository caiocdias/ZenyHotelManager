package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Executor

/**
 * Os terminais Smart POS para o cliente (D5 da E22 do M7): `GET /api/v1/card-terminals` lista os apelidos como objetos
 * `{terminal}`, sem o id do terminal no adquirente, para quem tem `billing.payments.receive`; sem a permissão, `403`;
 * com o provedor de cartão sem conexão, a lista vazia. No mesmo contexto dos testes do webhook do terminal.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class CardTerminalsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun receiver() =
        asUser(iam.createUserWith(TestGrant(definition(BillingPermissions.PAYMENTS_RECEIVE), ALL)).id.value)

    @Test
    fun `the configured terminals are listed as objects with the alias and never the remote id`(): Unit =
        with(billing) {
            iam.enableFakePsp()

            val response = call(GET, PATH, receiver())

            val body = response.expect(OK)
            body.values().map { it["terminal"].asString() } shouldBe listOf("POS-1", "POS_2")
            body.values().forEach { it.propertyNames().toList() shouldBe listOf("terminal") }
            val text = response.getContentAsString(Charsets.UTF_8)
            text shouldNotContain TerminalOperationTestSupport.TERMINAL
            text shouldNotContain TerminalOperationTestSupport.SECOND_TERMINAL
        }

    @Test
    fun `without billing payments receive the list is 403`(): Unit =
        with(billing) {
            iam.enableFakePsp()
            val reader =
                asUser(iam.createUserWith(TestGrant(definition(BillingPermissions.FOLIOS_READ), ALL)).id.value)

            call(GET, PATH, reader).problem(FORBIDDEN, "PERMISSION_DENIED")
        }

    @Test
    fun `without a card provider connection the list is empty`(): Unit =
        with(billing) {
            jdbc.resetFakePspSettings()

            call(GET, PATH, receiver()).expect(OK).values().toList() shouldBe emptyList()
        }

    private companion object {
        const val PATH = "/api/v1/card-terminals"
        const val OK = 200
        const val FORBIDDEN = 403
    }
}
