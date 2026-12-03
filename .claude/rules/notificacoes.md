---
paths:
  - "src/main/kotlin/com/zeny/hotel/notifications/**"
  - "src/main/kotlin/com/zeny/hotel/*/*NotificationTypes.kt"
---
- Nunca ponha dado de hóspede em `notify`.
- Tipo novo é declarado no módulo emissor e entra na lista exata do `NotificationsApiTest`.
- O `notifications` nunca ganha listener de evento de negócio; alerta de integração sai depois do commit, em `REQUIRES_NEW`.

Detalhes: docs/modules/notifications.md e ADR 0021.
