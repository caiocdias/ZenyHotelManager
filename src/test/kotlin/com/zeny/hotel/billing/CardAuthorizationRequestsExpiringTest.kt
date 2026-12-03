package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * As cauções integradas perto do vencimento lidas pelo fechamento do dia (D3 b e c, D4 da M7 E28): a `AUTHORIZED` com a
 * validade em `[from, to)` sem liberação pedida (TEF e Smart POS) e a Smart POS vencida sem liberação pedida
 * (`EXPIRED`, a order ainda reserva o valor); nunca a TEF vencida, a com liberação Smart POS pedida, a que não é de
 * pedido de caução, nem a `PENDING`, `CAPTURED`, `RELEASED` ou `DECLINED`. O banco é compartilhado: cada cenário
 * confere só os ids que criou.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
class CardAuthorizationRequestsExpiringTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val billingApi: BillingApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)

    @Test
    fun `the authorized ones in the window and the Smart POS expired ones that still hold value are listed in order`() {
        val folio = billing.openFolio()
        val smartPosInWindow = deposit(folio, "SMART_POS", "AUTHORIZED", FROM.plusSeconds(HOUR))
        val tefInWindow = deposit(folio, "TEF", "AUTHORIZED", FROM.plusSeconds(MINUTE))
        val smartPosExpired = deposit(folio, "SMART_POS", "AUTHORIZED", PAST)

        val listed = expiring(smartPosInWindow, tefInWindow, smartPosExpired)

        listed.map { it.id.value } shouldBe listOf(smartPosExpired, tefInWindow, smartPosInWindow)
        listed.map { it.status } shouldBe
            listOf(
                CardAuthorizationRequestStatus.EXPIRED,
                CardAuthorizationRequestStatus.AUTHORIZED,
                CardAuthorizationRequestStatus.AUTHORIZED,
            )
        listed.map { it.mode } shouldBe listOf(CardMode.SMART_POS, CardMode.TEF, CardMode.SMART_POS)
        listed.map { it.validUntil } shouldBe listOf(PAST, FROM.plusSeconds(MINUTE), FROM.plusSeconds(HOUR))
        listed.map { it.folioId.value }.toSet() shouldBe setOf(folio)
    }

    @Test
    fun `the window includes from and excludes to, and the ones outside it are not listed`() {
        val folio = billing.openFolio()
        val atFrom = deposit(folio, "TEF", "AUTHORIZED", FROM)
        val atTo = deposit(folio, "TEF", "AUTHORIZED", TO)
        val beforeFrom = deposit(folio, "TEF", "AUTHORIZED", FROM.minusSeconds(1))
        val afterTo = deposit(folio, "SMART_POS", "AUTHORIZED", TO.plusSeconds(1))

        expiring(atFrom, atTo, beforeFrom, afterTo).map { it.id.value } shouldBe listOf(atFrom)
    }

    @Test
    fun `the same validity is ordered by the request id`() {
        val folio = billing.openFolio()
        val ids = List(3) { deposit(folio, "TEF", "AUTHORIZED", FROM.plusSeconds(MINUTE)) }

        expiring(*ids.toTypedArray()).map { it.id.value } shouldBe ids.sortedBy { it.toString() }
    }

    @Test
    fun `a Smart POS authorization with the release already requested is never listed, in the window or expired`() {
        val folio = billing.openFolio()
        val inWindow = deposit(folio, "SMART_POS", "AUTHORIZED", FROM.plusSeconds(HOUR), releaseRequested = true)
        val expired = deposit(folio, "SMART_POS", "AUTHORIZED", PAST, releaseRequested = true)
        val holding = deposit(folio, "SMART_POS", "AUTHORIZED", PAST)

        expiring(inWindow, expired, holding).map { it.id.value } shouldBe listOf(holding)
    }

    @Test
    fun `an expired TEF authorization is never listed`() {
        val folio = billing.openFolio()
        val expired = deposit(folio, "TEF", "AUTHORIZED", PAST)
        val live = deposit(folio, "TEF", "AUTHORIZED", FROM.plusSeconds(HOUR))

        expiring(expired, live).map { it.id.value } shouldBe listOf(live)
    }

    @Test
    fun `an authorization that is not a deposit request and the ones not authorized are never listed`() {
        val folio = billing.openFolio()
        val noRequest = deposit(folio, "TEF", "AUTHORIZED", FROM.plusSeconds(HOUR), withRequest = false)
        val pending = deposit(folio, "TEF", "PENDING", null)
        val declined = deposit(folio, "TEF", "DECLINED", null)
        val captured = deposit(folio, "TEF", "CAPTURED", FROM.plusSeconds(HOUR))
        val released = deposit(folio, "SMART_POS", "RELEASED", PAST)
        val kept = deposit(folio, "TEF", "AUTHORIZED", FROM.plusSeconds(HOUR))

        expiring(noRequest, pending, declined, captured, released, kept).map { it.id.value } shouldBe listOf(kept)
    }

    @Test
    fun `the listed type carries no card data`() {
        IntegratedDepositExpiry::class.java.declaredFields
            .filterNot { it.isSynthetic }
            .map { it.name }
            .toSet() shouldBe setOf("id", "folioId", "mode", "status", "validUntil")
    }

    /** Os de [BillingApi.cardAuthorizationRequestsExpiring] na janela, só dos ids de [mine] (banco compartilhado). */
    private fun expiring(vararg mine: UUID): List<IntegratedDepositExpiry> =
        billingApi.cardAuthorizationRequestsExpiring(FROM, TO).filter { it.id.value in mine }

    /**
     * Cria a pré-autorização no `payments` e, com [withRequest], o pedido de caução dela no `billing`; devolve o id do
     * pedido (ou o da pré-autorização, sem pedido). Com [releaseRequested], o Smart POS já tem o cancelamento pedido.
     */
    @Suppress("LongParameterList") // uma coluna por parâmetro
    private fun deposit(
        folio: UUID,
        mode: String,
        status: String,
        validUntil: Instant?,
        releaseRequested: Boolean = false,
        withRequest: Boolean = true,
    ): UUID {
        val authorization = insertAuthorization(mode, status, validUntil)
        if (mode == "SMART_POS") insertTerminal(authorization)
        if (releaseRequested) insertProviderRequest(authorization, "CANCEL_TERMINAL_AUTHORIZATION")
        if (!withRequest) return authorization
        val request = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO billing.card_authorization_request (id, folio_id, card_authorization_id, amount,
                    requested_by, requested_at)
                VALUES (:id, :folio, :authorization, 10.00, :by, now())
                """.trimIndent(),
            ).param("id", request)
            .param("folio", folio)
            .param("authorization", authorization)
            .param("by", UuidV7.generate())
            .update()
        return request
    }

    private fun insertAuthorization(
        mode: String,
        status: String,
        validUntil: Instant?,
    ): UUID {
        val id = UuidV7.generate()
        val approved = validUntil != null
        val captured = if (status == "CAPTURED") "10.00" else "0.00"
        val released = if (status == "RELEASED") "10.00" else "0.00"
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, nsu, provider_payment_id, captured_amount, released_amount, created_at,
                    updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, :mode, :status,
                    now() + interval '15 minutes', :validUntil, :terminal, :nsu, :providerPayment, $captured, $released, now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("mode", mode)
            .param("status", status)
            .param("validUntil", validUntil?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("terminal", if (approved) "POS-1" else null, Types.VARCHAR)
            .param("nsu", if (approved && mode == "TEF") tefNsu() else null, Types.VARCHAR)
            .param("providerPayment", if (approved && mode == "SMART_POS") smartPosPayment() else null, Types.VARCHAR)
            .update()
        return id
    }

    private fun tefNsu(): String = "N" + (1..NSU_LETTERS).map { ('A'..'Z').random() }.joinToString("")

    private fun smartPosPayment(): String = "PAY" + (1..NSU_LETTERS).map { ('A'..'Z').random() }.joinToString("")

    private fun insertTerminal(authorization: UUID) {
        insertProviderRequest(authorization, "START_TERMINAL_AUTHORIZATION")
        jdbc
            .sql(
                """
                INSERT INTO payments.terminal_authorization (authorization_id, terminal_alias, terminal_ref,
                    next_check_at, checks, created_at)
                VALUES (:authorization, 'POS-1', 'PAX_A910__SMARTPOS1234567890', now(), 0, now())
                """.trimIndent(),
            ).param("authorization", authorization)
            .update()
    }

    private fun insertProviderRequest(
        authorization: UUID,
        operation: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, card_authorization_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, :operation, 'FAKE_PSP', :authorization, :reference, 'PENDING', 0,
                    now(), false, now(), now(), 0)
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("operation", operation)
            .param("authorization", authorization)
            .param("reference", (1..REFERENCE_LETTERS).map { ('a'..'z').random() }.joinToString(""))
            .update()
    }

    private companion object {
        const val MINUTE = 60L
        const val HOUR = 3600L
        const val NSU_LETTERS = 10
        const val REFERENCE_LETTERS = 32
        val PAST: Instant = Instant.parse("2000-01-01T00:00:00Z")
        val FROM: Instant = Instant.parse("2090-01-01T00:00:00Z")
        val TO: Instant = Instant.parse("2090-01-02T00:00:00Z")
    }
}
