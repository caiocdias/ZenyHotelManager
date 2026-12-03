package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import java.net.URI
import java.time.Duration
import java.time.Instant

/** O provedor falso contra o WireMock, as respostas de transações e o conjunto de exemplo dos testes da E05. */
internal class FakePspTransactionHarness(
    properties: PaymentsProperties = PaymentsProperties(),
) {
    val calls = mutableListOf<PaymentIntegrationCall>()

    private val log =
        object : PaymentIntegrationLog {
            override fun record(call: PaymentIntegrationCall) {
                calls += call
            }

            override fun lastSuccessAt(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): Instant? = null

            override fun lastFailure(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): PaymentProviderLastFailure? = null
        }

    val provider =
        FakePspPaymentProvider(
            {
                PaymentProviderConnection(
                    environment = PaymentProviderEnvironment.HOMOLOGATION,
                    baseUrl = URI.create(FakePspTestServer.baseUrl),
                    clientId = FakePspTestServer.CLIENT_ID,
                    clientSecret = FakePspTestServer.CLIENT_SECRET,
                    connectTimeout = Duration.ofSeconds(2),
                    readTimeout = Duration.ofSeconds(10),
                )
            },
            log,
            properties,
        )

    /** `GET /pix` da página [page] (a partir de 0), com [pages] páginas no total. */
    fun stubPixPage(
        page: Int,
        pages: Int,
        items: List<String>,
        delayMs: Int = 0,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlPathEqualTo("${FakePspTestServer.BASE_PATH}/pix"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .withQueryParam("paginacao.paginaAtual", equalTo(page.toString()))
                .willReturn(
                    aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withFixedDelay(delayMs)
                        .withBody(
                            """{"parametros":{"paginacao":{"paginaAtual":$page,"itensPorPagina":100,""" +
                                """"quantidadeDePaginas":$pages}},"pix":[${items.joinToString(",")}]}""",
                        ),
                ),
        )
    }

    /** `GET /v1/payments/search` do [offset], com [total] resultados no total. */
    fun stubCardPage(
        offset: Int,
        total: Int,
        items: List<String>,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlPathEqualTo("${FakePspTestServer.BASE_PATH}/v1/payments/search"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .withQueryParam("offset", equalTo(offset.toString()))
                .willReturn(
                    aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(
                            """{"paging":{"total":$total,"offset":$offset,"limit":100},""" +
                                """"results":[${items.joinToString(",")}]}""",
                        ),
                ),
        )
    }

    companion object {
        const val E2E_1 = "E12345678202612011005abcdefghijk"
        const val E2E_2 = "E12345678202612011010abcdefghijl"
        const val E2E_3 = "E12345678202612011015abcdefghijm"
        const val TXID_1 = "TXID0000000000000000000001"
        const val TXID_2 = "TXID0000000000000000000002"
        const val EXTERNAL_REFERENCE = "abcdefghijklmnopqrstuvwxyzabcdef"

        fun pixItem(
            endToEndId: String,
            amount: String,
            at: String,
            txid: String? = null,
        ): String =
            """{"endToEndId":"$endToEndId",""" + txid?.let { """"txid":"$it",""" }.orEmpty() +
                """"valor":"$amount","horario":"$at","infoPagador":"x"}"""

        fun cardItem(
            id: String,
            status: String,
            amount: String,
            at: String?,
            externalReference: String? = null,
        ): String =
            """{"id":"$id","status":"$status","transaction_amount":"$amount",""" +
                at?.let { """"date_approved":"$it",""" }.orEmpty() +
                externalReference?.let { """"external_reference":"$it",""" }.orEmpty() +
                """"transaction_amount_refunded":"0.00"}"""

        /** O conjunto de exemplo: três Pix em duas páginas (um sem txid) e dois cartões aprovados no período. */
        val SAMPLE_PIX_PAGES =
            listOf(
                listOf(
                    pixItem(E2E_1, "150.00", "2026-12-01T13:05:00.123Z", TXID_1),
                    pixItem(E2E_2, "80.50", "2026-12-01T13:10:00Z", TXID_2),
                ),
                listOf(pixItem(E2E_3, "20.00", "2026-12-01T13:15:00Z")),
            )

        val SAMPLE_CARD_ITEMS =
            listOf(
                cardItem("PAY0001", "approved", "300.00", "2026-12-01T14:00:00Z", EXTERNAL_REFERENCE),
                cardItem("PAY0002", "refunded", "120.00", "2026-12-01T15:00:00Z"),
                cardItem("PAY0003", "rejected", "50.00", null),
            )

        val SAMPLE: List<ProviderTransaction> =
            listOf(
                ProviderTransaction(
                    ProviderTransactionKind.PIX,
                    E2E_1,
                    Money.of("150.00"),
                    Instant.parse("2026-12-01T13:05:00.123Z"),
                    ourReference = TXID_1,
                ),
                ProviderTransaction(
                    ProviderTransactionKind.PIX,
                    E2E_2,
                    Money.of("80.50"),
                    Instant.parse("2026-12-01T13:10:00Z"),
                    ourReference = TXID_2,
                ),
                ProviderTransaction(
                    ProviderTransactionKind.PIX,
                    E2E_3,
                    Money.of("20.00"),
                    Instant.parse("2026-12-01T13:15:00Z"),
                ),
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    "PAY0001",
                    Money.of("300.00"),
                    Instant.parse("2026-12-01T14:00:00Z"),
                    ourReference = EXTERNAL_REFERENCE,
                ),
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    "PAY0002",
                    Money.of("120.00"),
                    Instant.parse("2026-12-01T15:00:00Z"),
                ),
            )

        fun stubSample(harness: FakePspTransactionHarness) {
            SAMPLE_PIX_PAGES.forEachIndexed { index, items ->
                harness.stubPixPage(index, SAMPLE_PIX_PAGES.size, items)
            }
            harness.stubCardPage(0, SAMPLE_CARD_ITEMS.size, SAMPLE_CARD_ITEMS)
        }
    }
}
