---
paths:
  - "docker/**"
  - ".github/**"
  - ".dockerignore"
---
- Só o `proxy` publica porta; a `api` não recebe `ZENY_DB_MIGRATION_*` nem `ADMIN_*`.
- Sem `JAVA_TOOL_OPTIONS`; chave de MDC nunca `service` nem `process`.
- Confira o compose com `docker compose … config -q`.
- Regra de alerta nova tem teste de unidade; action do GitHub fixada por SHA.
- Harness local em projeto próprio, com `down -v` por `trap`.

Detalhes: docs/platform/docker-e-observabilidade.md.
