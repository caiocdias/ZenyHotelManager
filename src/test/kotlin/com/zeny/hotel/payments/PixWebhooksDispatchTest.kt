package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.application.PixWebhooks
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.PermissionDeniedException
import com.zeny.hotel.shared.ServicePrincipal
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * O despacho do webhook Pix (D5 da E02 do M7), sem banco: o principal precisa ser do realm e da credencial do provedor
 * do caminho (senão `403`, sem marcar nada); os txids repetidos marcam uma vez; com o executor cheio, o excedente fica
 * marcado (`requested_at`) para o job e nada lança; uma verificação que falha não derruba o aviso.
 */
class PixWebhooksDispatchTest {
    private val credential = UUID.randomUUID()
    private val principal = ServicePrincipal("payments-webhook", credential, "1")
    private val now = Instant.parse("2026-11-23T12:00:00Z")
    private val settings = mockk<PaymentProviderSettingsStore>()
    private val charges = mockk<PixChargeStore>()
    private val checks = mockk<PixChargeChecks>()
    private val ids = List(3) { PaymentIntentId(UuidV7.generate()) }

    init {
        every { settings.webhookProviderOf(credential) } returns FAKE
        every { charges.markRequested(FAKE, any(), any(), any()) } returns ids
        every { checks.check(any()) } returns PixCheckOutcome.StillPending
    }

    @Test
    fun `a full executor leaves the excess marked for the job and the notice is still accepted`() {
        val acceptsOne = OneThenRejecting()

        webhooks(
            acceptsOne,
        ).receive(principal, FAKE, listOf("txidaaaaaaaaaaaaaaaaaaaaaaa", "txidbbbbbbbbbbbbbbbbbbbbbbb"))

        verify(exactly = 1) { checks.check(ids[0]) }
        verify(exactly = 0) { checks.check(ids[1]) }
        verify(exactly = 0) { checks.check(ids[2]) }
        // Só a marcação: nada limpa o aviso do excedente.
        verify(exactly = 1) {
            charges.markRequested(
                FAKE,
                setOf("txidaaaaaaaaaaaaaaaaaaaaaaa", "txidbbbbbbbbbbbbbbbbbbbbbbb"),
                now,
                now - Duration.ofDays(1),
            )
        }
        confirmVerified(charges)
    }

    @Test
    fun `repeated txids are marked once`() {
        webhooks(Executor { it.run() }).receive(principal, FAKE, listOf(TXID, TXID, TXID))

        verify(exactly = 1) { charges.markRequested(FAKE, setOf(TXID), now, any()) }
    }

    @Test
    fun `txids outside the charge pattern are ignored, and a lot with none of them marks nothing`() {
        webhooks(Executor { it.run() }).receive(principal, FAKE, listOf("a", "curto123", TXID, "b".repeat(25)))

        verify(exactly = 1) { charges.markRequested(FAKE, setOf(TXID), now, any()) }

        webhooks(Executor { it.run() }).receive(principal, FAKE, listOf("a", "b".repeat(25)))

        confirmVerified(charges)
    }

    @Test
    fun `an intent already queued is not queued again, and is released when its check ends, even failing`() {
        val queued = mutableListOf<Runnable>()
        val holding = Executor { queued += it }
        every { charges.markRequested(FAKE, any(), any(), any()) } returns listOf(ids[0])
        every { checks.check(ids[0]) } throws IllegalStateException("falha de teste")
        val webhooks = webhooks(holding)

        // Avisos repetidos do mesmo txid enquanto a verificação ainda está na fila: uma tarefa só.
        repeat(3) { webhooks.receive(principal, FAKE, listOf(TXID)) }

        queued.size shouldBe 1
        queued.single().run()
        verify(exactly = 1) { checks.check(ids[0]) }

        // Terminada (mesmo com falha), a intenção volta a poder ser enfileirada.
        webhooks.receive(principal, FAKE, listOf(TXID))

        queued.size shouldBe 2
    }

    @Test
    fun `an intent refused by a full executor is released for the next notice`() {
        every { charges.markRequested(FAKE, any(), any(), any()) } returns listOf(ids[0])
        val accepted = mutableListOf<Runnable>()
        var full = true
        val webhooks =
            webhooks(
                Executor {
                    if (full) throw RejectedExecutionException("fila cheia")
                    accepted += it
                },
            )
        webhooks.receive(principal, FAKE, listOf(TXID))
        full = false

        webhooks.receive(principal, FAKE, listOf(TXID))

        accepted.size shouldBe 1
    }

    @Test
    fun `a failing check does not fail the notice nor the other checks`() {
        every { checks.check(ids[0]) } throws IllegalStateException("falha de teste")

        webhooks(Executor { it.run() }).receive(principal, FAKE, listOf(TXID))

        verify(exactly = 1) { checks.check(ids[1]) }
        verify(exactly = 1) { checks.check(ids[2]) }
    }

    @Test
    fun `another provider, an unknown credential or another realm is refused before anything is marked`() {
        val unknown = UUID.randomUUID()
        every { settings.webhookProviderOf(unknown) } returns null

        listOf(
            principal to PaymentProviderCode("OTHER_PSP"),
            ServicePrincipal("payments-webhook", unknown, "1") to FAKE,
            ServicePrincipal("print-agent", credential, "1") to FAKE,
        ).forEach { (who, code) ->
            shouldThrow<PermissionDeniedException> { webhooks(Executor { it.run() }).receive(who, code, listOf(TXID)) }
        }

        verify { charges wasNot Called }
        verify { checks wasNot Called }
    }

    private fun webhooks(executor: Executor) =
        PixWebhooks(
            settings,
            charges,
            checks,
            executor,
            PaymentsProperties(),
            Clock.fixed(now, ZoneOffset.UTC),
            mockk<PlatformTransactionManager>(relaxed = true),
        )

    /** Aceita a primeira tarefa e recusa as demais, como o pool com a fila cheia. */
    private class OneThenRejecting : Executor {
        private var accepted = false

        override fun execute(command: Runnable) {
            if (accepted) throw RejectedExecutionException("fila cheia")
            accepted = true
            command.run()
        }
    }

    private companion object {
        val FAKE = PaymentProviderCode("FAKE_PSP")
        const val TXID = "txidaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
