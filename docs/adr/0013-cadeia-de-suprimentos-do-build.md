# 0013. Cadeia de suprimentos do build

- Status: Aceita
- Data: 2026-11-04

## Contexto

Dependência vulnerável ou versão trocada em silêncio pelo resolvedor do Gradle passavam sem aviso.

## Decisão

- Lockfiles em modo estrito; checksums sha256 em `gradle/verification-metadata.xml`, sem PGP; `osv-scanner` na CI sem Critical nem High, com exceção só com `reason` e `ignoreUntil` (2026-10-28).
- BOMs entram como `platform()` nativo, sem o plugin dependency-management; restrição de versão é um piso com condição de saída documentada (M5 E14, 2026-11-04).
- Actions do GitHub fixadas por SHA, com Dependabot mensal agrupado só para actions (2026-10-13).

## Consequências

- Toda mudança de dependência regrava lockfiles e checksums no mesmo commit (checksums gerados em `GRADLE_USER_HOME` limpo).
- Propriedades de BOM (`tomcat.version`) não valem; remover um piso sem conferir o scanner faz a CI falhar.
- A inversão parcial de 2026-11-28 (M5 E13 c/d) ainda pende de revisão do usuário. Detalhes em `docs/platform/ambiente-e-build.md`.
