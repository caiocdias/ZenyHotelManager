package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

/**
 * O registro das chamadas ao `FAKE_PSP` (D10 da E01 do M7): uma linha de log e uma linha em `payments.integration_call`
 * por chamada HTTP, sem credencial, `Authorization`, corpo nem dado pessoal, com a mensagem do provedor saneada; a
 * tabela é *append-only* e a linha fica mesmo quando o chamador desfaz a transação. O banco é compartilhado: cada teste
 * acha as próprias linhas pela referência de correlação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
class FakePspLoggingTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val provider: FakePspPaymentProvider,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) : FakePspIntegrationTest() {
    private val amount = Money.of(BigDecimal("321.00"))

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    private fun rowsOf(correlation: String): List<Map<String, Any?>> =
        jdbc
            .sql("SELECT * FROM payments.integration_call WHERE correlation_ref = :ref ORDER BY id")
            .param("ref", correlation)
            .query()
            .listOfRows()

    @Test
    fun `a success and a failure leave one row each, without credential, authorization, body or payer data`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val correlation = UUID.randomUUID().toString()
        val txid = PaymentIdentifiers.newServerReference()
        FakePspTestServer.stubCreateCharge(txid, "321.00")
        provider.createCharge(NewPixCharge(txid, amount, Duration.ofMinutes(30), correlation))
        FakePspTestServer.reset()
        FakePspTestServer.stubAny(
            403,
            """{"title":"Proibido","detail":"Pagador Maria Souza sem acesso","pixCopiaECola":"00020126-copia"}""",
        )
        shouldThrow<PaymentProviderException> { provider.charge(txid, correlation) }

        val rows = rowsOf(correlation)

        rows shouldHaveSize 2
        rows.map { it["operation"] } shouldBe listOf("createCharge", "charge")
        rows.map { it["outcome"] } shouldBe listOf("SUCCESS", "FORBIDDEN")
        rows.map { it["http_status"] } shouldBe listOf(201, 403)
        rows.map { it["provider"] } shouldBe listOf("FAKE_PSP", "FAKE_PSP")
        rows.map { it["environment"] } shouldBe listOf("HOMOLOGATION", "HOMOLOGATION")
        rows.map { it["remote_ref"] } shouldBe listOf(txid, txid)
        val stored = rows.joinToString { it.values.joinToString() }
        val logs = output.all.substring(start)
        logs shouldContain "createCharge"
        logs shouldContain "FORBIDDEN"
        for (text in listOf(stored, logs)) {
            text shouldNotContain FakePspTestServer.CLIENT_ID
            text shouldNotContain FakePspTestServer.CLIENT_SECRET
            text shouldNotContain FakePspTestServer.bearer.removePrefix("Bearer ")
            text shouldNotContain "Bearer"
            text shouldNotContain "copia"
            text shouldNotContain "chave-do-hotel"
            text shouldNotContain "/cob/"
        }
        stored shouldNotContain "Maria"
    }

    @Test
    fun `an echoed bearer token reaches neither the exception, the log nor the table`(output: CapturedOutput) {
        val start = output.all.length
        val correlation = UUID.randomUUID().toString()
        val token = FakePspTestServer.bearer.removePrefix("Bearer ")
        FakePspTestServer.stubAny(401, """{"detail":"token ${FakePspTestServer.bearer} inválido"}""")

        val e =
            shouldThrow<PaymentProviderException> {
                provider.charge(
                    PaymentIdentifiers.newServerReference(),
                    correlation,
                )
            }

        e.failure shouldBe ProviderFailure.UNAUTHORIZED
        val stored = rowsOf(correlation).joinToString { it.values.joinToString() }
        val logs = output.all.substring(start)
        logs shouldContain "UNAUTHORIZED"
        for (text in listOf(e.message.orEmpty(), logs, stored)) {
            text shouldNotContain FakePspTestServer.bearer
            text shouldNotContain token
            text shouldNotContain FakePspTestServer.CLIENT_ID
            text shouldNotContain FakePspTestServer.CLIENT_SECRET
            text shouldNotContain "inválido"
        }
    }

    @Test
    fun `an echoed payer name reaches neither the exception, the log nor the table`(output: CapturedOutput) {
        val start = output.all.length
        val correlation = UUID.randomUUID().toString()
        FakePspTestServer.stubAny(403, """{"title":"Proibido","detail":"Pagador Maria Souza sem acesso"}""")

        val e =
            shouldThrow<PaymentProviderException> {
                provider.charge(
                    PaymentIdentifiers.newServerReference(),
                    correlation,
                )
            }

        e.failure shouldBe ProviderFailure.FORBIDDEN
        val stored = rowsOf(correlation).joinToString { it.values.joinToString() }
        val logs = output.all.substring(start)
        logs shouldContain "FORBIDDEN"
        for (text in listOf(e.message.orEmpty(), logs, stored)) {
            text shouldNotContain "Maria"
            text shouldNotContain "Souza"
            text shouldNotContain "Proibido"
        }
    }

    @Test
    fun `the exception and the log carry only the operation, the failure and the HTTP status`(output: CapturedOutput) {
        val start = output.all.length
        val correlation = UUID.randomUUID().toString()
        FakePspTestServer.stubAny(
            400,
            """{"title":"Requisição inválida",""" +
                """"detail":"Cliente ${FakePspTestServer.CLIENT_ID}, e-mail ana@example.com"}""",
        )

        val e =
            shouldThrow<PaymentProviderException> {
                provider.createCharge(
                    NewPixCharge(PaymentIdentifiers.newServerReference(), amount, Duration.ofMinutes(5), correlation),
                )
            }

        e.failure shouldBe ProviderFailure.VALIDATION
        e.message shouldBe "Provedor de pagamento: VALIDATION (HTTP 400) em createCharge"
        val line =
            output.all
                .substring(start)
                .lines()
                .single { "createCharge" in it && "VALIDATION" in it }
        line shouldContain "(HTTP 400)"
        line shouldContain "ref $correlation"
        for (text in listOf(e.message.orEmpty(), line)) {
            text shouldNotContain "Requisição"
            text shouldNotContain "Cliente"
            text shouldNotContain "ana@example.com"
            text shouldNotContain "***"
        }
    }

    @Test
    fun `the row is kept when the caller rolls back`() {
        val correlation = UUID.randomUUID().toString()
        val txid = PaymentIdentifiers.newServerReference()
        FakePspTestServer.stubCreateCharge(txid, "321.00")

        transactions.executeWithoutResult { status ->
            provider.createCharge(NewPixCharge(txid, amount, Duration.ofMinutes(30), correlation))
            status.setRollbackOnly()
        }

        rowsOf(correlation) shouldHaveSize 1
    }

    @Test
    fun `the table is append-only, refuses free text in the remote reference and is checked at boot`() {
        val correlation = UUID.randomUUID().toString()
        val txid = PaymentIdentifiers.newServerReference()
        FakePspTestServer.stubCreateCharge(txid, "321.00")
        provider.createCharge(NewPixCharge(txid, amount, Duration.ofMinutes(30), correlation))

        shouldThrowAny {
            jdbc
                .sql("UPDATE payments.integration_call SET outcome = 'SUCCESS' WHERE correlation_ref = :ref")
                .param("ref", correlation)
                .update()
        }
        shouldThrowAny {
            jdbc
                .sql(
                    "DELETE FROM payments.integration_call WHERE correlation_ref = :ref",
                ).param("ref", correlation)
                .update()
        }
        for (remote in listOf("Maria Souza", "abc", "E1234")) {
            shouldThrowAny {
                jdbc
                    .sql(
                        "INSERT INTO payments.integration_call (provider, operation, environment, outcome, " +
                            "duration_ms, remote_ref, occurred_at) " +
                            "VALUES ('FAKE_PSP', 'charge', 'HOMOLOGATION', 'SUCCESS', 1, :remote, now())",
                    ).param("remote", remote)
                    .update()
            }
        }
        rowsOf(correlation) shouldHaveSize 1
        appendOnly.flatMap { it.tables() } shouldContain "payments.integration_call"
    }
}
