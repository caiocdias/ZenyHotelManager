package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationRunView
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * As divergências gravadas ligadas à conciliação (E31 do M7): cada fonte (`confirmation_discrepancy`,
 * `card_authorization_report` e `tef_refund_report` com `DISCREPANCY`) aparece na lista com o item da conciliação que a
 * cobre e é resolvida por ciência com motivo, auditada, numa linha nova; a divergência original não muda. Sem
 * conciliação é `422`, inexistente `404`, a segunda resolução e a corrida `409`, o motivo inválido `400`, sem a
 * permissão `403`; a tabela da resolução é *append-only*.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class RecordedDiscrepancyTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
    @Autowired flyway: Flyway,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    private data class Recorded(
        val source: String,
        val id: UUID,
        val table: String,
        val reconcile: () -> ReconciliationRunView,
    )

    /** Uma intenção Pix confirmada com A e uma observação de outro `endToEndId` (B) gravada como divergência. */
    private fun confirmation(daysBack: Int): Recorded {
        val day = support.day(daysBack)
        val paid = support.newEndToEndId()
        val other = support.newEndToEndId()
        val intent = support.pix(paid, "40.00", support.at(day, 10, 0))
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO payments.confirmation_discrepancy (id, intent_id, kind, observed_amount, " +
                    "observed_end_to_end_id, observed_at) VALUES (:id, :intent, 'DIFFERENT_END_TO_END_ID', 40.00, " +
                    ":e2e, :at)",
            ).param("id", id)
            .param("intent", intent)
            .param("e2e", other)
            .param("at", support.at(day, 10, 5).atOffset(ZoneOffset.UTC))
            .update()
        return Recorded("CONFIRMATION", id, "payments.confirmation_discrepancy") {
            support.reconcile(
                ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                listOf(
                    support.pixTransaction(paid, "40.00", support.at(day, 10, 0)),
                    support.pixTransaction(other, "40.00", support.at(day, 10, 5)),
                ),
            )
        }
    }

    /** Um reporte TEF de pré-autorização aprovado com `DISCREPANCY`; a conciliação traz o NSU dele. */
    private fun cardAuthorizationReport(daysBack: Int): Recorded {
        val day = support.day(daysBack)
        val nsu = support.newNsu()
        val authorization = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 70.00, 'TEF', 'PENDING',
                    now() + interval '15 minutes', now(), now(), 0)
                """.trimIndent(),
            ).param("id", authorization)
            .update()
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization_report (id, authorization_id, kind, terminal_id, acquirer, nsu,
                    amount, result, outcome, reported_at)
                VALUES (:id, :authorization, 'PRE_AUTHORIZATION', 'T-01', 'STONE', :nsu, 70.00, 'APPROVED',
                    'DISCREPANCY', :at)
                """.trimIndent(),
            ).param("id", id)
            .param("authorization", authorization)
            .param("nsu", nsu)
            .param("at", support.at(day, 11, 0).atOffset(ZoneOffset.UTC))
            .update()
        return Recorded("CARD_AUTHORIZATION_REPORT", id, "payments.card_authorization_report") {
            support.reconcile(
                ReconciliationRequest(PaymentProviderCode.TEF, "STONE", day, day, statementFormat = "default"),
                listOf(support.cardTransaction(nsu, "70.00", support.at(day, 11, 0))),
            )
        }
    }

    /** Uma venda TEF com um reporte de estorno `DISCREPANCY`; a conciliação traz a venda. */
    private fun tefRefundReport(daysBack: Int): Recorded {
        val day = support.day(daysBack)
        val saleNsu = support.newNsu()
        val sale = support.tefSale(saleNsu, "55.00", support.at(day, 15, 0))
        val intent =
            jdbc
                .sql("SELECT intent_id FROM payments.card_transaction WHERE id = :id")
                .param("id", sale)
                .query(UUID::class.java)
                .single()
        val refund = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version) " +
                    "VALUES (:id, :intent, 55.00, :reference, 'REQUESTED', now(), 0)",
            ).param("id", refund)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        jdbc
            .sql(
                "INSERT INTO payments.tef_refund (refund_id, expires_at, created_at) " +
                    "VALUES (:refund, now() + interval '15 minutes', now())",
            ).param("refund", refund)
            .update()
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.tef_refund_report (id, refund_id, terminal_id, acquirer, nsu, amount, result,
                    outcome, reported_at)
                VALUES (:id, :refund, 'T-01', 'STONE', :nsu, 55.00, 'APPROVED', 'DISCREPANCY', now())
                """.trimIndent(),
            ).param("id", id)
            .param("refund", refund)
            .param("nsu", support.newNsu())
            .update()
        return Recorded("TEF_REFUND_REPORT", id, "payments.tef_refund_report") {
            support.reconcile(
                ReconciliationRequest(PaymentProviderCode.TEF, "STONE", day, day, statementFormat = "default"),
                listOf(support.cardTransaction(saleNsu, "55.00", support.at(day, 15, 1))),
            )
        }
    }

    @Test
    fun `each source is listed with the reconciliation item and resolved without changing the original`(): Unit =
        with(iam) {
            val manager = asUser(manager())
            listOf(confirmation(420), cardAuthorizationReport(421), tefRefundReport(422)).forEach { recorded ->
                withClue(recorded.source) {
                    val before = row(recorded)
                    // Antes da conciliação: listada, sem item, e a resolução é recusada sem gravar nada.
                    listed(manager, recorded)["reconciliation"].isNull shouldBe true
                    call(POST, resolution(recorded), manager, mapOf("reason" to "Conferido no extrato"))
                        .problem(UNPROCESSABLE, "RECORDED_DISCREPANCY_NOT_RECONCILED")
                    resolutions(recorded) shouldBe 0

                    val run = recorded.reconcile()
                    val linked = listed(manager, recorded)["reconciliation"]
                    linked["runId"].asString() shouldBe run.id.toString()
                    val itemId = linked["itemId"].asString()

                    val body =
                        call(POST, resolution(recorded), manager, mapOf("reason" to "  Conferido no extrato  "))
                            .expectStatus(CREATED)!!
                    body["resolution"]["reason"].asString() shouldBe "Conferido no extrato"
                    body["resolution"]["reconciliationItemId"].asString() shouldBe itemId
                    row(recorded) shouldBe before
                    val read = call(GET, "$BASE/${recorded.source}/${recorded.id}", manager).ok()
                    read["resolution"]["reason"].asString() shouldBe "Conferido no extrato"
                    listed(manager, recorded, "?resolved=true")["resolution"]["reconciliationItemId"]
                        .asString() shouldBe itemId
                    val trail =
                        jdbc
                            .sql(
                                "SELECT CAST(after_state AS text) FROM audit.audit_entry " +
                                    "WHERE action = 'payments.recorded-discrepancy.resolve' " +
                                    "AND CAST(after_state AS text) LIKE :like",
                            ).param("like", "%${recorded.id}%")
                            .query(String::class.java)
                            .list()
                    trail.size shouldBe 1
                    trail.single() shouldContain "Conferido no extrato"
                    trail.single() shouldContain itemId
                }
            }
        }

    /** Uma intenção Pix `PENDING` (fora dos candidatos do nosso lado) com a nossa referência; devolve id e ela. */
    private fun pendingPix(): Pair<UUID, String> {
        val id = UuidV7.generate()
        val reference = PaymentIdentifiers.newServerReference()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 30.00, 'FAKE_PSP', 'PENDING',
                    :reference, now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("reference", reference)
            .update()
        return id to reference
    }

    private fun discrepancy(
        intent: UUID,
        kind: String,
        endToEndId: String?,
        refund: UUID? = null,
        cardTransaction: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO payments.confirmation_discrepancy (id, intent_id, kind, observed_amount, " +
                    "observed_end_to_end_id, observed_at, refund_id, card_transaction_id) " +
                    "VALUES (:id, :intent, :kind, 30.00, :e2e, now(), :refund, :card)",
            ).param("id", id)
            .param("intent", intent)
            .param("kind", kind)
            .param("e2e", endToEndId, Types.VARCHAR)
            .param("refund", refund, Types.OTHER)
            .param("card", cardTransaction, Types.OTHER)
            .update()
        return id
    }

    /** Uma pré-autorização Smart POS com o reporte do provedor `DISCREPANCY`; devolve o id do reporte. */
    private fun smartPosAuthorizationReport(
        paymentId: String?,
        terminalRef: String?,
    ): UUID {
        val authorization = UuidV7.generate()
        val approved = paymentId != null
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, provider_payment_id, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 30.00, 'SMART_POS', :status,
                    now() + interval '15 minutes', :validUntil, :terminal, :payment, now(), now(), 0)
                """.trimIndent(),
            ).param("id", authorization)
            .param("status", if (approved) "AUTHORIZED" else "PENDING")
            .param(
                "validUntil",
                if (approved) OffsetDateTime.now().plusDays(7) else null,
                Types.TIMESTAMP_WITH_TIMEZONE,
            ).param("terminal", if (approved) "POS1" else null, Types.VARCHAR)
            .param("payment", paymentId, Types.VARCHAR)
            .update()
        if (terminalRef != null) {
            jdbc
                .sql(
                    "INSERT INTO payments.terminal_authorization (authorization_id, terminal_alias, terminal_ref, " +
                        "next_check_at, checks, created_at) " +
                        "VALUES (:id, 'POS1', :ref, now() + interval '1 day', 0, now())",
                ).param("id", authorization)
                .param("ref", terminalRef)
                .update()
        }
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization_report (id, authorization_id, kind, terminal_id, amount, result,
                    outcome, reported_at, source)
                VALUES (:id, :authorization, 'PRE_AUTHORIZATION', 'POS1', 30.00, 'APPROVED', 'DISCREPANCY', now(),
                    'PROVIDER')
                """.trimIndent(),
            ).param("id", id)
            .param("authorization", authorization)
            .update()
        return id
    }

    @Test
    fun `pix discrepancies are linked by the observed end-to-end id and by our reference`(): Unit =
        with(iam) {
            val manager = asUser(manager())
            val pix = ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, support.day(426), support.day(426))

            // Pix só pelo endToEndId observado: a intenção pendente não é candidata e a transação não traz txid.
            val (byE2eIntent, _) = pendingPix()
            val observed = support.newEndToEndId()
            val byE2e = discrepancy(byE2eIntent, "PAID_AFTER_FAILURE", observed)
            // Pix só pela nossa referência: outra transação (outro endToEndId) com o txid da intenção.
            val (byReferenceIntent, txid) = pendingPix()
            val byReference = discrepancy(byReferenceIntent, "PAID_AFTER_EXPIRY", support.newEndToEndId())
            val carrying = support.newEndToEndId()
            val pixRun =
                support.reconcile(
                    pix,
                    listOf(
                        support.pixTransaction(observed, "30.00", support.at(pix.from, 9, 0)),
                        support.pixTransaction(carrying, "30.00", support.at(pix.from, 9, 5), txid = txid),
                    ),
                )
            linkedItem(manager, "CONFIRMATION", byE2e) shouldBe itemOf(pixRun, observed)
            linkedItem(manager, "CONFIRMATION", byReference) shouldBe itemOf(pixRun, carrying)

            // Na mesma execução, o item da observação (B) vem antes do item que só é da mesma intenção (A).
            val preferred = confirmation(430)
            val preferredRun = preferred.reconcile()
            val observedB =
                jdbc
                    .sql("SELECT observed_end_to_end_id FROM payments.confirmation_discrepancy WHERE id = :id")
                    .param("id", preferred.id)
                    .query(String::class.java)
                    .single()
            linkedItem(manager, "CONFIRMATION", preferred.id) shouldBe itemOf(preferredRun, observedB)
        }

    @Test
    fun `refund and card discrepancies are linked by the paid intent and by the sale`(): Unit =
        with(iam) {
            val manager = asUser(manager())
            // Devolução (REFUNDED_AFTER_FAILURE): pela intenção paga, cujo item casou.
            val day = support.day(427)
            val paid = support.newEndToEndId()
            val paidIntent = support.pix(paid, "30.00", support.at(day, 9, 0))
            val refund = UuidV7.generate()
            jdbc
                .sql(
                    "INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version) " +
                        "VALUES (:id, :intent, 30.00, :reference, 'REQUESTED', now(), 0)",
                ).param("id", refund)
                .param("intent", paidIntent)
                .param("reference", PaymentIdentifiers.newServerReference())
                .update()
            val byRefund = discrepancy(paidIntent, "REFUNDED_AFTER_FAILURE", paid, refund = refund)
            val refundRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                    listOf(support.pixTransaction(paid, "30.00", support.at(day, 9, 0))),
                )
            linkedItem(manager, "CONFIRMATION", byRefund) shouldBe itemOf(refundRun, paid)

            // Cartão (CARD_APPROVED_AFTER_FINAL): pela venda Smart POS.
            val cardDay = support.day(428)
            val payment = "PAY" + support.newNsu()
            val sale = support.smartPosSale(payment, "30.00", support.at(cardDay, 9, 0))
            val saleIntent =
                jdbc
                    .sql("SELECT intent_id FROM payments.card_transaction WHERE id = :id")
                    .param("id", sale)
                    .query(UUID::class.java)
                    .single()
            val byCard = discrepancy(saleIntent, "CARD_APPROVED_AFTER_FINAL", null, cardTransaction = sale)
            val cardRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, cardDay, cardDay),
                    listOf(support.cardTransaction(payment, "30.00", support.at(cardDay, 9, 0))),
                )
            linkedItem(manager, "CONFIRMATION", byCard) shouldBe itemOf(cardRun, payment)
        }

    @Test
    fun `smart pos pre-authorization reports are linked by the payment id and by the terminal reference`(): Unit =
        with(iam) {
            val manager = asUser(manager())
            // Pré-autorização Smart POS: pelo id do pagamento no adquirente e pelo terminal_ref.
            val posDay = support.day(429)
            val authorizedPayment = "PAY" + support.newNsu()
            val byPayment = smartPosAuthorizationReport(authorizedPayment, null)
            val terminalRef = PaymentIdentifiers.newServerReference()
            val byTerminalRef = smartPosAuthorizationReport(null, terminalRef)
            val other = "PAY" + support.newNsu()
            val posRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, posDay, posDay),
                    listOf(
                        support.cardTransaction(authorizedPayment, "30.00", support.at(posDay, 9, 0)),
                        ProviderTransaction(
                            ProviderTransactionKind.CARD,
                            other,
                            Money.of("30.00"),
                            support.at(posDay, 9, 5),
                            ourReference = terminalRef,
                        ),
                    ),
                )
            linkedItem(manager, "CARD_AUTHORIZATION_REPORT", byPayment) shouldBe itemOf(posRun, authorizedPayment)
            linkedItem(manager, "CARD_AUTHORIZATION_REPORT", byTerminalRef) shouldBe itemOf(posRun, other)
            call(
                POST,
                "$BASE/CARD_AUTHORIZATION_REPORT/$byTerminalRef/resolution",
                manager,
                mapOf("reason" to "Ok, conferido"),
            ).expectStatus(CREATED)!!["resolution"]["reconciliationItemId"]
                .asString() shouldBe itemOf(posRun, other).toString()
        }

    @Test
    fun `the kinds of the E39 are listed, linked and resolved, one per intent or per transaction`(): Unit =
        with(iam) {
            val manager = asUser(manager())
            // FAILED_AFTER_SUCCESS: a recusa sobre a intenção Pix confirmada, ligada pelo endToEndId dela.
            val day = support.day(430)
            val paid = support.newEndToEndId()
            val paidIntent = support.pix(paid, "30.00", support.at(day, 9, 0))
            val failed = discrepancy(paidIntent, "FAILED_AFTER_SUCCESS", paid)
            sqlStateOf { discrepancy(paidIntent, "FAILED_AFTER_SUCCESS", null) } shouldBe UNIQUE_VIOLATION
            val pixRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                    listOf(support.pixTransaction(paid, "30.00", support.at(day, 9, 0))),
                )
            linkedItem(manager, "CONFIRMATION", failed) shouldBe itemOf(pixRun, paid)

            // CARD_APPROVED_AFTER_DECLINE: o aprovado sobre a transação recusada, ligado pela transação.
            val cardDay = support.day(431)
            val payment = "PAY" + support.newNsu()
            val sale = support.smartPosSale(payment, "30.00", support.at(cardDay, 9, 0))
            val saleIntent =
                jdbc
                    .sql("SELECT intent_id FROM payments.card_transaction WHERE id = :id")
                    .param("id", sale)
                    .query(UUID::class.java)
                    .single()
            val approved = discrepancy(saleIntent, "CARD_APPROVED_AFTER_DECLINE", null, cardTransaction = sale)
            sqlStateOf { discrepancy(saleIntent, "CARD_APPROVED_AFTER_DECLINE", null) } shouldBe CHECK_VIOLATION
            sqlStateOf { discrepancy(saleIntent, "FAILED_AFTER_SUCCESS", null, cardTransaction = sale) } shouldBe
                CHECK_VIOLATION
            val cardRun =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, cardDay, cardDay),
                    listOf(support.cardTransaction(payment, "30.00", support.at(cardDay, 9, 0))),
                )
            linkedItem(manager, "CONFIRMATION", approved) shouldBe itemOf(cardRun, payment)

            listOf(failed to "FAILED_AFTER_SUCCESS", approved to "CARD_APPROVED_AFTER_DECLINE").forEach { (id, kind) ->
                withClue(kind) {
                    call(GET, "$BASE/CONFIRMATION/$id", manager).ok()["kind"].asString() shouldBe kind
                    call(POST, "$BASE/CONFIRMATION/$id/resolution", manager, mapOf("reason" to "Conferido"))
                        .expectStatus(CREATED)
                }
            }
        }

    private fun IamTestSupport.linkedItem(
        auth: RequestPostProcessor,
        source: String,
        id: UUID,
    ): UUID {
        val link = call(GET, "$BASE/$source/$id", auth).ok()["reconciliation"]
        withClue("$source $id sem item ligado") { link.isNull shouldBe false }
        return UUID.fromString(link["itemId"].asString())
    }

    /** O item da execução cuja referência do provedor é [reference]. */
    private fun itemOf(
        run: ReconciliationRunView,
        reference: String,
    ): UUID =
        jdbc
            .sql("SELECT id FROM payments.reconciliation_item WHERE run_id = :run AND provider_reference = :reference")
            .param("run", run.id)
            .param("reference", reference)
            .query(UUID::class.java)
            .single()

    @Test
    fun `unknown is 404, a second resolution is 409, a bad reason is 400 and no permission is 403`(): Unit =
        with(iam) {
            val recorded = confirmation(423)
            recorded.reconcile()
            val manager = asUser(manager())
            val reason = mapOf("reason" to "Conferido no extrato")

            call(POST, "$BASE/CONFIRMATION/${UUID.randomUUID()}/resolution", manager, reason)
                .problem(NOT_FOUND, "RECORDED_DISCREPANCY_NOT_FOUND")
            call(POST, "$BASE/TEF_REFUND_REPORT/${recorded.id}/resolution", manager, reason)
                .problem(NOT_FOUND, "RECORDED_DISCREPANCY_NOT_FOUND")
            call(GET, "$BASE/CONFIRMATION/${UUID.randomUUID()}", manager)
                .problem(NOT_FOUND, "RECORDED_DISCREPANCY_NOT_FOUND")
            val outsider = asUser(createUserWith().id.value)
            call(GET, BASE, outsider).status shouldBe FORBIDDEN
            call(POST, resolution(recorded), outsider, reason).status shouldBe FORBIDDEN
            assertSoftly {
                listOf(
                    emptyMap(),
                    mapOf("reason" to ""),
                    mapOf("reason" to "   "),
                    mapOf("reason" to "ok"),
                    mapOf("reason" to "Cartão 4111111111111111 conferido"),
                ).forEach { body ->
                    withClue("$body") {
                        val response = call(POST, resolution(recorded), manager, body)
                        response.status shouldBe BAD_REQUEST
                        response.getContentAsString(Charsets.UTF_8) shouldNotContain "4111111111111111"
                    }
                }
            }
            resolutions(recorded) shouldBe 0

            call(POST, resolution(recorded), manager, reason).expectStatus(CREATED)
            call(POST, resolution(recorded), manager, reason)
                .problem(CONFLICT, "RECORDED_DISCREPANCY_ALREADY_RESOLVED")
            resolutions(recorded) shouldBe 1
        }

    @Test
    fun `two concurrent resolutions give one 201 and one 409`(): Unit =
        with(iam) {
            val recorded = cardAuthorizationReport(424)
            recorded.reconcile()
            val manager = asUser(manager())
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val calls =
                    (1..2).map { n ->
                        pool.submit<Int> {
                            start.await()
                            call(POST, resolution(recorded), manager, mapOf("reason" to "Resolvida pela pessoa $n"))
                                .status
                        }
                    }
                start.countDown()

                calls.map { it.get() }.sorted() shouldBe listOf(CREATED, CONFLICT)
            } finally {
                pool.shutdownNow()
            }
            resolutions(recorded) shouldBe 1
        }

    @Test
    fun `the resolution table is append-only for the owner and for the application role`(): Unit =
        with(iam) {
            appendOnly.flatMap { it.tables() } shouldContain "payments.recorded_discrepancy_resolution"
            val recorded = tefRefundReport(425)
            recorded.reconcile()
            call(POST, resolution(recorded), asUser(manager()), mapOf("reason" to "Conferido no extrato"))
                .expectStatus(CREATED)
            val where = "WHERE discrepancy_id = '${recorded.id}'"
            listOf(
                "UPDATE payments.recorded_discrepancy_resolution SET reason = 'outro motivo' $where",
                "DELETE FROM payments.recorded_discrepancy_resolution $where",
            ).forEach { sql ->
                withClue("aplicação: $sql") { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
                withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
            }
            resolutions(recorded) shouldBe 1
        }

    /** A divergência na lista paginada (por cursor, até achá-la), como JSON. */
    private fun IamTestSupport.listed(
        auth: RequestPostProcessor,
        recorded: Recorded,
        query: String = "",
    ): JsonNode =
        generateSequence(call(GET, "$BASE$query", auth).ok()) { page ->
            page["nextCursor"].takeUnless { it == null || it.isNull }?.let {
                val separator = if (query.isEmpty()) "?" else "&"
                call(GET, "$BASE$query${separator}cursor=${it.asString()}", auth).ok()
            }
        }.flatMap { it["items"].values() }
            .firstOrNull { it["id"].asString() == recorded.id.toString() }
            .shouldNotBeNull()

    private fun resolution(recorded: Recorded) = "$BASE/${recorded.source}/${recorded.id}/resolution"

    private fun resolutions(recorded: Recorded): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.recorded_discrepancy_resolution WHERE discrepancy_id = :id")
            .param("id", recorded.id)
            .query(Long::class.java)
            .single()

    private fun row(recorded: Recorded): String =
        jdbc
            .sql("SELECT t::text FROM ${recorded.table} t WHERE id = :id")
            .param("id", recorded.id)
            .query(String::class.java)
            .single()

    private fun sqlStateOf(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: DataAccessException) {
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private fun IamTestSupport.manager(): UUID =
        createUserWith(
            TestGrant(
                PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE },
                PermissionScope.ALL,
            ),
        ).id.value

    private companion object {
        const val BASE = "/api/v1/payments/recorded-discrepancies"
        const val CREATED = 201
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val RESTRICT_VIOLATION = "23001"
        const val UNIQUE_VIOLATION = "23505"
        const val CHECK_VIOLATION = "23514"
    }
}
