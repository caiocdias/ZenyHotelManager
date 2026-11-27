package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldCipher
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

/**
 * O token de cartão para garantia pela [PaymentsApi] (D1 e D2 da E20 do M7), contra o `FAKE_PSP` como provedor de
 * cartão: o registro grava só o token e o titular cifrados (e decifráveis pelo `FieldCipher`), com o provedor e o
 * ambiente da conexão; a leitura, a trilha, o log e os `toString` nunca trazem o token, e a trilha e os `toString`
 * nunca o titular; o PAN no token (com qualquer separador da regra) ou no titular é `CARD_NUMBER_NOT_ACCEPTED`, os
 * outros formatos e o cartão vencido no fuso do hotel são `PAYMENT_CARD_TOKEN_INVALID` com o campo, e sem provedor de
 * cartão é `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`, sem gravar nada; a remoção apaga o token e o titular, e a de outro
 * dono e a repetida são recusadas com `code` estável. O relógio é o controlado (o contexto é o do
 * `CardTokenConcurrencyTest`, que o adianta).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@ExtendWith(OutputCaptureExtension::class)
class CardTokensTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val cipher: FieldCipher,
    @Autowired private val hotel: HotelApi,
    @Autowired private val clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = CardTokenTestSupport(jdbc)

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    fun `a registered token is stored encrypted with the provider and environment and read back without the token`(
        output: CapturedOutput,
    ) {
        val owner = support.owner()
        val token = support.newToken()
        val logStart = output.all.length
        val before = clock.instant()

        val view = payments.registerCardToken(support.newCardToken(owner, token = token))

        view.owner shouldBe owner
        view.provider shouldBe FAKE_PSP
        view.environment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        view.brand shouldBe "VISA"
        view.last4 shouldBe "1234"
        view.holderName shouldBe HOLDER
        view.expiryMonth shouldBe CardTokenTestSupport.EXPIRY_MONTH
        view.expiryYear shouldBe CardTokenTestSupport.EXPIRY_YEAR
        view.status shouldBe CardTokenStatus.ACTIVE
        view.purgeAfter.shouldBeNull()
        view.endedAt.shouldBeNull()
        (view.createdAt >= before.minusSeconds(1)) shouldBe true
        payments.cardTokens(owner) shouldBe listOf(view)

        val row = support.row(view.id)
        row.token.shouldNotBeNull() shouldNotContain token
        row.holder.shouldNotBeNull() shouldNotContain HOLDER
        cipher.decrypt(row.token) shouldBe token
        cipher.decrypt(row.holder) shouldBe HOLDER
        assertSoftly {
            listOf(view.toString(), support.newCardToken(owner, token = token).toString()).forEach {
                it shouldNotContain token
                it shouldNotContain HOLDER
            }
            support.trail("payments.card-token.register", view.id).forEach {
                it shouldNotContain token
                it shouldNotContain HOLDER
            }
            support.trail("payments.card-token.register", view.id) shouldHaveSize 1
            output.all.substring(logStart) shouldNotContain token
            output.all.substring(logStart) shouldNotContain HOLDER
        }
    }

    @Test
    fun `the brand and the holder are normalized and the list goes from the newest to the oldest`() {
        val owner = support.owner()
        val first = payments.registerCardToken(support.newCardToken(owner, brand = "  american  express "))
        val second = payments.registerCardToken(support.newCardToken(owner, holder = "  Ana   Lúcia  "))
        payments.registerCardToken(support.newCardToken(support.owner()))

        first.brand shouldBe "AMERICAN EXPRESS"
        second.holderName shouldBe "Ana Lúcia"
        payments.cardTokens(owner).map { it.id } shouldBe listOf(second.id, first.id)
        payments.cardTokens(support.owner()).shouldBeEmpty()
    }

    @Test
    fun `a card number in the token, with any separator of the rule, or in the holder is refused without an echo`() {
        val owner = support.owner()
        val tokens =
            listOf(
                "4111111111111111",
                "4111 1111 1111 1111",
                "4111-1111-1111-1111",
                "4111_1111_1111_1111",
                "4111.1111.1111.1111",
                "4111:1111:1111:1111",
                "4111-1111-1111-1111-123",
                "41111111111111111228",
                "tok_4111111111111111",
                "1234567890123",
            )

        assertSoftly {
            tokens.forEach { pan ->
                withClue(pan) {
                    val refused = shouldThrow<InvalidInputException> { support.newCardToken(owner, token = pan) }
                    refused.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
                    refused.violations.single().field shouldBe "token"
                    refused.message shouldNotContain pan
                }
            }
            listOf("4111 1111 1111 1111", "Maria 4111-1111-1111-1111").forEach { pan ->
                withClue(pan) {
                    val refused = shouldThrow<InvalidInputException> { support.newCardToken(owner, holder = pan) }
                    refused.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
                    refused.violations.single().field shouldBe "holderName"
                }
            }
        }
        support.rows(owner) shouldBe 0
    }

    @Test
    fun `a card number followed by the CVV inside the token is refused as a card number`() {
        refusedAsCardNumber("tok_4111111111111111123")
    }

    @Test
    fun `a card number followed by the expiry inside the token is refused as a card number`() {
        refusedAsCardNumber("tok_41111111111111111228")
    }

    @Test
    fun `the other formats are refused with PAYMENT_CARD_TOKEN_INVALID and the field`() {
        val owner = support.owner()
        val invalid =
            listOf(
                "token" to { support.newCardToken(owner, token = "short") },
                "token" to { support.newCardToken(owner, token = "tok with space") },
                "token" to { support.newCardToken(owner, token = "tok/abcdefgh") },
                "token" to { support.newCardToken(owner, token = "t".repeat(256)) },
                "brand" to { support.newCardToken(owner, brand = "VISA1") },
                "brand" to { support.newCardToken(owner, brand = "") },
                "last4" to { support.newCardToken(owner, last4 = "123") },
                "last4" to { support.newCardToken(owner, last4 = "12A4") },
                "holderName" to { support.newCardToken(owner, holder = "Maria 2") },
                "holderName" to { support.newCardToken(owner, holder = "   ") },
                "holderName" to { support.newCardToken(owner, holder = "Maria <script>") },
                "holderName" to { support.newCardToken(owner, holder = "A".repeat(101)) },
                "expiryMonth" to { support.newCardToken(owner, month = 0) },
                "expiryMonth" to { support.newCardToken(owner, month = 13) },
                "expiryYear" to { support.newCardToken(owner, year = 1999) },
                "expiryYear" to { support.newCardToken(owner, year = 2100) },
            )

        assertSoftly {
            invalid.forEachIndexed { index, (field, build) ->
                withClue("$index: $field") {
                    val refused = shouldThrow<InvalidInputException> { build() }
                    refused.code shouldBe PaymentsErrorCodes.PAYMENT_CARD_TOKEN_INVALID
                    refused.violations.single().field shouldBe field
                }
            }
        }
        support.rows(owner) shouldBe 0
    }

    @Test
    fun `an expired card in the hotel time zone is refused and one valid until the end of this month is accepted`() {
        val owner = support.owner()
        val thisMonth = YearMonth.from(clock.instant().atZone(hotel.timezone()))
        val lastMonth = thisMonth.minusMonths(1)

        val refused =
            shouldThrow<InvalidInputException> {
                payments.registerCardToken(
                    support.newCardToken(owner, month = lastMonth.monthValue, year = lastMonth.year),
                )
            }
        refused.code shouldBe PaymentsErrorCodes.PAYMENT_CARD_TOKEN_INVALID
        refused.violations.single().field shouldBe
            if (lastMonth.year < thisMonth.year) "expiryYear" else "expiryMonth"
        support.rows(owner) shouldBe 0

        payments
            .registerCardToken(support.newCardToken(owner, month = thisMonth.monthValue, year = thisMonth.year))
            .status shouldBe CardTokenStatus.ACTIVE
    }

    @Test
    fun `without a card provider with a connection nothing is registered`() {
        val owner = support.owner()
        jdbc.resetFakePspSettings()
        try {
            shouldThrow<BusinessRuleException> { payments.registerCardToken(support.newCardToken(owner)) }
                .code shouldBe PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
            support.rows(owner) shouldBe 0
        } finally {
            iam.enableFakePsp()
        }
    }

    @Test
    fun `removing erases the token and the holder, keeps the card data and is refused for another owner or twice`() {
        val owner = support.owner()
        val token = support.newToken()
        val view = payments.registerCardToken(support.newCardToken(owner, token = token))

        shouldThrow<NotFoundException> { payments.removeCardToken(support.owner(), view.id) }.code shouldBe
            PaymentsErrorCodes.CARD_TOKEN_NOT_FOUND
        shouldThrow<NotFoundException> { payments.removeCardToken(owner, CardTokenId(UuidV7.generate())) }
            .code shouldBe PaymentsErrorCodes.CARD_TOKEN_NOT_FOUND
        support.row(view.id).token.shouldNotBeNull()

        val removed = payments.removeCardToken(owner, view.id)

        removed.status shouldBe CardTokenStatus.REMOVED
        removed.holderName.shouldBeNull()
        removed.endedAt.shouldNotBeNull()
        removed.brand shouldBe view.brand
        removed.last4 shouldBe view.last4
        removed.createdAt shouldBe view.createdAt
        payments.cardTokens(owner) shouldBe listOf(removed)
        support.row(view.id).let {
            it.token.shouldBeNull()
            it.holder.shouldBeNull()
        }
        val trail = support.trail("payments.card-token.remove", view.id)
        trail shouldHaveSize 1
        trail.single() shouldNotContain token
        trail.single() shouldNotContain HOLDER

        shouldThrow<ConflictException> { payments.removeCardToken(owner, view.id) }.code shouldBe
            PaymentsErrorCodes.CARD_TOKEN_NOT_ACTIVE
        support.trail("payments.card-token.remove", view.id) shouldHaveSize 1
    }

    @Test
    fun `the purge is scheduled once for the active tokens of the owner, and cancelling it clears the deadline`() {
        val owner = support.owner()
        val first = payments.registerCardToken(support.newCardToken(owner))
        val second = payments.registerCardToken(support.newCardToken(owner))
        val removed = payments.registerCardToken(support.newCardToken(owner))
        payments.removeCardToken(owner, removed.id)
        val other = payments.registerCardToken(support.newCardToken(support.owner()))
        val endedAt = Instant.parse("2026-12-01T12:00:00.123456789Z")
        val deadline = Instant.parse("2026-12-31T12:00:00.123456Z")

        payments.scheduleCardTokenPurge(owner, endedAt) shouldBe 2

        support.purgeAfter(first.id) shouldBe deadline
        support.purgeAfter(second.id) shouldBe deadline
        support.purgeAfter(removed.id).shouldBeNull()
        support.purgeAfter(other.id).shouldBeNull()
        payments.cardTokens(owner).single { it.id == first.id }.purgeAfter shouldBe deadline
        support.trail("payments.card-token.schedule-purge", first.id).single().let {
            it shouldContain deadline.toString()
            it shouldNotContain HOLDER
        }
        support.trail("payments.card-token.schedule-purge", removed.id).shouldBeEmpty()

        // Idempotente: o token que já tem prazo fica com ele.
        payments.scheduleCardTokenPurge(owner, endedAt.plus(Duration.ofDays(5))) shouldBe 0
        support.purgeAfter(first.id) shouldBe deadline
        support.trail("payments.card-token.schedule-purge", first.id) shouldHaveSize 1
        payments.scheduleCardTokenPurge(support.owner(), endedAt) shouldBe 0

        payments.cancelCardTokenPurge(owner) shouldBe 2

        support.purgeAfter(first.id).shouldBeNull()
        support.purgeAfter(second.id).shouldBeNull()
        support.trail("payments.card-token.cancel-purge", first.id) shouldHaveSize 1
        payments.cancelCardTokenPurge(owner) shouldBe 0
        support.trail("payments.card-token.cancel-purge", first.id) shouldHaveSize 1
        support.status(first.id) shouldBe CardTokenStatus.ACTIVE
    }

    /** O [token] com uma sequência contígua de 13 ou mais dígitos é recusado como PAN, sem eco e sem gravar. */
    private fun refusedAsCardNumber(token: String) {
        val owner = support.owner()
        val refused = shouldThrow<InvalidInputException> { support.newCardToken(owner, token = token) }
        refused.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
        refused.violations.single().field shouldBe "token"
        refused.message shouldNotContain token
        support.rows(owner) shouldBe 0
    }

    private companion object {
        const val HOLDER = CardTokenTestSupport.HOLDER
    }
}

