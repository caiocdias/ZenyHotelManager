-- Segredo do webhook de cada provedor integrado (M7 E02, D5 do plano; ARCHITECTURE §8.1).
--
-- O segredo é gerado pelo servidor (zpw_ + 32 bytes aleatórios em Base64 URL-safe), mostrado uma única vez e guardado
-- só como SHA-256 em hex minúsculo (webhook_secret_hash), único entre os provedores: o realm payments-webhook acha a
-- credencial pelo hash do token. Cada geração cria um webhook_credential_id novo (o id do principal do realm, que a
-- aplicação resolve para o código do provedor e compara com o do caminho) e soma 1 em webhook_secret_generation (o
-- carimbo da credencial). A troca invalida o segredo anterior; o clear-credentials apaga o hash e o id. Hash e id
-- existem juntos ou faltam juntos.
ALTER TABLE payments.provider_settings
    ADD COLUMN webhook_secret_hash       varchar(64),
    ADD COLUMN webhook_credential_id     uuid,
    ADD COLUMN webhook_secret_generation bigint NOT NULL DEFAULT 0;

ALTER TABLE payments.provider_settings
    ADD CONSTRAINT provider_settings_webhook_secret_hash_uk UNIQUE (webhook_secret_hash),
    ADD CONSTRAINT provider_settings_webhook_credential_id_uk UNIQUE (webhook_credential_id),
    ADD CONSTRAINT provider_settings_webhook_secret_hash_ck CHECK (webhook_secret_hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT provider_settings_webhook_secret_ck CHECK (
        (webhook_secret_hash IS NULL) = (webhook_credential_id IS NULL)),
    ADD CONSTRAINT provider_settings_webhook_secret_generation_ck CHECK (webhook_secret_generation >= 0);
