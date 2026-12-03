---
paths:
  - "build.gradle.kts"
  - "settings.gradle.kts"
  - "gradle/**"
  - "*.lockfile"
  - "osv-scanner.toml"
---
- Versão só no catálogo `gradle/libs.versions.toml`.
- Mudou dependência: `--write-locks` e checksums regenerados em `GRADLE_USER_HOME` limpo, no mesmo commit.
- sha256 diferente para a mesma versão é alerta, não algo a aceitar.
- Não remova um piso de versão sem conferir o `osv-scanner`; exceção do scanner só com `reason` e `ignoreUntil`.
- Nunca rode `./gradlew --stop`: mata os daemons de outras sessões.

Detalhes: docs/platform/ambiente-e-build.md e ADR 0013.
