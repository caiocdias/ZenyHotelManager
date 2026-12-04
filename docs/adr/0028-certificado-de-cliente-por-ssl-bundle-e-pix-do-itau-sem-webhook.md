# 0028. Certificado de cliente por SSL bundle, e Pix do Itaú sem webhook

- Status: Aceita
- Data: 2026-12-04

## Contexto

O PSP Pix do hotel é o Itaú (D1 do M7), com a API Pix padrão do BCB. A API exige mTLS em toda chamada, com um certificado de cliente que o Itaú emite, além do token OAuth2 (`client_credentials`). A credencial dos provedores (D6 do M7) guarda só o `clientId` e o segredo, cifrados no banco.

O padrão do webhook de entrada (ARCHITECTURE §12, E02 do M7) autentica o provedor por um segredo `Bearer` gerado pelo servidor. O `openapi.yaml` do BCB diz que o callback `{webhookUrl}/pix` "está protegido por uma camada de autenticação mTLS". O Itaú apresenta o certificado dele e não manda o nosso `Bearer`. O Caddy (D20) só pede certificado de cliente por hostname, porque o aperto de mão TLS acontece antes da rota.

O portal de desenvolvedores do Itaú não pôde ser lido na E09 (só abre com login e JavaScript). Na abertura da etapa, o usuário decidiu seguir pelo padrão do BCB e deixar a conferência para a homologação (E36).

## Decisão

- **Pix do Itaú sem webhook (decisão do usuário em 2026-12-04, opção recomendada).** O adaptador `ITAU` declara `acceptsWebhook = false` (`IntegratedPaymentProvider`). A confirmação vem só da consulta pelo job `payments-pix-checks`, que já é o caminho de confirmação do webhook (H3). O piso da cadência fica em `zeny.payments.pix.min-check-delay` (padrão 30 s, 10 s no Itaú), com o intervalo do job no mesmo valor. O segredo do webhook de um provedor sem webhook é recusado com `422 PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED`. O boot recusa escolher para o Pix um provedor sem webhook com `zeny.payments.pix.polling-enabled=false`.
- **Certificado de cliente por SSL bundle.** O certificado e a chave do mTLS de saída de um provedor vêm de um SSL bundle do Spring Boot (`spring.ssl.bundle.pem.<nome>`), lido de arquivos montados como Docker secret. O nome do bundle fica em propriedade (`zeny.payments.itau.ssl-bundle`, padrão `itau`, sem `-` nem `_`, para sobreviver à variável de ambiente). Nunca entram na configuração gravada nem no repositório. Sem o bundle, o adaptador responde `NOT_CONFIGURED` sem chamar nada. As URLs da API e do token são propriedades por ambiente, e as de produção só aceitam `https`.

## Consequências

- O Pix do Itaú é confirmado com até cerca de 20 s de atraso (cadência de 10 s mais o intervalo do job), contra o aviso quase imediato do webhook. O Itaú recebe uma consulta por cobrança pendente a cada 10 s no começo, e menos depois (`idade / 10`, até 30 min). A E36 confere o limite de consultas do Itaú.
- Nada muda no Caddy, na cadeia de segurança do `shared` nem no realm do webhook. Os outros provedores seguem com o webhook da E02.
- Os adaptadores reais seguintes que pedirem certificado de cliente (o A1 da emissão fiscal, ADR 0027, é assinatura e não mTLS, mas pode ir pelo mesmo caminho) seguem o SSL bundle.
- Se a homologação mostrar que o polling não basta, um webhook com mTLS entra numa etapa própria: um hostname só para ele, com o Caddy exigindo o certificado do Itaú pela cadeia da CA dele e repassando à `api` um cabeçalho de verificação que remove quando vem de fora. Isso pede um ADR que substitua este.
- Alternativas descartadas: o mTLS num hostname próprio já na E09 (DNS novo, cadeia da CA do Itaú e teste de TLS no compose, para ganhar segundos de latência); o segredo num segmento do caminho da URL registrada no Itaú (o segredo vai aos logs de acesso, e o Itaú acrescenta `/pix` ao caminho); o certificado cifrado no banco pela API de configuração (amplia a credencial da D6 e o contrato público, sem ganho sobre o Docker secret).
