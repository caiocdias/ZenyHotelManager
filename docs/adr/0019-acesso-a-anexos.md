# 0019. Acesso a anexos pela finalidade, leitura de conteúdo só de anexo comum

- Status: Aceita
- Data: 2026-11-20

## Contexto

O `files` atende vários módulos donos; regra de acesso por registro em cada um espalharia a autorização.

## Decisão

- O acesso a um anexo é só a permissão da finalidade (`OWN` = quem enviou); o vínculo é do módulo dono. Não há `FileAccessPolicy` por finalidade (H11 do M3, 2026-10-16).
- `FilesApi.readContent` lê só anexo comum; sensível dá `IllegalArgumentException` (D-E11-7, 2026-11-12).
- Finalidade `serverOnly` recusa upload com `400 UNKNOWN_FILE_PURPOSE` antes da autorização, até para o Administrador (M6 E23).

## Consequências

- Quem precisar ler sensível pelo servidor acrescenta uma leitura com trilha.
- Os PDFs do fechamento nunca entram por upload. Detalhes em `docs/modules/files.md`.
