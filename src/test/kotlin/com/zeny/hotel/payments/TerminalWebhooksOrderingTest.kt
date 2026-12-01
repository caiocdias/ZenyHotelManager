package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.application.TerminalAuthorizationNotices
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.application.TerminalWebhooks
import com.zeny.hotel.shared.ServicePrincipal
import com.zeny.hotel.shared.UuidV7
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Lacuna T1-m3 da E22 do M7: o despacho só acontece depois que a transação da marcação termina (nunca antes do
 * `commit`), e um aviso de order que ninguém marcou (D2 b) não despacha verificação nenhuma.
 */
class TerminalWebhooksOrderingTest {
    private val credential = UUID.randomUUID()
    private val principal = ServicePrincipal("payments-webhook", credential, "1")
    private val now = Instant.parse("2026-11-27T12:00:00Z")
    private val events = mutableListOf<String>()
    private val settings = mockk<PaymentProviderSettingsStore>()
    private val operations = mockk<TerminalOperationStore>()
    private val checks = mockk<TerminalOperationChecks>()
    private val transactions = mockk<PlatformTransactionManager>(relaxed = true)
    private val notices = mockk<TerminalAuthorizationNotices>(relaxed = true)

    init {
        every { settings.webhookProviderOf(credential) } returns FAKE
        every { transactions.commit(any<TransactionStatus>()) } answers { events += "commit" }
    }

    @Test
    fun `the check is dispatched only after the marking transaction commits`() {
        val intent = PaymentIntentId(UuidV7.generate())
        every { operations.markRequested(FAKE, ORDER, now) } answers {
            events += "mark"
            listOf(intent)
        }
        every { checks.check(intent) } answers {
            events += "check"
            TerminalCheckOutcome.StillPending
        }

        webhooks().receive(principal, FAKE, listOf(ORDER))

        events shouldContainExactly listOf("mark", "commit", "check")
    }

    @Test
    fun `an order nobody requested dispatches no check`() {
        every { operations.markRequested(FAKE, ORDER, now) } returns emptyList()

        webhooks().receive(principal, FAKE, listOf(ORDER))

        events shouldContainExactly listOf("commit")
        events.contains("check") shouldBe false
    }

    private fun webhooks() =
        TerminalWebhooks(
            settings,
            operations,
            checks,
            { it.run() },
            Clock.fixed(now, ZoneOffset.UTC),
            transactions,
            notices,
        )

    private companion object {
        val FAKE = PaymentProviderCode("FAKE_PSP")
        const val ORDER = "ORD01J9ABCDEFG0123456789"
    }
}
