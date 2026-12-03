package com.zeny.hotel.payments

import com.zeny.hotel.shared.ModulePermissions
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionDefinition
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.RoleTemplate
import com.zeny.hotel.shared.TemplateGrant

/**
 * Permissões do módulo `payments` (RF-ACS-02, D7 da E01 do M7). A integração com os provedores não tem dono, então só
 * aceita o escopo `ALL`. Nenhuma é sensível.
 *
 * [SETTINGS_MANAGE] cuida da configuração e da credencial de cada provedor integrado; como a `fnrh.settings.manage`,
 * não tem modelo de role (só o Administrador, que recebe todas). [INTEGRATION_MANAGE] mostra o status da integração,
 * define quem recebe o alerta de falha e reenvia ou encerra pedidos ao provedor (Gerente e Financeiro).
 * [RECONCILIATION_MANAGE] executa a conciliação, lê as divergências, recebe o alerta do job e as resolve (Gerente e
 * Financeiro).
 */
object PaymentsPermissions : ModulePermissions {
    override val module = "payments"

    /** Configurar os provedores integrados e a credencial deles (só o Administrador). */
    val SETTINGS_MANAGE = PermissionCode("payments.settings.manage")

    /** Consultar o status da integração, receber o alerta de falha e reenviar ou encerrar pedidos ao provedor. */
    val INTEGRATION_MANAGE = PermissionCode("payments.integration.manage")

    /** Executar a conciliação de pagamentos, consultar as divergências e resolvê-las com motivo (E05 do M7). */
    val RECONCILIATION_MANAGE = PermissionCode("payments.reconciliation.manage")

    override val permissions =
        listOf(
            PermissionDefinition(
                SETTINGS_MANAGE,
                "Configurar os provedores de pagamento integrados e a credencial deles",
                setOf(ALL),
            ),
            PermissionDefinition(
                INTEGRATION_MANAGE,
                "Acompanhar a integração com os provedores de pagamento e tratar as falhas dos pedidos",
                setOf(ALL),
                templates = listOf(RoleTemplate.MANAGER, RoleTemplate.FINANCE).associateWith { TemplateGrant(ALL) },
            ),
            PermissionDefinition(
                RECONCILIATION_MANAGE,
                "Conciliar os pagamentos com o provedor e resolver as divergências",
                setOf(ALL),
                templates = listOf(RoleTemplate.MANAGER, RoleTemplate.FINANCE).associateWith { TemplateGrant(ALL) },
            ),
        )
}
