---
paths:
  - "src/main/kotlin/com/zeny/hotel/rooms/**"
  - "src/main/kotlin/com/zeny/hotel/checklists/**"
  - "src/main/kotlin/com/zeny/hotel/files/**"
  - "src/main/kotlin/com/zeny/hotel/*/*FilePurposes.kt"
---
- Status de UH só pelo `RoomStatusChanger` ou pela `RoomsApi`; operação nova de outro módulo vira variante condicional no `rooms`; não acrescente valor a `RoomStatusSource`.
- "Acessível" se procura pela `RoomFeatureKey`, nunca pelo código.
- O `checklists` nunca depende de `rooms`: sujeito e local são ids opacos; consumidores de `ChecklistCompleted` deduplicam por execução, item e tipo.
- Antes de guardar um `FileId`: `find`, confira a finalidade e `attach` só o id novo; código de finalidade publicado nunca muda.
- Ao subir o `max-upload-size`, suba também o `max-request-size`.

Detalhes: docs/modules/rooms.md, checklists.md e files.md.
