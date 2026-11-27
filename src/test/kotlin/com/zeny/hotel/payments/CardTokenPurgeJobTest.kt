package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.CardTokens
import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.payments.infrastructure.CardTokenPurgeJob
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.reset
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O expurgo pelo teto do token de cartão (D3 da E20 do M7; o job `payments-card-token-purge`): o token ativo vira
 * `PURGED`, com o token e o titular apagados, só depois do fim da validade **no fuso do hotel** mais a retenção
 * (`zeny.payments.card-tokens.retention`), uma vez, com a trilha do sistema; uma exceção num token não para os outros.
 * Sob a trava `payments-card-token-purge`, adiado nos testes; o relógio é controlado.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList") // os beans do job e do apoio
class CardTokenPurgeJobTest(
    @Autowired private val job: CardTokenPurgeJob,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotel: HotelApi,
    @Autowired private val properties: PaymentsProperties,
    @Value("\${zeny.payments.card-tokens.purge.initial-delay}") private val initialDelay: Duration,
) : FakePspIntegrationTest() {
    private val support = CardTokenTestSupport(jdbc)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo lateinit
    @MockitoSpyBean
    private lateinit var tokens: CardTokens

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        reset(tokens)
    }

    @Test
    fun `a token is purged once, only after the end of its validity in the hotel time zone plus the retention`() {
        val owner = support.owner()
        val view = registerExpiringThisMonth(owner)
        val ceiling = ceilingOf(view)
        val retention = properties.cardTokens.retention
        retention shouldBe Duration.ofDays(RETENTION_DAYS)

        advanceTo(ceiling.minusSeconds(1))
        purgeOthers(listOf(view.id))
        job.run()
        payments.cardTokens(owner).single().status shouldBe CardTokenStatus.ACTIVE
        // O hotel (America/Sao_Paulo) está atrás de UTC: pelo teto em UTC, o token já teria sido expurgado aqui.
        hotel
            .timezone()
            .rules
            .getOffset(ceiling)
            .totalSeconds shouldBeLessThan 0
        val utcCeiling = CardToken.validUntil(view.expiryYear, view.expiryMonth, ZoneOffset.UTC) + retention
        utcCeiling shouldBeLessThan clock.instant()

        advanceTo(ceiling)
        purgeOthers(listOf(view.id))
        job.run()

        val purged = payments.cardTokens(owner).single()
        purged.status shouldBe CardTokenStatus.PURGED
        purged.holderName.shouldBeNull()
        purged.endedAt shouldBe clock.instant().truncatedTo(ChronoUnit.MICROS)
        support.row(view.id).let {
            it.token.shouldBeNull()
            it.holder.shouldBeNull()
        }
        val trail = trail(view.id)
        trail shouldHaveSize 1
        trail.single().userId.shouldBeNull()
        trail.single().after.shouldNotBeNull()

        job.run()
        trail(view.id) shouldHaveSize 1
        payments.cardTokens(owner).single().status shouldBe CardTokenStatus.PURGED
    }

    @Test
    fun `a token with a deadline by the end of its owner is purged at the deadline, not before`() {
        val owner = support.owner()
        val view = payments.registerCardToken(support.newCardToken(owner))
        val endedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        payments.scheduleCardTokenPurge(owner, endedAt) shouldBe 1
        val deadline = endedAt + properties.cardTokens.retentionAfterEnd
        properties.cardTokens.retentionAfterEnd shouldBe Duration.ofDays(RETENTION_DAYS)
        // O teto pela validade (2030) ainda está longe: só o prazo pelo fim do dono vale aqui.
        (ceilingOf(view) > deadline) shouldBe true

        advanceTo(deadline.minus(1, ChronoUnit.MICROS))
        purgeOthers(listOf(view.id))
        job.run()
        support.status(view.id) shouldBe CardTokenStatus.ACTIVE

        advanceTo(deadline)
        purgeOthers(listOf(view.id))
        job.run()
        support.status(view.id) shouldBe CardTokenStatus.PURGED
        support.row(view.id).let {
            it.token.shouldBeNull()
            it.holder.shouldBeNull()
        }
        trail(view.id) shouldHaveSize 1
        trail(view.id).single().userId.shouldBeNull()
    }

    @Test
    fun `an exception on one token does not stop the others`() {
        val broken = registerExpiringThisMonth(support.owner())
        val healthy = registerExpiringThisMonth(support.owner())
        advanceTo(maxOf(ceilingOf(broken), ceilingOf(healthy)))
        purgeOthers(listOf(broken.id, healthy.id))
        doThrow(IllegalStateException("falha de teste")).`when`(tokens).purge(broken.id)

        job.run()

        payments.cardTokens(broken.owner).single().status shouldBe CardTokenStatus.ACTIVE
        payments.cardTokens(healthy.owner).single().status shouldBe CardTokenStatus.PURGED
    }

    @Test
    fun `a token whose holder does not decrypt is purged and does not stop the others`() {
        val unreadable = registerExpiringThisMonth(support.owner())
        val healthy = registerExpiringThisMonth(support.owner())
        // A chave do titular saiu do anel (a rotação da M8 E15): o cifrado tem o formato do banco, mas não decifra.
        jdbc
            .sql("UPDATE payments.card_token SET holder_ciphertext = :holder WHERE id = :id")
            .param("holder", UNREADABLE_CIPHERTEXT)
            .param("id", unreadable.id.value)
            .update() shouldBe 1
        advanceTo(maxOf(ceilingOf(unreadable), ceilingOf(healthy)))
        purgeOthers(listOf(unreadable.id, healthy.id))

        job.run()

        support.status(unreadable.id) shouldBe CardTokenStatus.PURGED
        support.status(healthy.id) shouldBe CardTokenStatus.PURGED
        support.row(unreadable.id).holder.shouldBeNull()
        trail(unreadable.id) shouldHaveSize 1
    }

    @Test
    fun `the job is scheduled by the card token properties, locked by name and deferred in tests`() {
        val method = CardTokenPurgeJob::class.java.getMethod("run")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.payments.card-tokens.purge.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.payments.card-tokens.purge.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "payments-card-token-purge"
        lock.name shouldBe CardTokenPurgeJob.LOCK_NAME
        lock.lockAtMostFor shouldBe "PT10M"
        initialDelay shouldBe Duration.ofHours(24)
        properties.cardTokens.purge.interval shouldBe Duration.ofHours(1)
        properties.cardTokens.purge.batchSize shouldBe 50
    }

    /** Um token cuja validade é o mês corrente do relógio, no fuso do hotel (vale até o fim dele). */
    private fun registerExpiringThisMonth(owner: CardTokenOwner): CardTokenView {
        val month = YearMonth.from(clock.instant().atZone(hotel.timezone()))
        return payments.registerCardToken(support.newCardToken(owner, month = month.monthValue, year = month.year))
    }

    private fun ceilingOf(view: CardTokenView): Instant =
        CardToken.validUntil(view.expiryYear, view.expiryMonth, hotel.timezone()) + properties.cardTokens.retention

    private fun advanceTo(instant: Instant) {
        clock.advance(Duration.between(clock.instant(), instant))
    }

    /** Expurga, antes do job, os tokens devidos de outros testes (o banco é compartilhado e o lote é limitado). */
    private fun purgeOthers(mine: List<CardTokenId>) {
        val cutoff = CardToken.ceilingCutoff(clock.instant(), hotel.timezone(), properties.cardTokens.retention)
        support.due(clock.instant(), cutoff).filter { it !in mine }.forEach { tokens.purge(it) }
    }

    private fun trail(id: CardTokenId): List<TrailRow> =
        jdbc
            .sql(
                "SELECT user_id, CAST(after_state AS text) FROM audit.audit_entry " +
                    "WHERE action = 'payments.card-token.purge' AND entity_id = :id",
            ).param("id", id.value.toString())
            .query { rs, _ -> TrailRow(rs.getObject(1, UUID::class.java), rs.getString(2)) }
            .list()

    private data class TrailRow(
        val userId: UUID?,
        val after: String?,
    )

    private companion object {
        const val RETENTION_DAYS = 30L
        const val UNREADABLE_CIPHERTEXT = "v1:retired-key:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    }
}
