package com.zeny.hotel.testsupport

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.awaitility.core.ConditionTimeoutException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/**
 * Espera os listeners do inventário do `reservations` (M4 E05), o da marca de realocação (E10), os da submissão à
 * FNRH (M5 E08) e os da retenção do token de cartão (M7 E20) terminarem: a criação, a troca de tipo, a desativação e a
 * reativação de UH e cada OOO disparam um listener assíncrono que abre uma transação de escrita para refazer os
 * contadores (e o fim e a reativação da reserva, um que acerta o prazo de expurgo dos tokens). Enquanto ela está
 * aberta, o download da sincronização offline
 * (H6 do M2) não serve nenhuma mudança confirmada depois de ela começar (o cursor só anda até as transações
 * terminadas), então um teste que baixa logo depois de mexer numa UH, ou logo depois de outro teste que mexeu, veria
 * o download incompleto. Chame antes de todo download e no `@BeforeEach` dos testes da sincronização.
 *
 * Conta as publicações do outbox desses listeners ainda não concluídas (sem as `FAILED`, que já saíram de execução);
 * a conclusão é gravada na transação do listener, então zero = nenhuma transação deles aberta.
 */
object InventoryListenersQuiescence {
    private val timeout: Duration = Duration.ofSeconds(30)

    fun await(jdbc: JdbcClient) {
        try {
            await().atMost(timeout).pollInterval(Duration.ofMillis(POLL_MILLIS)).until { pending(jdbc) == 0 }
        } catch (expired: ConditionTimeoutException) {
            withClue("listeners do inventário ainda em execução depois de $timeout: ${expired.message}") {
                pending(jdbc) shouldBe 0
            }
        }
    }

    private fun pending(jdbc: JdbcClient): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication WHERE completion_date IS NULL " +
                    "AND status IS DISTINCT FROM 'FAILED' AND (listener_id LIKE :inventory " +
                    "OR listener_id LIKE :marks OR listener_id LIKE :fnrh OR listener_id LIKE :cardTokens)",
            ).param("inventory", "%reservations.application.InventoryListeners%")
            .param("marks", "%reservations.application.ReallocationListener%")
            .param("fnrh", "%fnrh.application.FnrhSubmissionListeners%")
            .param("cardTokens", "%reservations.application.ReservationCardTokenRetention%")
            .query(Int::class.java)
            .single()

    private const val POLL_MILLIS = 50L
}
