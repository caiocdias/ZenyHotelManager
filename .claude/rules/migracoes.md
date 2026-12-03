---
paths:
  - "src/main/resources/db/migration/**"
---
- Versão maior que a maior existente em qualquer pasta de `db/migration/`; nunca ligue `outOfOrder`.
- Nunca edite migração já aplicada: corrija numa nova (`DROP` + `ADD CONSTRAINT`).
- Todo objeto qualificado com o schema da pasta, sem `CREATE SCHEMA` e sem FK para outro schema.
- Tabela ou view nova: confira o `ALTER DEFAULT PRIVILEGES` da pasta e faça `REVOKE`/`GRANT` por objeto na mesma migração.
- Append-only: `REVOKE UPDATE, DELETE, TRUNCATE` e registro no bean `AppendOnlyTables`.
- View só `report_*`, com `GRANT SELECT` e sem texto livre nem dado de hóspede.
- Migração só aditiva, compatível com a `api` anterior; coluna nova em append-only é anulável, sem default nem backfill.

Detalhes: docs/platform/persistencia.md e ADR 0005.
