package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.shared.ModulePermissions
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Publica as permissões do `payments` no catálogo do `iam` (ARCHITECTURE §8.2). */
@Configuration(proxyBeanMethods = false)
class PaymentsPermissionsConfiguration {
    @Bean
    fun paymentsPermissions(): ModulePermissions = PaymentsPermissions
}
