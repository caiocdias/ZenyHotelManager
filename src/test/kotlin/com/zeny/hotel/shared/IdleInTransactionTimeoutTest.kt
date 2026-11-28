package com.zeny.hotel.shared

import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Concorrência com `idle_in_transaction_session_timeout` (M8 E11): uma transação ociosa além do limite é encerrada pelo
 * servidor e o pool devolve conexão válida depois. O limite da sessão é encurtado com SET (não espera os 60 s).
 */
@IntegrationTest
class IdleInTransactionTimeoutTest(
    @Autowired private val dataSource: DataSource,
) {
    @Test
    fun `transacao ociosa alem do limite e encerrada pelo servidor e o pool volta a entregar conexao valida`() {
        var failed = false
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.execute("SET idle_in_transaction_session_timeout = '300ms'") }
            connection.createStatement().use { it.executeQuery("SELECT 1").close() }
            Thread.sleep(1500)
            try {
                connection.createStatement().use { it.executeQuery("SELECT 1").close() }
            } catch (_: SQLException) {
                failed = true
            }
            runCatching { connection.rollback() }
        }
        failed shouldBe true

        // o pool descarta a conexão morta (ou a valida) e entrega uma sã, já com o timeout de 60 s da sessão nova
        repeat(5) {
            dataSource.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT 1").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBe 1
                    }
                }
            }
        }
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SHOW idle_in_transaction_session_timeout").use { rs ->
                    rs.next()
                    rs.getString(1) shouldBe "1min"
                }
            }
        }
    }
}
