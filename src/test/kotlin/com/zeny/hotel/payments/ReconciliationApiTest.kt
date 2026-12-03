package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.RoleTemplate
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeSortedDescending
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.time.LocalDate
import java.util.UUID

/**
 * A API da conciliação (D9 da E05 do M7): a execução pela porta e pelo extrato CSV (`201` com as contagens), os erros
 * com código estável (`400`, `422`, `502` sem nada gravado), a lista e os itens por cursor, e a permissão
 * `payments.reconciliation.manage` em todos os seis endpoints.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.reconciliation.read-deadline=PT5S"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class ReconciliationApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) : FakePspIntegrationTest() {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)
    private val harness = FakePspTransactionHarness()
    private val today get() = hotel.currentBusinessDate()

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
    fun `a run by the port answers 201 with the counts and is read by id, by the list and by its items`(): Unit =
        with(iam) {
            val day = support.day(300)
            val matched = support.newEndToEndId()
            val unknown = support.newEndToEndId()
            support.pix(matched, "150.00", support.at(day, 13, 5))
            harness.stubPixPage(
                0,
                1,
                listOf(
                    FakePspTransactionHarness.pixItem(matched, "150.00", support.at(day, 13, 5).toString()),
                    FakePspTransactionHarness.pixItem(unknown, "20.00", support.at(day, 13, 15).toString()),
                ),
            )
            harness.stubCardPage(0, 0, emptyList())
            enableFakePsp()
            val manager = manager()

            val run =
                call(POST, PATH, asUser(manager), mapOf("provider" to "FAKE_PSP", "from" to "$day", "to" to "$day"))
                    .expectStatus(CREATED)
                    .shouldNotBeNull()

            assertSoftly {
                run["provider"].asString() shouldBe "FAKE_PSP"
                run["source"].asString() shouldBe "PROVIDER"
                run["transactionCount"].asInt() shouldBe 2
                run["matchedCount"].asInt() shouldBe 1
                run["divergenceCount"].asInt() shouldBe 1
                run["from"].asString() shouldBe "$day"
            }
            val id = run["id"].asString()
            call(GET, "$PATH/$id", asUser(manager)).ok()["matchedCount"].asInt() shouldBe 1
            call(GET, "$PATH?limit=1", asUser(manager)).ok()["items"][0]["id"].asString() shouldBe id
            val items = call(GET, "$PATH/$id/items", asUser(manager)).ok()["items"]
            items.size() shouldBe 1
            items[0]["result"].asString() shouldBe "TRANSACTION_WITHOUT_PAYMENT"
            items[0]["providerReference"].asString() shouldBe unknown
            items[0]["resolution"].isNull shouldBe true
        }

    @Test
    fun `a CSV statement answers 201 with the counts`(): Unit =
        with(iam) {
            val day = support.day(301)
            val matched = support.newEndToEndId()
            support.pix(matched, "10.00", support.at(day, 10, 0))
            val csv =
                "kind,reference,amount,occurredAt\n" +
                    "PIX,$matched,10.00,${support.at(day, 10, 0)}\n" +
                    "PIX,${support.newEndToEndId()},11.00,${support.at(day, 11, 0)}\n"

            val run =
                statement(
                    statementPath("FAKE_PSP", day),
                    asUser(manager()),
                    csv.toByteArray(),
                ).expectStatus(CREATED).shouldNotBeNull()

            run["source"].asString() shouldBe "STATEMENT"
            run["matchedCount"].asInt() shouldBe 1
            run["divergenceCount"].asInt() shouldBe 1
        }

    @Test
    fun `an invalid statement is 400 with the line numbers and never the cell, and a statement over 1 MB too`(): Unit =
        with(iam) {
            val day = support.day(302)
            val manager = asUser(manager())
            val pan = "4111111111111111"
            val csv =
                "kind,reference,amount,occurredAt\n" +
                    "PIX,${support.newEndToEndId()},abc,${support.at(day, 10, 0)}\n" +
                    "PIX,$pan,10.00,${support.at(day, 10, 0)}\n"

            val response = statement(statementPath("FAKE_PSP", day), manager, csv.toByteArray())

            val problem = response.problem(BAD_REQUEST, "RECONCILIATION_STATEMENT_INVALID")
            response.getContentAsString(Charsets.UTF_8) shouldNotContain pan
            problem["errors"].values().map { it["field"].asString() } shouldContainExactlyInAnyOrder
                listOf("line.2", "line.3")
            statement(statementPath("FAKE_PSP", day), manager, ByteArray(ONE_MB + 10) { 'a'.code.toByte() })
                .problem(BAD_REQUEST, "RECONCILIATION_STATEMENT_INVALID")
            statement(statementPath("FAKE_PSP", day, "nope"), manager, csv.toByteArray())
                .problem(BAD_REQUEST, "RECONCILIATION_STATEMENT_INVALID")
        }

    @Test
    fun `a provider without a transaction source or without a connection is 422`(): Unit =
        with(iam) {
            val day = support.day(303)
            val manager = asUser(manager())

            // FAKE_PSP ainda desligado (sem credencial): sem conexão.
            call(
                POST,
                PATH,
                manager,
                run("FAKE_PSP", day, day),
            ).problem(UNPROCESSABLE, "RECONCILIATION_SOURCE_UNAVAILABLE")
            // O MANUAL não tem fonte de transações.
            call(
                POST,
                PATH,
                manager,
                run("MANUAL", day, day),
            ).problem(UNPROCESSABLE, "RECONCILIATION_SOURCE_UNAVAILABLE")
        }

    @Test
    fun `a failing read or one past the deadline is 502 and nothing is stored`(): Unit =
        with(iam) {
            val day = support.day(304)
            enableFakePsp()
            val manager = asUser(manager())
            val before = runCount()

            FakePspTestServer.server.stubFor(
                get(urlPathEqualTo("${FakePspTestServer.BASE_PATH}/pix")).willReturn(aResponse().withStatus(500)),
            )
            call(POST, PATH, manager, run("FAKE_PSP", day, day)).problem(BAD_GATEWAY, "RECONCILIATION_SOURCE_FAILED")

            FakePspTestServer.reset()
            harness.stubPixPage(0, 1, emptyList(), delayMs = SLOW_MS)
            harness.stubCardPage(0, 0, emptyList())
            call(POST, PATH, manager, run("FAKE_PSP", day, day)).problem(BAD_GATEWAY, "RECONCILIATION_SOURCE_FAILED")

            runCount() shouldBe before
        }

    @Test
    fun `an invalid period, an open window and a TEF without acquirer are 400`(): Unit =
        with(iam) {
            val day = support.day(305)
            val manager = asUser(manager())
            enableFakePsp()

            assertSoftly {
                withClue("to before from") {
                    call(POST, PATH, manager, run("FAKE_PSP", day, day.minusDays(1)))
                        .problem(BAD_REQUEST, "VALIDATION_FAILED")
                }
                withClue("more than 31 days") {
                    call(POST, PATH, manager, run("FAKE_PSP", day.minusDays(40), day))
                        .problem(BAD_REQUEST, "VALIDATION_FAILED")
                }
                withClue("open window") {
                    call(POST, PATH, manager, run("FAKE_PSP", today, today)).problem(BAD_REQUEST, "VALIDATION_FAILED")
                }
                withClue("TEF without acquirer") {
                    statement(statementPath("TEF", day), manager, "kind,reference,amount,occurredAt\n".toByteArray())
                        .problem(BAD_REQUEST, "VALIDATION_FAILED")
                }
            }
        }

    @Test
    fun `the runs and the items are paged by cursor and a bad cursor is 400`(): Unit =
        with(iam) {
            val day = support.day(306)
            val request = ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day)
            val runs = (1..3).map { support.reconcile(request, emptyList()) }
            val withItems =
                support.reconcile(
                    request,
                    (1..3).map { support.pixTransaction(support.newEndToEndId(), "5.00", support.at(day, 9, it)) },
                )
            val manager = asUser(manager())

            val first = call(GET, "$PATH?limit=2", manager).ok()
            val second = call(GET, "$PATH?limit=2&cursor=${first["nextCursor"].asString()}", manager).ok()
            val ids = (first["items"].values() + second["items"].values()).map { it["id"].asString() }
            ids.size shouldBe 4
            ids.shouldBeSortedDescending()
            ids.first() shouldBe withItems.id.toString()
            runs.size shouldBe 3

            val page1 = call(GET, "$PATH/${withItems.id}/items?limit=2", manager).ok()
            page1["items"].size() shouldBe 2
            val page2 =
                call(
                    GET,
                    "$PATH/${withItems.id}/items?limit=2&cursor=${page1["nextCursor"].asString()}",
                    manager,
                ).ok()
            page2["items"].size() shouldBe 1
            page2["nextCursor"].isNull shouldBe true

            call(GET, "$PATH?cursor=%25%25", manager).problem(BAD_REQUEST, "INVALID_CURSOR")
            call(GET, "$PATH/${withItems.id}/items?cursor=%25%25", manager).problem(BAD_REQUEST, "INVALID_CURSOR")
            call(GET, "$PATH/${UuidV7.generate()}", manager).problem(NOT_FOUND, "RECONCILIATION_NOT_FOUND")
        }

    @Test
    fun `without payments reconciliation manage every endpoint is 403 and nothing is stored`(): Unit =
        with(iam) {
            val outsider = asUser(createUserWith(grant(PaymentsPermissions.INTEGRATION_MANAGE)).id.value)
            val day = support.day(307)
            val id = UuidV7.generate()
            val before = runCount()

            assertSoftly {
                listOf<Triple<HttpMethod, String, Any?>>(
                    Triple(POST, PATH, run("FAKE_PSP", day, day)),
                    Triple(GET, PATH, null),
                    Triple(GET, "$PATH/$id", null),
                    Triple(GET, "$PATH/$id/items", null),
                    Triple(POST, "$PATH/items/$id/resolution", mapOf("reason" to "Conferido com o extrato")),
                ).forEach { (method, path, body) ->
                    withClue(
                        "$method $path",
                    ) { call(method, path, outsider, body).problem(FORBIDDEN, "PERMISSION_DENIED") }
                }
                withClue("statement") {
                    statement(
                        statementPath("FAKE_PSP", day),
                        outsider,
                        "kind,reference,amount,occurredAt\n".toByteArray(),
                    ).problem(FORBIDDEN, "PERMISSION_DENIED")
                }
            }

            runCount() shouldBe before
        }

    @Test
    fun `the manager and finance templates receive the permission, scope ALL, not sensitive`() {
        val definition = PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE }

        definition.code.value shouldBe "payments.reconciliation.manage"
        definition.templates.keys shouldBe setOf(RoleTemplate.MANAGER, RoleTemplate.FINANCE)
        definition.scopes shouldBe setOf(PermissionScope.ALL)
    }

    private fun run(
        provider: String,
        from: LocalDate,
        to: LocalDate,
    ) = mapOf("provider" to provider, "from" to "$from", "to" to "$to")

    private fun statementPath(
        provider: String,
        day: LocalDate,
        format: String = "default",
    ) = "$PATH/statements?format=$format&provider=$provider&from=$day&to=$day"

    private fun statement(
        path: String,
        auth: RequestPostProcessor,
        body: ByteArray,
    ): MockHttpServletResponse =
        mockMvc
            .request(POST, path) {
                with(auth)
                contentType = MediaType("text", "csv")
                content = body
            }.andReturn()
            .response

    private fun IamTestSupport.manager(): UUID =
        createUserWith(grant(PaymentsPermissions.RECONCILIATION_MANAGE)).id.value

    private fun grant(code: com.zeny.hotel.shared.PermissionCode) =
        TestGrant(PaymentsPermissions.permissions.single { it.code == code }, PermissionScope.ALL)

    private fun runCount(): Long =
        jdbc.sql("SELECT count(*) FROM payments.reconciliation_run").query(Long::class.java).single()

    private companion object {
        const val PATH = "/api/v1/payments/reconciliations"
        const val CREATED = 201
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val UNPROCESSABLE = 422
        const val BAD_GATEWAY = 502
        const val ONE_MB = 1024 * 1024
        const val SLOW_MS = 6_000
    }
}
