package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * A resolução manual de uma divergência (D9 da E05 do M7): é ciência com motivo, auditada
 * (`payments.reconciliation.resolve`, com o motivo) e não altera intenção, transação de cartão nem pagamento; o
 * item casado é `422`, a segunda resolução e a corrida são `409`, e o motivo curto, ausente ou com número de cartão é
 * `400`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class ReconciliationResolutionTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)

    private class Divergence(
        val itemId: UUID,
    )

    /** Um Pix com valor diferente (a divergência é da intenção), no dia [daysBack]. */
    private fun divergence(daysBack: Int): Pair<Divergence, UUID> {
        val day = support.day(daysBack)
        val e2e = support.newEndToEndId()
        val intent = support.pix(e2e, "40.00", support.at(day, 12, 0))
        val run =
            support.reconcile(
                ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                listOf(support.pixTransaction(e2e, "41.00", support.at(day, 12, 0))),
            )
        val item = support.items(run).single { it.intentId == intent }
        return Divergence(item.id) to run.id
    }

    @Test
    fun `a resolution answers 201, is audited with the reason and leaves the payment untouched`(): Unit =
        with(iam) {
            val (divergence, runId) = divergence(320)
            val manager = asUser(manager())
            val before = snapshot()

            val body =
                call(POST, path(divergence), manager, mapOf("reason" to "Conferido com o extrato do banco"))
                    .expectStatus(CREATED)!!

            body["reason"].asString() shouldBe "Conferido com o extrato do banco"
            body["itemId"].asString() shouldBe divergence.itemId.toString()
            snapshot() shouldBe before
            val trail =
                jdbc
                    .sql(
                        "SELECT CAST(after_state AS text) FROM audit.audit_entry " +
                            "WHERE action = 'payments.reconciliation.resolve' AND CAST(after_state AS text) LIKE :like",
                    ).param("like", "%${divergence.itemId}%")
                    .query(String::class.java)
                    .list()
            trail.size shouldBe 1
            trail.single() shouldContain "Conferido com o extrato do banco"
            // A divergência aparece resolvida na lista dos itens.
            call(GET, "/api/v1/payments/reconciliations/$runId/items", manager)
                .ok()["items"]
                .values()
                .single { it["id"].asString() == divergence.itemId.toString() }["resolution"]["reason"]
                .asString() shouldBe "Conferido com o extrato do banco"
        }

    @Test
    fun `no reason, a short one or one with a card number is 400 and nothing is stored`(): Unit =
        with(iam) {
            val (divergence, _) = divergence(321)
            val manager = asUser(manager())

            assertSoftly {
                listOf(
                    emptyMap(),
                    mapOf("reason" to ""),
                    mapOf("reason" to "ok"),
                    mapOf("reason" to "Cartão 4111111111111111 conferido"),
                ).forEach { body ->
                    withClue("$body") {
                        val response = call(POST, path(divergence), manager, body)
                        response.status shouldBe BAD_REQUEST
                        response.getContentAsString(Charsets.UTF_8) shouldNotContain "4111111111111111"
                    }
                }
            }
            resolutions(divergence) shouldBe 0
        }

    @Test
    fun `a matched item is 422, a second resolution is 409 and an unknown item is 404`(): Unit =
        with(iam) {
            val day = support.day(322)
            val e2e = support.newEndToEndId()
            support.pix(e2e, "15.00", support.at(day, 9, 0))
            val matchedRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                    listOf(support.pixTransaction(e2e, "15.00", support.at(day, 9, 0))),
                )
            val matchedItem =
                jdbc
                    .sql("SELECT id FROM payments.reconciliation_item WHERE run_id = :run AND result = 'MATCHED'")
                    .param("run", matchedRun.id)
                    .query(UUID::class.java)
                    .single()
            val (divergence, _) = divergence(323)
            val manager = asUser(manager())
            val reason = mapOf("reason" to "Conferido com o extrato")

            call(POST, "$ITEMS/$matchedItem/resolution", manager, reason)
                .problem(UNPROCESSABLE, "RECONCILIATION_ITEM_NOT_DIVERGENT")
            call(POST, "$ITEMS/${UUID.randomUUID()}/resolution", manager, reason)
                .problem(NOT_FOUND, "RECONCILIATION_NOT_FOUND")
            call(POST, path(divergence), manager, reason).expectStatus(CREATED)
            call(POST, path(divergence), manager, reason)
                .problem(CONFLICT, "RECONCILIATION_DIVERGENCE_ALREADY_RESOLVED")

            resolutions(divergence) shouldBe 1
        }

    @Test
    fun `two concurrent resolutions of the same divergence give one 201 and one 409`(): Unit =
        with(iam) {
            val (divergence, _) = divergence(324)
            val manager = asUser(manager())
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val calls =
                    (1..2).map { n ->
                        pool.submit<Int> {
                            start.await()
                            call(POST, path(divergence), manager, mapOf("reason" to "Resolvida pela pessoa $n")).status
                        }
                    }
                start.countDown()

                calls.map { it.get() }.sorted() shouldBe listOf(CREATED, CONFLICT)
            } finally {
                pool.shutdownNow()
            }
            resolutions(divergence) shouldBe 1
        }

    private fun path(divergence: Divergence) = "$ITEMS/${divergence.itemId}/resolution"

    private fun resolutions(divergence: Divergence): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.reconciliation_resolution WHERE item_id = :item")
            .param("item", divergence.itemId)
            .query(Long::class.java)
            .single()

    /** Intenções, transações de cartão e pagamentos do `billing`, como texto: igual antes e depois da resolução. */
    private fun snapshot(): List<String?> =
        listOf(
            "payments.payment_intent",
            "payments.card_transaction",
            "billing.payment",
        ).map { table ->
            jdbc
                .sql("SELECT md5(coalesce(string_agg(t::text, '|' ORDER BY t::text), '')) FROM $table t")
                .query(String::class.java)
                .single()
        }

    private fun IamTestSupport.manager(): UUID =
        createUserWith(
            TestGrant(
                PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE },
                PermissionScope.ALL,
            ),
        ).id.value

    private companion object {
        const val ITEMS = "/api/v1/payments/reconciliations/items"
        const val CREATED = 201
        const val BAD_REQUEST = 400
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
    }
}
