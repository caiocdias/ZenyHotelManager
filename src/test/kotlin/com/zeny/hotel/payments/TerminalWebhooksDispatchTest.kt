package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.application.TerminalAuthorizationNotices
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.application.TerminalWebhooks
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
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * O despacho do webhook do terminal (D1 da E22 do M7), sem banco: o principal precisa ser do realm e da credencial do
 * provedor do caminho (senão `403`, sem marcar nada); os ids repetidos marcam uma vez e os fora do formato de order
 * nada; com o executor cheio, o excedente fica marcado para o job e nada lança; a intenção já na fila não entra de novo
 * e sai quando a verificação acaba, mesmo falhando.
 */
class TerminalWebhooksDispatchTest {
    private val credential = UUID.randomUUID()
    private val principal = ServicePrincipal("payments-webhook", credential, "1")
    private val now = Instant.parse("2026-11-27T12:00:00Z")
    private val settings = mockk<PaymentProviderSettingsStore>()
    private val operations = mockk<TerminalOperationStore>()
    private val checks = mockk<TerminalOperationChecks>()
    private val intentIds = List(2) { PaymentIntentId(UuidV7.generate()) }

    init {
        every { settings.webhookProviderOf(credential) } returns FAKE
        every { operations.markRequested(FAKE, ORDER_A, now) } returns listOf(intentIds[0])
        every { operations.markRequested(FAKE, ORDER_B, now) } returns listOf(intentIds[1])
        every { checks.check(any()) } returns TerminalCheckOutcome.StillPending
    }

    @Test
    fun `repeated order ids are marked once and the ones outside the order format are ignored`() {
        webhooks(Executor { it.run() }).receive(principal, FAKE, listOf(ORDER_A, ORDER_A, "txid-de-pix", "ord1", ""))

        verify(exactly = 1) { operations.markRequested(FAKE, ORDER_A, now) }
        verify(exactly = 1) { checks.check(intentIds[0]) }
        confirmVerified(operations)
    }

    @Test
    fun `a full executor leaves the excess marked for the job and the notice is still accepted`() {
        var accepted = false
        val oneThenRejecting =
            Executor {
                if (accepted) throw RejectedExecutionException("fila cheia")
                accepted = true
                it.run()
            }

        webhooks(oneThenRejecting).receive(principal, FAKE, listOf(ORDER_A, ORDER_B))

        verify(exactly = 1) { checks.check(intentIds[0]) }
        verify(exactly = 0) { checks.check(intentIds[1]) }
        // Só a marcação: nada limpa o aviso do excedente.
        verify(exactly = 1) { operations.markRequested(FAKE, ORDER_B, now) }
    }

    @Test
    fun `an intent already queued is not queued again, and is released when its check ends, even failing`() {
        val queued = mutableListOf<Runnable>()
        every { checks.check(intentIds[0]) } throws IllegalStateException("falha de teste")
        val webhooks = webhooks { queued += it }

        repeat(3) { webhooks.receive(principal, FAKE, listOf(ORDER_A)) }

        queued.size shouldBe 1
        queued.single().run()
        verify(exactly = 1) { checks.check(intentIds[0]) }

        webhooks.receive(principal, FAKE, listOf(ORDER_A))

        queued.size shouldBe 2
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
            shouldThrow<PermissionDeniedException> {
                webhooks(Executor { it.run() }).receive(who, code, listOf(ORDER_A))
            }
        }

        verify { operations wasNot Called }
        verify { checks wasNot Called }
    }

    private fun webhooks(executor: Executor) =
        TerminalWebhooks(
            settings,
            operations,
            checks,
            executor,
            Clock.fixed(now, ZoneOffset.UTC),
            mockk<PlatformTransactionManager>(relaxed = true),
            mockk<TerminalAuthorizationNotices>(relaxed = true),
        )

    private companion object {
        val FAKE = PaymentProviderCode("FAKE_PSP")
        const val ORDER_A = "ORD01J9ABCDEFG0123456789"
        const val ORDER_B = "ORD01J9ABCDEFG0123456788"
    }
}
