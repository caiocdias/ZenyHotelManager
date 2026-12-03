package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * A leitura das pré-autorizações de cartão a rever (D4 da M7 E28): só as gravadas `AUTHORIZED` com `valid_until`
 * antes de `to` e, no TEF, a partir de `from` (a TEF vencida o emissor já liberou); a Smart POS vencida vem sempre
 * (segura valor até ser liberada), lida `EXPIRED`; em ordem de validade e id, até o limite; as `PENDING`, `CAPTURED`,
 * `RELEASED` e `DECLINED` nunca vêm. O banco é compartilhado: cada cenário confere só os ids
 * que criou.
 */
@IntegrationTest
class CardAuthorizationsExpiringTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `only the stored AUTHORIZED ones before the bound come, ordered by validity then id`() {
        val past = insert("AUTHORIZED", PAST, "SMART_POS")
        val pastTef = insert("AUTHORIZED", PAST)
        val beforeFromTef = insert("AUTHORIZED", FROM.minusSeconds(1))
        val atFromTef = insert("AUTHORIZED", FROM)
        val inWindowSmartPos = insert("AUTHORIZED", FROM.plusSeconds(MINUTE), "SMART_POS")
        val later = insert("AUTHORIZED", FUTURE.plusSeconds(HOUR))
        val sooner = insert("AUTHORIZED", FUTURE)
        val atBound = insert("AUTHORIZED", BOUND)
        val afterBound = insert("AUTHORIZED", BOUND.plusSeconds(1))
        val pending = insert("PENDING", null)
        val declined = insert("DECLINED", null)
        val captured = insert("CAPTURED", FUTURE)
        val released = insert("RELEASED", FUTURE)
        val mine =
            setOf(
                past,
                pastTef,
                beforeFromTef,
                atFromTef,
                inWindowSmartPos,
                later,
                sooner,
                atBound,
                afterBound,
                pending,
                declined,
                captured,
                released,
            )

        val read = payments.cardAuthorizationsToReview(FROM, BOUND, LIMIT).filter { it.id.value in mine }

        read.map { it.id.value } shouldBe listOf(past, atFromTef, inWindowSmartPos, sooner, later)
        read.map { it.status } shouldBe
            listOf(
                CardAuthorizationStatus.EXPIRED,
                CardAuthorizationStatus.AUTHORIZED,
                CardAuthorizationStatus.AUTHORIZED,
                CardAuthorizationStatus.AUTHORIZED,
                CardAuthorizationStatus.AUTHORIZED,
            )
        read.map { it.mode } shouldBe
            listOf(CardMode.SMART_POS, CardMode.TEF, CardMode.SMART_POS, CardMode.TEF, CardMode.TEF)
        read.map { it.validUntil } shouldBe
            listOf(PAST, FROM, FROM.plusSeconds(MINUTE), FUTURE, FUTURE.plusSeconds(HOUR))
    }

    @Test
    fun `the same validity is ordered by id and the limit cuts the list after the order`() {
        val validUntil = FUTURE.plusSeconds(DAY)
        val ids = List(3) { insert("AUTHORIZED", validUntil) }.sortedBy { it.toString() }

        val all = payments.cardAuthorizationsToReview(FROM, validUntil.plusSeconds(1), BIG_LIMIT)
        all.filter { it.id.value in ids }.map { it.id.value } shouldBe ids

        val firstTwo = payments.cardAuthorizationsToReview(FROM, validUntil.plusSeconds(1), all.size - 1)
        firstTwo.size shouldBe all.size - 1
        firstTwo shouldBe all.dropLast(1)
        payments.cardAuthorizationsToReview(FROM, validUntil.plusSeconds(1), 1).size shouldBe 1
    }

    /** Libera as `AUTHORIZED` que o cenário criou: a Smart POS vencida vem sempre e não pode sobrar para os outros. */
    @AfterEach
    fun releaseOwnRows() {
        created.forEach {
            jdbc
                .sql(
                    "UPDATE payments.card_authorization SET status = 'RELEASED', released_amount = amount " +
                        "WHERE id = :id AND status = 'AUTHORIZED'",
                ).param("id", it)
                .update()
        }
        created.clear()
    }

    private val created = mutableListOf<UUID>()

    private fun insert(
        status: String,
        validUntil: Instant?,
        mode: String = "TEF",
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
            .param("terminal", if (approved) "T-01" else null, Types.VARCHAR)
            .param("nsu", if (approved && mode == "TEF") letters("N") else null, Types.VARCHAR)
            .param("providerPayment", if (approved && mode == "SMART_POS") letters("PAY") else null, Types.VARCHAR)
            .update()
        created += id
        return id
    }

    private fun letters(prefix: String): String = prefix + (1..LETTERS).map { ('A'..'Z').random() }.joinToString("")

    private companion object {
        const val HOUR = 3600L
        const val DAY = 86_400L
        const val LETTERS = 10
        const val MINUTE = 60L
        const val LIMIT = 1000
        const val BIG_LIMIT = 100_000
        val PAST: Instant = Instant.parse("2000-01-01T00:00:00Z")
        val FROM: Instant = Instant.parse("2090-01-01T00:00:00Z")
        val FUTURE: Instant = Instant.parse("2090-01-01T10:00:00Z")
        val BOUND: Instant = Instant.parse("2090-01-01T20:00:00Z")
    }
}
