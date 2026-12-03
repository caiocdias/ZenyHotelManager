# 0012. Hash do corpo guardado pela idempotência com chave (HMAC)

- Status: Proposta
- Data: 2026-11-27

## Contexto

O `IdempotencyFilter` guarda por 24 h um SHA-256 sem chave do corpo da requisição (`src/main/kotlin/com/zeny/hotel/shared/web/IdempotencyFilter.kt`), inclusive quando o corpo traz um PAN recusado. O PCI-DSS 3.5.1.1 pede hash com chave.

## Decisão

- Proposta: trocar por HMAC-SHA-256 com uma chave do servidor (M8 E15). Aguarda decisão do usuário.

## Consequências

- Uma chave nova no ambiente; o replay das chaves de idempotência em curso se perde uma vez na troca.
