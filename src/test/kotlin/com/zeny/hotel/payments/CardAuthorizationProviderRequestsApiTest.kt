package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.PaymentIdentifiers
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
import java.util.UUID

/**
 * Os pedidos com dono pré-autorização pela API (D7 da E26 do M7): a lista paginada por cursor com filtro de situação,
 * o `retry` e o `dismiss` de um pedido `FAILED`, todos com `payments.integration.manage`; a resposta traz o
 * `authorizationId` e nunca a referência idempotente nem o id da order; o pedido de dono intenção é `404`; a lista
 * antiga segue sem os pedidos da pré-autorização.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do pedido e do apoio
class CardAuthorizationProviderRequestsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired private val jdbcClient: JdbcClient,
    @Autowired intents: PaymentIntentStore,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbcClient)

    @Test
    fun `the list shows the start and the cancel requests with the authorization id, filters and pages`(): Unit =
        with(iam) {
            val manager = manager()
            val authorization = authorization()
            val start = request(authorization, "START_TERMINAL_AUTHORIZATION", "SENT", remoteRef = REMOTE_ORDER)
            val cancel = request(authorization, "CANCEL_TERMINAL_AUTHORIZATION", "FAILED")

            val all = pages("$PATH?limit=1", manager)
            val ids = all.map { UUID.fromString(it["id"].asString()) }
            ids shouldContain start
            ids shouldContain cancel
            ids.map { it.toString() } shouldBe ids.map { it.toString() }.sorted()
            all.size shouldBe ids.toSet().size

            val startItem = all.single { it["id"].asString() == start.toString() }
            startItem["operation"].asString() shouldBe "START_TERMINAL_AUTHORIZATION"
            startItem["authorizationId"].asString() shouldBe authorization.toString()
            startItem["provider"].asString() shouldBe "FAKE_PSP"
            startItem["status"].asString() shouldBe "SENT"
            val cancelItem = all.single { it["id"].asString() == cancel.toString() }
            cancelItem["operation"].asString() shouldBe "CANCEL_TERMINAL_AUTHORIZATION"
            cancelItem["lastFailure"].asString() shouldBe "VALIDATION"

            val onlyFailed = pages("$PATH?status=FAILED&limit=50", manager)
            onlyFailed.map { it["status"].asString() }.toSet() shouldBe setOf("FAILED")
            onlyFailed.map { UUID.fromString(it["id"].asString()) } shouldContain cancel
            onlyFailed.map { UUID.fromString(it["id"].asString()) } shouldNotContain start

            val reference = checkNotNull(store.find(start)).idempotencyReference
            all.forEach { item ->
                item.toString() shouldNotContain reference
                item.toString() shouldNotContain REMOTE_ORDER
                listOf("idempotencyReference", "remoteRef", "claimToken", "claimedEnvironment", "intentId").forEach {
                    withClue(it) { item.has(it) shouldBe false }
                }
            }
        }

    @Test
    fun `the old list stays without the authorization requests and without the new fields`(): Unit =
        with(iam) {
            val manager = manager()
            val hidden = request(authorization(), "START_TERMINAL_AUTHORIZATION", "PENDING")
            val visible = requests.enqueueCharge(fixtures.pending("10.00").id).id

            val old = pages("$OLD_PATH?limit=1", manager)

            old.map { UUID.fromString(it["id"].asString()) } shouldContain visible
            old.map { UUID.fromString(it["id"].asString()) } shouldNotContain hidden
            old.forEach { it.has("authorizationId") shouldBe false }
        }

    @Test
    fun `retry puts a failed request back in the queue and dismiss closes it, audited, other states are 409`(): Unit =
        with(iam) {
            val manager = manager()
            val authorization = authorization()
            val toRetry = request(authorization, "START_TERMINAL_AUTHORIZATION", "FAILED")
            val toDismiss = request(authorization, "CANCEL_TERMINAL_AUTHORIZATION", "FAILED")

            val retried = call(POST, "$PATH/$toRetry/retry", asUser(manager)).ok()
            retried["status"].asString() shouldBe "PENDING"
            retried["attempts"].asInt() shouldBe 0
            retried["authorizationId"].asString() shouldBe authorization.toString()
            checkNotNull(store.find(toRetry)).status shouldBe ProviderRequestStatus.PENDING
            fixtures.trail("payments.request.retry", toRetry).single().userId shouldBe manager
            call(POST, "$PATH/$toRetry/retry", asUser(manager)).problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")
            call(POST, "$PATH/$toRetry/dismiss", asUser(manager))
                .problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")

            call(POST, "$PATH/$toDismiss/dismiss", asUser(manager)).ok()["status"].asString() shouldBe "DISMISSED"
            checkNotNull(store.find(toDismiss)).status shouldBe ProviderRequestStatus.DISMISSED
            fixtures.trail("payments.request.dismiss", toDismiss).single().userId shouldBe manager
            call(POST, "$PATH/$toDismiss/retry", asUser(manager))
                .problem(CONFLICT, "PAYMENT_REQUEST_INVALID_TRANSITION")
        }

    @Test
    fun `an unknown request or one owned by an intent is 404 PAYMENT_REQUEST_NOT_FOUND`(): Unit =
        with(iam) {
            val manager = manager()
            val intentOwned = requests.enqueueCharge(fixtures.pending("10.00").id).id

            listOf(UuidV7.generate(), intentOwned).forEach { id ->
                listOf("retry", "dismiss").forEach { action ->
                    withClue("$id $action") {
                        call(POST, "$PATH/$id/$action", asUser(manager))
                            .problem(NOT_FOUND, "PAYMENT_REQUEST_NOT_FOUND")
                    }
                }
            }
            checkNotNull(store.find(intentOwned)).status shouldBe ProviderRequestStatus.PENDING
            fixtures.trail("payments.request.retry", intentOwned).shouldBeEmpty()
        }

    @Test
    fun `without integration manage the list, retry and dismiss are 403, without effect`(): Unit =
        with(iam) {
            val failed = request(authorization(), "START_TERMINAL_AUTHORIZATION", "FAILED")
            val settingsAdmin = createUserWith(grant(PaymentsPermissions.SETTINGS_MANAGE)).id.value
            val nobody = createUser().id.value

            listOf(settingsAdmin, nobody).forEach { user ->
                withClue(user) {
                    call(GET, PATH, asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                    call(POST, "$PATH/$failed/retry", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                    call(POST, "$PATH/$failed/dismiss", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                }
            }
            checkNotNull(store.find(failed)).status shouldBe ProviderRequestStatus.FAILED
            fixtures.trail("payments.request.retry", failed).shouldBeEmpty()
        }

    @Test
    fun `an invalid status filter or cursor is 400`(): Unit =
        with(iam) {
            val manager = manager()

            call(GET, "$PATH?status=LOST", asUser(manager)).expectStatus(BAD_REQUEST)
            call(GET, "$PATH?cursor=%25%25", asUser(manager)).problem(BAD_REQUEST, "INVALID_CURSOR")
        }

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

    /** Uma pré-autorização gravada por SQL: nenhum caminho HTTP a cria. */
    private fun authorization(): UUID {
        val id = UuidV7.generate()
        jdbcClient
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 100.00, 'TEF', 'PENDING',
                    now() + interval '1 day', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    /** Um pedido da pré-autorização [authorization], gravado por SQL, na [status] dada. */
    private fun request(
        authorization: UUID,
        operation: String,
        status: String,
        remoteRef: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        jdbcClient
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, card_authorization_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, :operation, 'FAKE_PSP', :authorization, :reference, 'PENDING', 0, now(), false,
                    now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("operation", operation)
            .param("authorization", authorization)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        when (status) {
            "FAILED" -> {
                jdbcClient
                    .sql(
                        "UPDATE payments.provider_request SET status = 'FAILED', attempts = 1, " +
                            "last_failure = 'VALIDATION' WHERE id = :id",
                    ).param("id", id)
                    .update()
            }

            "SENT" -> {
                jdbcClient
                    .sql(
                        "UPDATE payments.provider_request SET status = 'SENT', attempts = 1, remote_ref = :ref, " +
                            "sent_at = now() WHERE id = :id",
                    ).param("id", id)
                    .param("ref", remoteRef)
                    .update()
            }
        }
        return id
    }

    private companion object {
        const val PATH = "/api/v1/card-authorization-provider-requests"
        const val OLD_PATH = "/api/v1/payment-provider-requests"
        const val REMOTE_ORDER = "ORDTST00000000000000000000"
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
