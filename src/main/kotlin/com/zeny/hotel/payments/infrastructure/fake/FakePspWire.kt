// Uma função por campo lido ou por regra da classificação, como no par SerproFnrhWire/SerproFnrhSupport da FNRH; o
// plano fixa um arquivo só para o protocolo do falso.
@file:Suppress("TooManyFunctions")

package com.zeny.hotel.payments.infrastructure.fake

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.zeny.hotel.payments.application.NewTerminalOperation
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalOperationCapture
import com.zeny.hotel.payments.infrastructure.wire.MAX_BODY_BYTES
import com.zeny.hotel.payments.infrastructure.wire.Reply
import com.zeny.hotel.payments.infrastructure.wire.pixAmount
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.net.URI
import java.util.Base64

// O protocolo mínimo do FAKE_PSP (D9 da E01 do M7), inspirado na API Pix do BCB
// (docs/payments/provider-port-matrix.md): os corpos das orders do terminal, o `Authorization` sem OAuth e o envio.
// O fio Pix do BCB e a classificação das falhas ficam em `infrastructure/wire`, comuns aos PSPs reais.

/**
 * `POST /v1/orders`: o terminal, a referência e o valor em texto (`"50.00"`) e, só na pré-autorização, o
 * `capture_mode: "manual"` (a venda não manda o campo). Nenhum dado de cartão ou pessoal.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal class OrderBody(
    @get:JsonProperty("type") val type: String,
    @get:JsonProperty("external_reference") val externalReference: String,
    @get:JsonProperty("transactions") val transactions: Transactions,
    @get:JsonProperty("config") val config: Config,
    @get:JsonProperty("capture_mode") val captureMode: String?,
) {
    class Transactions(
        @get:JsonProperty("payments") val payments: List<Payment>,
    )

    class Payment(
        @get:JsonProperty("amount") val amount: String,
    )

    class Config(
        @get:JsonProperty("point") val point: Point,
    )

    class Point(
        @get:JsonProperty("terminal_id") val terminalId: String,
    )

    companion object {
        fun of(op: NewTerminalOperation) =
            OrderBody(
                type = "point",
                externalReference = op.operationId,
                transactions = Transactions(listOf(Payment(pixAmount(op.amount)))),
                config = Config(Point(op.terminalRef)),
                captureMode = "manual".takeIf { op.capture == TerminalCaptureMode.MANUAL },
            )
    }
}

/** `POST /v1/orders/{id}/capture`: o valor capturado da pré-autorização, em texto (`"300.00"`). */
internal class CaptureBody(
    @get:JsonProperty("transactions") val transactions: OrderBody.Transactions,
) {
    companion object {
        fun of(capture: TerminalOperationCapture): CaptureBody =
            CaptureBody(OrderBody.Transactions(listOf(OrderBody.Payment(pixAmount(capture.amount)))))
    }
}

/** `Authorization: Bearer` com `clientId:clientSecret` em Base64 URL-safe, sem preenchimento (sem fluxo OAuth, D9). */
internal fun bearer(connection: PaymentProviderConnection): String =
    "Bearer " +
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString("${connection.clientId}:${connection.clientSecret}".toByteArray(Charsets.UTF_8))

/** Envia a requisição e lê o status e o corpo (até 1 MiB, marcando se passava disso); nunca lança por status HTTP. */
internal fun RestClient.sendRequest(
    connection: PaymentProviderConnection,
    method: HttpMethod,
    uri: URI,
    body: ByteArray?,
    extraHeaders: Map<String, String> = emptyMap(),
): Reply =
    method(method)
        .uri(uri)
        .headers { h ->
            h.set("Authorization", bearer(connection))
            h.set("Accept", MediaType.APPLICATION_JSON_VALUE)
            extraHeaders.forEach { (name, value) -> h.set(name, value) }
            if (body != null) h.set("Content-Type", MediaType.APPLICATION_JSON_VALUE)
        }.apply { body?.let { body(it) } }
        .exchange { _, response ->
            // Lê um byte além do limite para saber se o corpo acabou.
            val bytes = response.body.readNBytes(MAX_BODY_BYTES + 1)
            Reply(
                response.statusCode.value(),
                bytes.copyOf(minOf(bytes.size, MAX_BODY_BYTES)),
                bytes.size <= MAX_BODY_BYTES,
            )
        }
