package com.zeny.hotel.payments

import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.PackageInfo

/**
 * Declaração do módulo `payments` (ARCHITECTURE §3.1 e §12, SPEC §5.11 e §8.2.8; camada Financeiro): a intenção de
 * pagamento neutra ([PaymentsApi]), a porta dos provedores e o provedor `MANUAL` (M3 E08, H1). Depende de `shared`, de
 * `notifications` (o alerta de falha no envio ao provedor, pela `NotificationsApi`; M7 E14) e de `hotel` (Plataforma,
 * pela regra por camadas da ARCHITECTURE §3.1: o fuso do hotel, pela `HotelApi`, para a validade do token de cartão
 * para garantia; M7 E20). **Nunca chama o `billing`**: quem inicia a intenção (o `billing`) guarda o próprio pagamento
 * e escuta [PaymentSucceeded] pelo outbox. Nem o `reservations`: o dono do token de cartão é opaco ([CardTokenOwner]).
 */
@PackageInfo
@ApplicationModule(displayName = "Payments", allowedDependencies = ["shared", "notifications", "hotel"])
class PaymentsModule
