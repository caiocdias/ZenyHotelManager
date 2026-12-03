# 0027. Emissão fiscal direta, sem middleware

- Status: Aceita
- Data: 2026-12-03

## Contexto

A SPEC (RF-FIS-01, §3.2, Q-05) e a ARCHITECTURE (§1, §12, §18) supunham um middleware fiscal pago (PlugNotas, Focus NFe, NFE.io) que resolveria o layout de NFS-e e NFC-e, e a H7 do M7 dizia "o middleware resolve o layout". Na entrevista de decisões de 2026-12-03, o usuário pediu uma opção sem mensalidade. O hotel fica em Governador Valadares/MG, que anunciou a adoção do Emissor Nacional de NFS-e (adesão a confirmar na tabela oficial de municípios conveniados do `gov.br/nfse`).

## Decisão

- **NFS-e** pela API do **Emissor Nacional** (Sefin Nacional/ADN): DPS em XML assinada com o certificado A1 do CNPJ do hotel, enviada em JSON (XML compactado em GZip e base64), com consulta e cancelamento pela mesma API. Sem custo além do certificado.
- **NFC-e** (modelo 65, layout 4.00) **direto na SEFAZ-MG**, pelos webservices oficiais, com uma biblioteca Java de código aberto (Java-NFe ou equivalente, escolhida na etapa, entrando pelo catálogo sem High ou Critical novo no scanner). O credenciamento como emissor (SIARE) e o CSC são do hotel.
- A porta `FiscalProvider` continua neutra (M7 E06): cada destino é um adaptador próprio em `fiscal/infrastructure/` (um para a NFS-e Nacional e um para a NFC-e da SEFAZ-MG), e o provedor falso segue para testes. Um middleware pago continua possível como mais um adaptador, sem mudar o domínio.
- O certificado A1 e a senha dele ficam fora do repositório, cifrados em campo ou como Docker secret, como as demais credenciais de provedor (ARCHITECTURE §8.3); o CSC da NFC-e também.

## Consequências

- Mais código no M7: a E11 se divide em dois adaptadores (NFS-e Nacional e NFC-e SEFAZ-MG) e a homologação vira etapa própria, bloqueada até o certificado e o credenciamento (roadmap do M7, H25).
- O que o middleware faria fica conosco e entra no escopo dos adaptadores: assinatura XML, QR Code e CSC da NFC-e, contingência offline da NFC-e (emissão em contingência e transmissão no prazo legal), geração ou obtenção do DANFE NFC-e e da DANFSe, e atualização a cada nota técnica da reforma tributária (IBS/CBS). A revisão anual com o contador (risco da reforma na ARCHITECTURE §18) passa a incluir o layout.
- A validação do arredondamento (RN-02) é feita contra as regras de validação da SEFAZ e do Emissor Nacional, não contra um middleware.
- Alternativas descartadas: middleware pago (Focus NFe, de R$ 90 a R$ 115 por mês, com o layout mantido pelo fornecedor); só a NFS-e direta, com a NFC-e por middleware pago decidido depois.
