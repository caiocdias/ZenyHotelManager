package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A captura e a liberação ao mesmo tempo na mesma pré-autorização Smart POS (Review Focus 4 da E26 do M7): as duas
 * travam a pré-autorização, então exatamente uma passa e a outra recebe o `409` do contrato; nunca as duas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
class CardCaptureReleaseConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired checks: TerminalAuthorizationChecks,
) : FakePspIntegrationTest() {
    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a capture and a release at the same time let exactly one through and refuse the other with 409`() {
        repeat(ROUNDS) { round ->
            withClue("round $round") {
                val authorized = support.authorized()
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                val (capture, release) =
                    try {
                        val capture =
                            pool.submit(
                                Callable {
                                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    runCatching { support.capture(authorized) }
                                },
                            )
                        val release =
                            pool.submit(
                                Callable {
                                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    runCatching { payments.releaseCardAuthorization(authorized.id) }
                                },
                            )
                        capture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to release.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    } finally {
                        pool.shutdownNow()
                    }

                (capture.isSuccess xor release.isSuccess) shouldBe true
                if (capture.isSuccess) {
                    (release.exceptionOrNull() as ConflictException).code shouldBe
                        PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS
                    support.authorizations.cancelRows(authorized.id) shouldBe emptyList()
                } else {
                    (capture.exceptionOrNull() as ConflictException).code shouldBe
                        PaymentsErrorCodes.CARD_RELEASE_IN_PROGRESS
                    payments.cardAuthorization(authorized.id)?.captureIntentId shouldBe null
                    support.authorizations.cancelRows(authorized.id).size shouldBe 1
                }
                support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
            }
        }
    }

    private companion object {
        const val ROUNDS = 6
        const val TIMEOUT_SECONDS = 30L
    }
}
