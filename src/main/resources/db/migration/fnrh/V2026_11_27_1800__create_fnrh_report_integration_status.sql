-- Sinal de leitura para relatórios do módulo fnrh (M8 E19; ARCHITECTURE §11 "Leitura para relatórios"). Faz parte da
-- API do módulo: o fechamento do dia lê só ela para saber se a integração com a FNRH está configurada, nunca a tabela
-- de configuração. Uma coluna publicada não muda de nome nem de sentido; uma mudança incompatível cria outra view
-- (report_integration_status_v2).
--
-- Conteúdo: uma linha (a configuração é única) com configured, verdadeiro só se a integração está ligada e tem usuário,
-- senha e CPF do solicitante. Fica FORA: usuário, senha, CPF, ambiente, versão e qualquer outro dado da configuração.
CREATE VIEW fnrh.report_integration_status AS
SELECT (s.enabled AND s.username IS NOT NULL AND s.password IS NOT NULL AND s.default_cpf IS NOT NULL) AS configured
FROM fnrh.settings s;

-- O ALTER DEFAULT PRIVILEGES do schema daria INSERT, UPDATE e DELETE à view: o papel da aplicação só a lê.
GRANT SELECT ON fnrh.report_integration_status TO "${app_role}";
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON fnrh.report_integration_status FROM "${app_role}";
