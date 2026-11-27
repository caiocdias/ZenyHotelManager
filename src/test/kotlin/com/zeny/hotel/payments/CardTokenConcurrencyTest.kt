package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.CardTokens
import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.YearMonth
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * As transições simultâneas do token de cartão (Review Focus 4 e 5 da E20 do M7), com duas threads reais soltas por
 * uma barreira e sem transação externa: duas remoções (a trava da linha decide: uma remove, a outra dá `409
 * CARD_TOKEN_NOT_ACTIVE`, e só uma entrada na trilha) e a remoção ao mesmo tempo que o expurgo pelo teto (uma transição
 * só, uma entrada na trilha, nunca um `500`); e o prazo de expurgo pelo fim do dono agendado ao mesmo tempo que a
 * remoção (uma transição coerente: o removido antes não ganha prazo).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList") // os beans das transições e do apoio
class CardTokenConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val tokens: CardTokens,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val clock: MutableClock,
    @Autowired jdbc: JdbcClient,
    @Autowired private val hotel: HotelApi,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    private val support = CardTokenTestSupport(jdbc)

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    fun `two simultaneous removals end the token once, with one entry in the trail`() {
        repeat(ROUNDS) {
            val owner = support.owner()
            val view = payments.registerCardToken(support.newCardToken(owner))

            val results =
                race(
                    listOf(
                        { payments.removeCardToken(owner, view.id).status.name },
                        { payments.removeCardToken(owner, view.id).status.name },
                    ),
                )

            results shouldContainExactlyInAnyOrder
                listOf(Result.Done("REMOVED"), Result.Refused(PaymentsErrorCodes.CARD_TOKEN_NOT_ACTIVE.value))
            payments.cardTokens(owner).single().status shouldBe CardTokenStatus.REMOVED
            support.trail("payments.card-token.remove", view.id) shouldHaveSize 1
        }
    }

    @Test
    fun `a removal and the purge at the same time give one transition and one entry in the trail`() {
        val month = YearMonth.from(clock.instant().atZone(hotel.timezone()))
        val views =
            List(ROUNDS) {
                val owner = support.owner()
                payments.registerCardToken(support.newCardToken(owner, month = month.monthValue, year = month.year))
            }
        val ceiling =
            CardToken.validUntil(month.year, month.monthValue, hotel.timezone()) + properties.cardTokens.retention
        clock.advance(Duration.between(clock.instant(), ceiling))

        views.forEach { view ->
            val results =
                race(
                    listOf(
                        { payments.removeCardToken(view.owner, view.id).status.name },
                        { if (tokens.purge(view.id)) "PURGED" else "IGNORED" },
                    ),
                )

            results shouldContainExactlyInAnyOrder
                when (payments.cardTokens(view.owner).single().status) {
                    CardTokenStatus.REMOVED -> {
                        listOf(Result.Done("REMOVED"), Result.Done("IGNORED"))
                    }

                    CardTokenStatus.PURGED -> {
                        listOf(
                            Result.Done("PURGED"),
                            Result.Refused(PaymentsErrorCodes.CARD_TOKEN_NOT_ACTIVE.value),
                        )
                    }

                    CardTokenStatus.ACTIVE -> {
                        error("O token ficou ativo")
                    }
                }
            support.trail("payments.card-token.remove", view.id).size +
                support.trail("payments.card-token.purge", view.id).size shouldBe 1
        }
    }

    @Test
    fun `scheduling the purge and a removal at the same time give one coherent transition`() {
        repeat(ROUNDS) {
            val owner = support.owner()
            val view = payments.registerCardToken(support.newCardToken(owner))

            val results =
                race(
                    listOf(
                        { payments.scheduleCardTokenPurge(owner, clock.instant()).toString() },
                        { payments.removeCardToken(owner, view.id).status.name },
                    ),
                )

            support.status(view.id) shouldBe CardTokenStatus.REMOVED
            support.trail("payments.card-token.remove", view.id) shouldHaveSize 1
            // Agendado antes, o prazo fica no removido; removido antes, o token não ganha prazo nem trilha.
            val scheduled = support.purgeAfter(view.id) != null
            results shouldContainExactlyInAnyOrder
                listOf(Result.Done(if (scheduled) "1" else "0"), Result.Done("REMOVED"))
            support.trail("payments.card-token.schedule-purge", view.id) shouldHaveSize (if (scheduled) 1 else 0)
        }
    }

    /** Roda as [calls] ao mesmo tempo: o resultado de cada uma, ou o código do conflito (outra exceção falha). */
    private fun race(calls: List<() -> String>): List<Result> {
        val barrier = CyclicBarrier(calls.size)
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            calls
                .map { call ->
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            try {
                                Result.Done(call())
                            } catch (conflict: ConflictException) {
                                Result.Refused(conflict.code.value)
                            }
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private sealed interface Result {
        data class Done(
            val outcome: String,
        ) : Result

        data class Refused(
            val code: String,
        ) : Result
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
