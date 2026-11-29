package com.zeny.hotel.guests.web

import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeSimulationService
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import com.zeny.hotel.guests.application.SensitiveDataPurgeSimulation
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.ExtensibleEnum
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import java.time.Instant

@Schema(
    description =
        "O que o expurgo dos dados sensíveis da FNRH faria agora, em contagens por titular (o perfil e os absorvidos " +
            "por ele). Sem id nem dado de hóspede.",
)
data class SensitiveDataPurgeSimulationResponse(
    @field:Schema(description = "O instante de corte da simulação.")
    val asOf: Instant,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "O modo do job agendado: `OFF`, `SIMULATE` ou `PURGE`. A lista pode crescer (`x-extensible-enum`): " +
                "trate um valor desconhecido sem falhar.",
    )
    val configuredMode: SensitiveDataPurgeMode,
    @field:Schema(description = "Dias depois do último check-out ou da gravação do dado até o expurgo.")
    val retentionDays: Long,
    @field:Schema(description = "Dias a mais que uma submissão da FNRH com falha ainda retém o expurgo.")
    val fnrhHoldCapDays: Long,
    @field:Schema(description = "Titulares que seriam expurgados (inclui `wouldPurgePastCap`).")
    val wouldPurge: Int,
    @field:Schema(description = "Titulares ainda dentro do prazo.")
    val notDue: Int,
    @field:Schema(description = "Titulares com o prazo vencido retidos por estadia em curso.")
    val heldInHouse: Int,
    @field:Schema(description = "Titulares retidos por submissão da FNRH pendente, sem teto.")
    val heldFnrhBlocking: Int,
    @field:Schema(description = "Titulares retidos por submissão da FNRH com falha, até o teto.")
    val heldFnrhCapped: Int,
    @field:Schema(description = "Titulares que seriam expurgados depois do teto, com a FNRH ainda pendente.")
    val wouldPurgePastCap: Int,
) {
    companion object {
        fun of(simulation: SensitiveDataPurgeSimulation) =
            with(simulation.result) {
                SensitiveDataPurgeSimulationResponse(
                    asOf = asOf,
                    configuredMode = simulation.configuredMode,
                    retentionDays = simulation.retention.toDays(),
                    fnrhHoldCapDays = simulation.fnrhHoldCap.toDays(),
                    wouldPurge = purged,
                    notDue = notDue,
                    heldInHouse = heldInHouse,
                    heldFnrhBlocking = heldFnrhBlocking,
                    heldFnrhCapped = heldFnrhCapped,
                    wouldPurgePastCap = purgedPastCap,
                )
            }
    }
}

/** A simulação do expurgo dos dados sensíveis da FNRH (M8 E16, Q-07, RN-19). */
@ApiV1Controller
@RequestMapping("/guests/sensitive-data-purge")
@Tag(name = GUESTS_TAG, description = GUESTS_TAG_DESCRIPTION)
class GuestSensitiveDataPurgeController(
    private val simulation: GuestSensitiveDataPurgeSimulationService,
) {
    @GetMapping("/simulation")
    @Operation(
        operationId = "simulateGuestSensitiveDataPurge",
        summary = "Simular o expurgo dos dados sensíveis da FNRH",
        description =
            "Conta o que o expurgo faria agora (raça/cor, deficiência e descrição do gênero, depois do prazo da " +
                "Q-07), sem escrever em nenhum perfil nem travar linhas, e grava a consulta na trilha " +
                "(`guests.sensitive-data-purge.simulate`, com o usuário e as contagens). É a revisão que antecede " +
                "ligar o modo `PURGE`. Exige `guests.sensitiveDataPurge.simulate`.",
    )
    fun simulate(): ResponseEntity<SensitiveDataPurgeSimulationResponse> =
        ResponseEntity
            .ok()
            .cacheControl(CacheControl.noStore())
            .body(SensitiveDataPurgeSimulationResponse.of(simulation.simulate()))
}
