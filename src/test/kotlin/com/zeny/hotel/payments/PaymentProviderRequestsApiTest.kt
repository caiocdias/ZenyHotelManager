package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.util.UUID

/**
 * Os pedidos ao provedor pela API (D7 da E02 do M7): a lista paginada com filtro de situação, o `retry` e o `dismiss`
 * de um pedido `FAILED`, todos com `payments.integration.manage` (`403` sem ela, sem efeito nem trilha); `404` e `409`
 * com o `code` estável; auditados; a resposta sem a referência idempotente nem o id remoto.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do pedido e do apoio
class PaymentProviderRequestsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val jdbcClient: JdbcClient,
    @Autowired intents: PaymentIntentStore,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbcClient)

    @Test
    fun `the list is paged by cursor, filters by status and shows no reference nor remote id`(): Unit =
        with(iam) {
            val failed = failedRequest()
            val pending = requests.enqueueCharge(fixtures.pending("10.00").id).id
            val manager = manager()

            val all = pages("$PATH?limit=1", manager)
            val ids = all.map { UUID.fromString(it["id"].asString()) }
            ids shouldContain failed
            ids shouldContain pending
            // Do mais antigo ao mais novo: a ordem do id (UUIDv7) no banco, a mesma do texto em hexadecimal.
            ids.map { it.toString() } shouldBe ids.map { it.toString() }.sorted()

            val onlyFailed = pages("$PATH?status=FAILED&limit=50", manager)
            onlyFailed.map { it["status"].asString() }.toSet() shouldBe setOf("FAILED")
            val failedItem = onlyFailed.single { it["id"].asString() == failed.toString() }
            failedItem["operation"].asString() shouldBe "CREATE_PIX_CHARGE"
            failedItem["provider"].asString() shouldBe "PIX_TEST"
            failedItem["inFlight"].asBoolean() shouldBe true
            failedItem["lastFailure"].asString() shouldBe "VALIDATION"
            onlyFailed.map { UUID.fromString(it["id"].asString()) } shouldNotContain pending
            val reference = checkNotNull(store.find(failed)).idempotencyReference
            failedItem.toString() shouldNotContain reference
            listOf("idempotencyReference", "remoteRef", "claimToken", "claimedEnvironment").forEach { field ->
                withClue(field) { failedItem.has(field) shouldBe false }
            }
        }

    @Test
    fun `the list shows the capture request of an authorization with the intent id (E26)`(): Unit =
        with(iam) {
            val intent = fixtures.pending("10.00")
            val capture =
                transactions.execute {
                    store.recordIfAbsent(
                        PaymentProviderRequest.terminalCapture(
                            intent.id,
                            intent.provider,
                            PaymentIdentifiers.newServerReference(),
                            fixtures.now(),
                        ),
                    )
                }
            val manager = manager()

            val listed = pages("$PATH?status=PENDING&limit=50", manager)
            val item = listed.single { it["id"].asString() == capture.id.toString() }

            item["operation"].asString() shouldBe "CAPTURE_TERMINAL_AUTHORIZATION"
            item["intentId"].asString() shouldBe intent.id.value.toString()
            item["status"].asString() shouldBe "PENDING"
            item.toString() shouldNotContain capture.idempotencyReference
        }

    @Test
    fun `retry puts a failed request back in the queue keeping the mark, audited`(): Unit =
        with(iam) {
            val failed = failedRequest()
            val manager = manager()

            val body = call(POST, "$PATH/$failed/retry", asUser(manager)).ok()

            body["status"].asString() shouldBe "PENDING"
            body["attempts"].asInt() shouldBe 0
            body["inFlight"].asBoolean() shouldBe true
            body.toString() shouldNotContain checkNotNull(store.find(failed)).idempotencyReference
            checkNotNull(store.find(failed)).status shouldBe ProviderRequestStatus.PENDING
            fixtures.trail("payments.request.retry", failed).single().userId shouldBe manager

            call(POST, "$PATH/$failed/retry", asUser(manager)).problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")
        }

    @Test
    fun `dismiss closes a failed request, audited, and a second dismiss is a conflict`(): Unit =
        with(iam) {
            val failed = failedRequest()
            val manager = manager()

            call(POST, "$PATH/$failed/dismiss", asUser(manager)).ok()["status"].asString() shouldBe "DISMISSED"

            checkNotNull(store.find(failed)).status shouldBe ProviderRequestStatus.DISMISSED
            fixtures.trail("payments.request.dismiss", failed).single().userId shouldBe manager
            call(POST, "$PATH/$failed/dismiss", asUser(manager)).problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")
            call(POST, "$PATH/$failed/retry", asUser(manager)).problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")
        }

    @Test
    fun `an unknown request is 404 with a stable code`(): Unit =
        with(iam) {
            val manager = manager()
            val unknown = UuidV7.generate()

            listOf("retry", "dismiss").forEach { action ->
                withClue(action) {
                    call(
                        POST,
                        "$PATH/$unknown/$action",
                        asUser(manager),
                    ).problem(NOT_FOUND, "PAYMENT_REQUEST_NOT_FOUND")
                }
            }
        }

    @Test
    fun `without integration manage the list, retry and dismiss are 403, without effect nor trail`(): Unit =
        with(iam) {
            val failed = failedRequest()
            val settingsAdmin = createUserWith(grant(PaymentsPermissions.SETTINGS_MANAGE)).id.value
            val nobody = createUser().id.value

            listOf(settingsAdmin, nobody).forEach { user ->
                withClue(user) {
                    call(GET, PATH, asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                    call(POST, "$PATH/$failed/retry", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                    call(POST, "$PATH/$failed/dismiss", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                    call(POST, "$PATH/${UuidV7.generate()}/retry", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                }
            }
            checkNotNull(store.find(failed)).status shouldBe ProviderRequestStatus.FAILED
            fixtures.trail("payments.request.retry", failed).shouldBeEmpty()
            fixtures.trail("payments.request.dismiss", failed).shouldBeEmpty()
        }

    @Test
    fun authorizationRequestsHidden(): Unit =
        with(iam) {
            val manager = manager()
            val visible = failedRequest()
            val hidden = authorizationRequest()

            val ids = pages("$PATH?limit=1", manager).map { UUID.fromString(it["id"].asString()) }
            ids shouldContain visible
            ids shouldNotContain hidden
            pages(
                "$PATH?status=PENDING&limit=50",
                manager,
            ).map { UUID.fromString(it["id"].asString()) } shouldNotContain
                hidden

            listOf("retry", "dismiss").forEach { action ->
                withClue(action) {
                    call(
                        POST,
                        "$PATH/$hidden/$action",
                        asUser(manager),
                    ).problem(NOT_FOUND, "PAYMENT_REQUEST_NOT_FOUND")
                }
            }
            jdbcClient
                .sql("SELECT status FROM payments.provider_request WHERE id = :id")
                .param("id", hidden)
                .query(String::class.java)
                .single() shouldBe "PENDING"
            fixtures.trail("payments.request.retry", hidden).shouldBeEmpty()
            fixtures.trail("payments.request.dismiss", hidden).shouldBeEmpty()
        }

    @Test
    fun authorizationRequestsHiddenWhenFailed(): Unit =
        with(iam) {
            val manager = manager()
            val hidden = authorizationRequest("FAILED")

            pages("$PATH?status=FAILED&limit=50", manager).map { UUID.fromString(it["id"].asString()) } shouldNotContain
                hidden
            listOf("retry", "dismiss").forEach { action ->
                withClue(action) {
                    call(POST, "$PATH/$hidden/$action", asUser(manager))
                        .problem(NOT_FOUND, "PAYMENT_REQUEST_NOT_FOUND")
                }
            }
            jdbcClient
                .sql("SELECT status FROM payments.provider_request WHERE id = :id")
                .param("id", hidden)
                .query(String::class.java)
                .single() shouldBe "FAILED"
        }

    @Test
    fun `an invalid status filter or cursor is 400`(): Unit =
        with(iam) {
            val manager = manager()

            call(GET, "$PATH?status=LOST", asUser(manager)).expectStatus(BAD_REQUEST)
            call(GET, "$PATH?cursor=%25%25", asUser(manager)).problem(BAD_REQUEST, "INVALID_CURSOR")
        }

    /** Todas as páginas da lista, seguindo o `nextCursor`. */
    private fun IamTestSupport.pages(
        first: String,
        user: UUID,
    ): List<JsonNode> {
        val items = mutableListOf<JsonNode>()
        var path: String? = first
        while (path != null) {
            val page = call(GET, path, asUser(user)).ok()
            items += page["items"].toList()
            val next = page["nextCursor"].takeUnless { it.isNull }?.asString()
            path = next?.let { "$first&cursor=$it" }
        }
        return items
    }

    private fun IamTestSupport.manager(): UUID = createUserWith(grant(PaymentsPermissions.INTEGRATION_MANAGE)).id.value

    private fun grant(code: PermissionCode) =
        TestGrant(PaymentsPermissions.permissions.single { it.code == code }, PermissionScope.ALL)

    /** Um pedido de cobrança `FAILED` com a marca (falha permanente do provedor). */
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

    /** Um pedido da pré-autorização (sem intenção), gravado por SQL: nenhum caminho HTTP o cria. */
    private fun authorizationRequest(status: String = "PENDING"): UUID {
        val authorization = UuidV7.generate()
        jdbcClient
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 100.00, 'TEF', 'PENDING',
                    now() + interval '1 day', now(), now(), 0)
                """.trimIndent(),
            ).param("id", authorization)
            .update()
        val id = UuidV7.generate()
        jdbcClient
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, card_authorization_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, 'START_TERMINAL_AUTHORIZATION', 'FAKE_PSP', :authorization, :reference, 'PENDING', 0, now(),
                    false, now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("authorization", authorization)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        if (status == "FAILED") {
            jdbcClient
                .sql(
                    "UPDATE payments.provider_request SET status = 'FAILED', attempts = 1, " +
                        "last_failure = 'VALIDATION' WHERE id = :id",
                ).param("id", id)
                .update()
        }
        return id
    }

    private companion object {
        const val PATH = "/api/v1/payment-provider-requests"
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
