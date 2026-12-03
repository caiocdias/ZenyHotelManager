# 0026. HSTS é responsabilidade do proxy

- Status: Aceita
- Data: 2026-11-28

## Contexto

Com o Caddy terminando o TLS na VPS (D20), o cabeçalho HSTS do Spring duplicava ou contradizia o do proxy. Decisão do orquestrador na M8 E20, revisável.

## Decisão

- As duas cadeias de segurança desligam o HSTS do Spring; o cabeçalho vem do `docker/caddy/Caddyfile.prod`.

## Consequências

- `HstsOwnedByProxyTest` guarda a decisão. Detalhes em `docs/platform/docker-e-observabilidade.md`.
