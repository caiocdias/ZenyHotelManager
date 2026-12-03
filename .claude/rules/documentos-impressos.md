---
paths:
  - "src/main/resources/templates/**"
  - "src/main/kotlin/com/zeny/hotel/*/application/*Document*.kt"
---
- Modelo sem `<style>` e só com as construções e folhas permitidas.
- A permissão é conferida no módulo dono do documento.
- `print` é `@Audited` com retrato só de ids; rotas `GET …/pdf` e `POST …/print` `@Idempotent` `202`.

Detalhes: docs/modules/printing.md.
