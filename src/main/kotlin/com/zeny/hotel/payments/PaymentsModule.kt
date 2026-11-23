package com.zeny.hotel.payments

import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.PackageInfo

/**
 * Declaração do módulo `payments` (ARCHITECTURE §3.1 e §12, SPEC §5.11 e §8.2.8; camada Financeiro): a intenção de
 * pagamento neutra ([PaymentsApi]), a porta dos provedores e o provedor `MANUAL` (M3 E08, H1). Depende de `shared` e
 * de `notifications` (o alerta de falha no envio ao provedor, pela `NotificationsApi`; M7 E14). **Nunca chama o
 * `billing`**: quem inicia a intenção (o `billing`) guarda o próprio pagamento e escuta [PaymentSucceeded] pelo outbox.
 */
@PackageInfo
@ApplicationModule(displayName = "Payments", allowedDependencies = ["shared", "notifications"])
class PaymentsModule
