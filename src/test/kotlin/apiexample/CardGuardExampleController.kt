package apiexample

import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam

/**
 * Controller de exemplo, só de teste, da guarda de número de cartão (M7 E21): um corpo com `@NoCardNumber` num campo,
 * em coleção e outra restrição, e um parâmetro validado pelo método (`HandlerMethodValidationException`).
 */
@ApiV1Controller
@RequestMapping("/card-guard-examples")
@Tag(name = "card-guard-examples")
@Suppress("UnusedParameter") // só valida; o corpo não usa o parâmetro
class CardGuardExampleController {
    @PostMapping
    @Operation(operationId = "createCardGuardExample")
    fun create(
        @Valid @RequestBody request: CardGuardExampleRequest,
    ) = Unit

    @GetMapping("/search")
    @Operation(operationId = "searchCardGuardExamples")
    fun search(
        @RequestParam @NoCardNumber q: String,
    ) = Unit
}

data class CardGuardExampleRequest(
    @field:NoCardNumber
    val reason: String?,
    @field:NotBlank
    val name: String,
    @field:NoCardNumber
    val notes: List<String> = emptyList(),
    val amount: Money? = null,
)

@Configuration(proxyBeanMethods = false)
class CardGuardExampleConfiguration {
    @Bean
    fun cardGuardExampleController() = CardGuardExampleController()
}
