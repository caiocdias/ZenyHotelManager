-- Configuração e credencial por provedor de pagamento integrado (M7 E01, D6 do plano). Uma linha por código de
-- adaptador integrado, criada pelo inicializador da aplicação no boot (versão 0, desligada, em homologação, sem
-- credencial): esta migração não semeia nada. O client_id e o client_secret ficam cifrados pela aplicação
-- (FieldCipher, ARCHITECTURE §8.3): por isso text, sem formato. O ambiente escolhe a URL, que fica em propriedade
-- (zeny.payments.providers), nunca aqui. O MANUAL não é integrado e não tem linha.
CREATE TABLE payments.provider_settings (
    code          varchar(30) NOT NULL,
    environment   varchar(20) NOT NULL,
    client_id     text,
    client_secret text,
    enabled       boolean     NOT NULL,
    version       bigint      NOT NULL,
    CONSTRAINT provider_settings_pk PRIMARY KEY (code),
    CONSTRAINT provider_settings_code_ck CHECK (code ~ '^[A-Z][A-Z0-9_]{0,29}$' AND code <> 'MANUAL'),
    CONSTRAINT provider_settings_environment_ck CHECK (environment IN ('HOMOLOGATION', 'PRODUCTION')),
    -- Só se liga com client_id e segredo.
    CONSTRAINT provider_settings_enabled_ck CHECK (
        NOT enabled OR (client_id IS NOT NULL AND client_secret IS NOT NULL)
    )
);
