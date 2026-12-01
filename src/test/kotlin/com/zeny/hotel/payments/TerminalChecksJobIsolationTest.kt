package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckRun
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/** O job do terminal isola as duas passagens (M2 da revisão da E23 do M7): a falha de uma não pula a outra. */
class TerminalChecksJobIsolationTest {
    private val operations = mockk<TerminalOperationChecks>()
    private val authorizations = mockk<TerminalAuthorizationChecks>()
    private val job = TerminalChecksJob(operations, authorizations)

    @Test
    fun `a failure of the operations pass does not skip the authorizations pass`() {
        every { operations.checkDue() } throws IllegalStateException("falha")
        every { authorizations.checkDue() } returns TerminalCheckRun()

        job.run()

        verify(exactly = 1) { authorizations.checkDue() }
    }

    @Test
    fun `a failure of the authorizations pass does not skip the operations pass`() {
        every { operations.checkDue() } returns TerminalCheckRun()
        every { authorizations.checkDue() } throws IllegalStateException("falha")

        job.run()

        verify(exactly = 1) { operations.checkDue() }
        (TerminalCheckRun(errors = 1) + TerminalCheckRun()).errors shouldBe 1
    }
}