/** Apoio dos testes do token de cartão (E20 do M7): o dono, o token novo, a linha gravada e a trilha. */
class CardTokenTestSupport(
    private val jdbc: JdbcClient,
) {
    fun owner(): CardTokenOwner = CardTokenOwner(CardTokenOwnerType.RESERVATION, UuidV7.generate())

    /** Um token do provedor só de letras (nenhuma sequência de dígitos que pareça um PAN). */
    fun newToken(): String = "tok_" + (1..TOKEN_LETTERS).map { ('a'..'z').random() }.joinToString("")

    @Suppress("LongParameterList") // um campo por parâmetro, com os valores válidos como padrão
    fun newCardToken(
        owner: CardTokenOwner,
        token: String = newToken(),
        brand: String = "VISA",
        last4: String = "1234",
        holder: String = HOLDER,
        month: Int = EXPIRY_MONTH,
        year: Int = EXPIRY_YEAR,
    ): NewCardToken = NewCardToken(owner, token, brand, last4, holder, month, year)

    /** Os valores gravados (cifrados) do token e do titular. */
    fun row(id: CardTokenId): Row =
        jdbc
            .sql("SELECT token_ciphertext, holder_ciphertext FROM payments.card_token WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> Row(rs.getString(1), rs.getString(2)) }
            .single()

    /** O prazo de expurgo pelo fim do dono gravado no token. */
    fun purgeAfter(id: CardTokenId): Instant? =
        jdbc
            .sql("SELECT purge_after FROM payments.card_token WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> Optional.ofNullable(rs.getObject(1, OffsetDateTime::class.java)?.toInstant()) }
            .single()
            .orElse(null)

    /** A situação gravada do token (sem decifrar nada). */
    fun status(id: CardTokenId): CardTokenStatus =
        jdbc
            .sql("SELECT status FROM payments.card_token WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> CardTokenStatus.valueOf(rs.getString(1)) }
            .single()

    /**
     * Os tokens ativos devidos ao expurgo em [now] (o teto pelo mês de corte [ceilingCutoff] ou o prazo pelo fim do
     * dono), de todos os testes: o banco é compartilhado e o lote do job é limitado.
     */
    fun due(
        now: Instant,
        ceilingCutoff: Int,
    ): List<CardTokenId> =
        jdbc
            .sql(
                "SELECT id FROM payments.card_token WHERE status = 'ACTIVE' " +
                    "AND ((expiry_year * 12 + expiry_month) < :cutoff OR purge_after <= :now)",
            ).param("cutoff", ceilingCutoff)
            .param("now", now.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> CardTokenId(checkNotNull(rs.getObject("id", UUID::class.java))) }
            .list()

    /** Quantos tokens o dono tem gravados. */
    fun rows(owner: CardTokenOwner): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.card_token WHERE owner_type = :type AND owner_id = :id")
            .param("type", owner.type.name)
            .param("id", owner.id)
            .query(Int::class.java)
            .single()

    /** As entradas da trilha da [action] para o token, com o tipo, o ator e os retratos em texto. */
    fun trail(
        action: String,
        id: CardTokenId,
    ): List<String> =
        jdbc
            .sql(
                "SELECT concat(entity_type, ' ', CAST(before_state AS text), ' ', CAST(after_state AS text)) " +
                    "FROM audit.audit_entry WHERE action = :action AND entity_id = :id ORDER BY occurred_at, id",
            ).param("action", action)
            .param("id", id.value.toString())
            .query(String::class.java)
            .list()
            .filterNotNull()

    data class Row(
        val token: String?,
        val holder: String?,
    )

    companion object {
        const val HOLDER = "Maria José d'Ávila-Souza"
        const val EXPIRY_MONTH = 12
        const val EXPIRY_YEAR = 2030
        private const val TOKEN_LETTERS = 24
    }
}
