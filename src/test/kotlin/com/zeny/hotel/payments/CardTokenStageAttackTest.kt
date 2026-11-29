package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.CardTokens
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador da etapa ao token de cartão (E20 do M7): o ambiente `PRODUCTION` da conexão gravado no token; o
 * fim de um token encerrado (`ended_by`, `ended_at`) imutável para os dois papéis; o expurgo pelo prazo do fim do dono
 * ao mesmo tempo que a limpeza desse prazo (a reativação), que nunca expurga um token cujo prazo já foi limpo; e o
 * prazo e o expurgo em nome do sistema na trilha. O contexto é o do `CardTokensTest`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList") // os beans das transições e do apoio
class CardTokenStageAttackTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val tokens: CardTokens,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired flyway: Flyway,
) : FakePspIntegrationTest() {
    private val support = CardTokenTestSupport(jdbc)
    private val schemaOwner = JdbcClient.create(flyway.configuration.dataSource)

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    fun `a token registered with the card provider in production is stored and read with the production environment`() {
        val owner = support.owner()
        try {
            switchFakePspTo(PaymentProviderEnvironment.PRODUCTION)

            val view = payments.registerCardToken(support.newCardToken(owner))

            view.environment shouldBe PaymentProviderEnvironment.PRODUCTION
            environmentOf(view.id) shouldBe "PRODUCTION"
            payments.cardTokens(owner).single().environment shouldBe PaymentProviderEnvironment.PRODUCTION
        } finally {
            iam.enableFakePsp()
        }
        // De volta à homologação, o token já gravado continua em produção (o ambiente nunca muda).
        val homologation = payments.registerCardToken(support.newCardToken(owner))
        homologation.environment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        payments.cardTokens(owner).map { it.environment } shouldBe
            listOf(PaymentProviderEnvironment.HOMOLOGATION, PaymentProviderEnvironment.PRODUCTION)
    }

    @Test
    fun `the end of a removed or purged token, who ended it and when, never changes for either role`() {
        val removedOwner = support.owner()
        val removed = payments.registerCardToken(support.newCardToken(removedOwner))
        payments.removeCardToken(removedOwner, removed.id)
        val purgedOwner = support.owner()
        val purged = payments.registerCardToken(support.newCardToken(purgedOwner))
        payments.scheduleCardTokenPurge(purgedOwner, clock.instant() - properties.cardTokens.retentionAfterEnd)
        tokens.purge(purged.id) shouldBe true

        val changes =
            listOf(
                "ended_by = gen_random_uuid()",
                "ended_at = ended_at - interval '1 second'",
                "ended_at = NULL",
            )
        assertSoftly {
            listOf("removido" to removed.id, "expurgado" to purged.id).forEach { (label, id) ->
                listOf("dono" to schemaOwner, "aplicação" to jdbc).forEach { (role, client) ->
                    changes.forEach { change ->
                        withClue("$label, $role: $change") {
                            sqlStateOf {
                                client
                                    .sql("UPDATE payments.card_token SET $change WHERE id = :id")
                                    .param("id", id.value)
                                    .update()
                            } shouldNotBe null
                        }
                    }
                }
            }
        }
        // Expurgado pelo sistema: ninguém no fim.
        endedByOf(purged.id).shouldBeNull()
        support.status(removed.id) shouldBe CardTokenStatus.REMOVED
        support.status(purged.id) shouldBe CardTokenStatus.PURGED
    }

    @Test
    fun `the purge by the owner deadline and its clearing at the same time never purge a cleared token`() {
        repeat(ROUNDS) {
            val owner = support.owner()
            val view = payments.registerCardToken(support.newCardToken(owner))
            // Um prazo já vencido: o token é devido ao expurgo só por ele (o teto pela validade está longe).
            payments.scheduleCardTokenPurge(owner, clock.instant() - properties.cardTokens.retentionAfterEnd) shouldBe 1

            val (purged, cleared) =
                race(
                    { tokens.purge(view.id) },
                    { payments.cancelCardTokenPurge(owner) },
                )

            when (support.status(view.id)) {
                CardTokenStatus.PURGED -> {
                    withClue("expurgado antes: a limpeza não acha token ativo") {
                        purged shouldBe true
                        cleared shouldBe 0
                    }
                    support.trail(CANCEL, view.id).size shouldBe 0
                    support.trail(PURGE, view.id).size shouldBe 1
                }

                CardTokenStatus.ACTIVE -> {
                    withClue("limpo antes: o expurgo confere de novo e não expurga") {
                        purged shouldBe false
                        cleared shouldBe 1
                    }
                    support.purgeAfter(view.id).shouldBeNull()
                    support.row(view.id).token.shouldNotBeNull()
                    support.trail(PURGE, view.id).size shouldBe 0
                    support.trail(CANCEL, view.id).size shouldBe 1
                }

                CardTokenStatus.REMOVED -> {
                    error("O token não foi removido por ninguém")
                }
            }
        }
    }

    @Test
    fun `the deadline and the purge without a current actor are recorded in the name of the system`() {
        val owner = support.owner()
        val view = payments.registerCardToken(support.newCardToken(owner))

        payments.scheduleCardTokenPurge(owner, clock.instant() - properties.cardTokens.retentionAfterEnd) shouldBe 1
        tokens.purge(view.id) shouldBe true

        actorsOf(SCHEDULE, view.id) shouldBe listOf(null)
        actorsOf(PURGE, view.id) shouldBe listOf(null)
        endedByOf(view.id).shouldBeNull()
        shouldThrow<ConflictException> { payments.removeCardToken(owner, view.id) }
            .code shouldBe PaymentsErrorCodes.CARD_TOKEN_NOT_ACTIVE
    }

    /**
     * Põe a conexão do `FAKE_PSP` (já ligada) no [environment] direto no banco: a API do falso recusa produção
     * (`PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED`), e o que se confere aqui é só que o registro grava o ambiente da
     * conexão corrente, não um fixo.
     */
    private fun switchFakePspTo(environment: PaymentProviderEnvironment) {
        jdbc
            .sql("UPDATE payments.provider_settings SET environment = :environment WHERE code = 'FAKE_PSP'")
            .param("environment", environment.name)
            .update() shouldBe 1
    }

    private fun environmentOf(id: CardTokenId): String =
        jdbc
            .sql("SELECT environment FROM payments.card_token WHERE id = :id")
            .param("id", id.value)
            .query(String::class.java)
            .single()

    private fun endedByOf(id: CardTokenId): UUID? =
        jdbc
            .sql("SELECT ended_by FROM payments.card_token WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> java.util.Optional.ofNullable(rs.getObject(1, UUID::class.java)) }
            .single()
            .orElse(null)

    private fun actorsOf(
        action: String,
        id: CardTokenId,
    ): List<UUID?> =
        jdbc
            .sql("SELECT user_id FROM audit.audit_entry WHERE action = :action AND entity_id = :id")
            .param("action", action)
            .param("id", id.value.toString())
            .query { rs, _ -> java.util.Optional.ofNullable(rs.getObject(1, UUID::class.java)) }
            .list()
            .map { it.orElse(null) }

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    /** As duas chamadas ao mesmo tempo, soltas por uma barreira, cada uma na própria transação. */
    private fun <A, B> race(
        first: () -> A,
        second: () -> B,
    ): Pair<A, B> {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        return try {
            val a = pool.submit(Callable { barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS).let { first() } })
            val b = pool.submit(Callable { barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS).let { second() } })
            a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to b.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
        const val SCHEDULE = "payments.card-token.schedule-purge"
        const val CANCEL = "payments.card-token.cancel-purge"
        const val PURGE = "payments.card-token.purge"
    }
}
