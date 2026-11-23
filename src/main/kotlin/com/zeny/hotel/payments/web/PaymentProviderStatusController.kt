package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentProviderStatus
import com.zeny.hotel.payments.application.PaymentProviderStatusService
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRequestCounts
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.ExtensibleEnum
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.Pattern
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import java.time.Instant

private const val CODE_PATTERN = "^[A-Z][A-Z0-9_]{0,29}$"

/**
 * O status da integração com um provedor de pagamento (D10 da E01 do M7): o painel de saúde dele, ao lado das
 * métricas `zeny_payments_provider_*` (nenhum `HealthIndicator`). Exige `payments.integration.manage`.
 */
@ApiV1Controller
@RequestMapping("/payment-providers/{code}/status")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class PaymentProviderStatusController(
    private val status: PaymentProviderStatusService,
) {
    @GetMapping
    @Operation(
        operationId = "getPaymentProviderStatus",
        summary = "Consultar o status da integração com um provedor de pagamento",
        description =
            "Exige `payments.integration.manage`. Os instantes são os do último sucesso e da última falha do " +
                "provedor no ambiente atual dele, lidos do registro de chamadas (que não guarda texto do provedor " +
                "nem dado pessoal); sem registro, `null`. `requests` conta os pedidos de escrita ao provedor por " +
                "situação. Código sem adaptador integrado, inclusive o `MANUAL`: 404 `PAYMENT_PROVIDER_NOT_FOUND`.",
    )
    fun get(
        @Parameter(description = "Código do provedor integrado (maiúsculas, dígitos e `_`, até 30).")
        @PathVariable
        @Pattern(regexp = CODE_PATTERN)
        code: String,
    ): PaymentProviderStatusResponse = PaymentProviderStatusResponse.of(status.status(PaymentProviderCode(code)))
}

@Schema(description = "O status da integração com um provedor de pagamento, no ambiente atual dele.")
data class PaymentProviderStatusResponse(
    @field:Schema(description = "Se há `clientId` e segredo gravados.")
    val configured: Boolean,
    @field:Schema(description = "Se o provedor está ligado.")
    val enabled: Boolean,
    @field:ExtensibleEnum
    @field:Schema(description = "Ambiente do provedor. A lista pode crescer (`x-extensible-enum`).")
    val environment: PaymentProviderEnvironment,
    @field:Schema(description = "Instante da última chamada bem-sucedida neste ambiente.", nullable = true)
    val lastSuccessAt: Instant?,
    @field:Schema(description = "Instante da última chamada que falhou neste ambiente.", nullable = true)
    val lastFailureAt: Instant?,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "Resultado da última falha neste ambiente. A lista pode crescer (`x-extensible-enum`): trate um valor " +
                "desconhecido sem falhar.",
        nullable = true,
    )
    val lastFailureOutcome: ProviderFailure?,
    @field:Schema(description = "Os pedidos de escrita ao provedor, por situação, em todos os ambientes.")
    val requests: PaymentProviderRequestCountsResponse,
) {
    companion object {
        fun of(status: PaymentProviderStatus) =
            PaymentProviderStatusResponse(
                configured = status.configured,
                enabled = status.enabled,
                environment = status.environment,
                lastSuccessAt = status.lastSuccessAt,
                lastFailureAt = status.lastFailureAt,
                lastFailureOutcome = status.lastFailureOutcome,
                requests = PaymentProviderRequestCountsResponse.of(status.requests),
            )
    }
}

@Schema(
    description =
        "Quantos pedidos de escrita ao provedor (criar cobrança, devolver) há em cada situação. `0` sem pedidos.",
)
data class PaymentProviderRequestCountsResponse(
    @field:Schema(description = "Na fila, esperando o envio ou a próxima tentativa.")
    val pending: Long,
    @field:Schema(description = "Aceitos pelo provedor.")
    val sent: Long,
    @field:Schema(description = "Parados depois de falhar; esperam a repetição ou o encerramento à mão.")
    val failed: Long,
    @field:Schema(description = "Encerrados à mão depois de falhar.")
    val dismissed: Long,
    @field:Schema(
        description =
            "Pendentes ou parados com uma escrita em curso ou de resultado incerto: são conciliados com o provedor " +
                "antes de qualquer reenvio.",
    )
    val inFlight: Long,
) {
    companion object {
        fun of(counts: ProviderRequestCounts) =
            PaymentProviderRequestCountsResponse(
                pending = counts.pending,
                sent = counts.sent,
                failed = counts.failed,
                dismissed = counts.dismissed,
                inFlight = counts.inFlight,
            )
    }
}
