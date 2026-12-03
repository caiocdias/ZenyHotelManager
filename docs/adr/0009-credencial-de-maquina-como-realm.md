# 0009. Credenciais de máquina como realm de serviço

- Status: Aceita
- Data: 2026-11-11

## Contexto

O agente de impressão e os webhooks de provedores precisam se autenticar fora do JWT de usuário (D7).

## Decisão

- Cada módulo declara um `ServiceCredentialRealm`, atendido por uma segunda cadeia de segurança no `shared`.
- Escrita feita por um realm sai como ator sistema.

## Consequências

- O `ApiSecurityTest` fixa os realms e os controllers de cada um.
- Trocar por mTLS ou assinatura mexe na cadeia do `shared`.
- Detalhes em `docs/modules/iam.md`.
