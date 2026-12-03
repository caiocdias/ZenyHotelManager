---
paths:
  - "src/main/kotlin/com/zeny/hotel/housekeeping/**"
  - "src/main/kotlin/com/zeny/hotel/maintenance/**"
---
- Ordem das travas na governança: tarefa → inspeção → execução do checklist → UH → faxina.
- Nunca dê `OWN` em `housekeeping.tasks.read`; não escute eventos de reserva nem de check-in.
- UH que fica pronta passa por `RoomReleaseNotices`.
- Instante de transição = `max(at, lastTransitionAt)`.
- Na OS, o recurso da aprovação inclui a UH; o offline não cancela nem bloqueia.
- Status ou categoria nova de OS exige atualizar o enum do `reporting` e a view.

Detalhes: docs/modules/housekeeping.md e docs/modules/maintenance.md.
