package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID

/** Os terminais do Smart POS nos testes da E18 do M7 (D1): o apelido e o id dele no adquirente. */
const val SMART_POS_TERMINALS =
    "zeny.payments.smart-pos.terminals.POS-1=${TerminalOperationTestSupport.TERMINAL}"

/** O segundo terminal (apelido com `_`, que o Spring só lê entre colchetes). */
const val SMART_POS_SECOND_TERMINAL =
    "zeny.payments.smart-pos.terminals.[POS_2]=${TerminalOperationTestSupport.SECOND_TERMINAL}"

/** O provedor de cartão escolhido para as operações novas. */
const val CARD_PROVIDER_FAKE_PSP = "zeny.payments.card-provider=FAKE_PSP"

/**
 * Apoio dos testes do Smart POS (E18 do M7): intenções novas pela [PaymentsApi], o PSP de mentira no protocolo de
 * orders (`POST /v1/orders`, `GET /v1/orders?external_reference=`), as chamadas que ele serviu por referência e as
 * linhas que os testes conferem direto no banco. O alvo da intenção não é `billing.folio` (o listener do `billing`
 * falha de propósito sem pedido de recebimento, até a E22).
 */
class TerminalOperationTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    /** Uma intenção Smart POS no terminal [alias], de [amount]. */
    fun start(
        alias: String = ALIAS,
        amount: String = AMOUNT,
        expiresIn: Duration? = null,
    ): CardIntentView =
        payments.startCardIntent(
            CardIntentRequest(
                PaymentPurpose("test.payment"),
                PaymentTarget("test.target", UuidV7.generate()),
                Money.of(amount),
                CardMode.SMART_POS,
                expiresIn,
                alias,
            ),
        )

    /** A referência do servidor da intenção (a `providerReference`, que é a `external_reference` da order). */
    fun reference(intentId: PaymentIntentId): String =
        jdbc
            .sql("SELECT provider_reference FROM payments.payment_intent WHERE id = :id")
            .param("id", intentId.value)
            .query(String::class.java)
            .single()

    /** O id do pedido `START_TERMINAL_OPERATION` da intenção. */
    fun requestId(intentId: PaymentIntentId): UUID =
        jdbc
            .sql(
                "SELECT id FROM payments.provider_request WHERE payment_intent_id = :id " +
                    "AND operation = 'START_TERMINAL_OPERATION'",
            ).param("id", intentId.value)
            .query(UUID::class.java)
            .single()

    /** Quantos `POST /v1/orders` o servidor serviu com a [reference] (só os resolvidos, sem atraso pendente). */
    fun creations(reference: String): Int =
        FakePspTestServer.server
            .findAll(
                postRequestedFor(urlEqualTo(ORDERS)).withRequestBody(
                    matchingJsonPath("$.external_reference", equalTo(reference)),
                ),
            ).size

    companion object {
        const val ALIAS = "POS-1"
        const val SECOND_ALIAS = "POS_2"
        const val TERMINAL = "PAX_A910__SMARTPOS1234567890"
        const val SECOND_TERMINAL = "SECOND_SMARTPOS_9"
        const val AMOUNT = "50.00"
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val ORDERS = "${FakePspTestServer.BASE_PATH}/v1/orders"

        /** A order no formato do protocolo de orders do `FAKE_PSP`, `created` por padrão. */
        fun order(
            reference: String,
            status: String = "created",
            id: String = ORDER_ID,
            terminal: String = TERMINAL,
            amount: String = AMOUNT,
        ): String =
            """{"id":"$id","type":"point","status":"$status","external_reference":"$reference",""" +
                """"total_amount":"$amount","config":{"point":{"terminal_id":"$terminal"}},""" +
                """"transactions":{"payments":[]}}"""

        /** `POST /v1/orders` da [reference]: responde [status] e [body] depois de [delayMs]. */
        fun stubCreate(
            reference: String,
            body: String,
            status: Int = 201,
            delayMs: Int = 0,
        ) {
            FakePspTestServer.server.stubFor(
                post(urlEqualTo(ORDERS))
                    .withRequestBody(matchingJsonPath("$.external_reference", equalTo(reference)))
                    .willReturn(
                        aResponse()
                            .withStatus(status)
                            .withHeader("Content-Type", "application/json")
                            .withBody(body)
                            .withFixedDelay(delayMs),
                    ),
            )
        }

        /** A busca por referência: `{"data":[…]}` com as [orders] (JSON cru). */
        fun stubSearch(
            reference: String,
            vararg orders: String,
        ) {
            FakePspTestServer.server.stubFor(
                get(urlEqualTo("$ORDERS?external_reference=$reference")).willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""{"data":[${orders.joinToString(",")}]}"""),
                ),
            )
        }
    }
}
