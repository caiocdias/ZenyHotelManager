-- Token de cartão para garantia (M7 E20, D1 do plano; RF-PAG-04, RNF-10; ARCHITECTURE §8.3 e §12.2).
--
-- payments.card_token guarda o token que o componente do provedor gerou, associado a um dono opaco (owner_type e
-- owner_id; hoje só a reserva): o token e o nome do titular cifrados pelo FieldCipher (v1:<id da chave>:<base64url>,
-- nunca em claro), a bandeira, os 4 últimos dígitos, a validade, e o provedor e o ambiente escolhidos no registro (um
-- token de homologação não serve em produção). Nunca o número do cartão nem o CVV: não existe coluna para eles.
--
-- Não é pagamento (RN-03 não se aplica) e é mutável: na remoção pelo operador (REMOVED) e no expurgo (PURGED) o token
-- e o titular são apagados, e a linha fica, sem dado do cartão além da bandeira, dos 4 últimos e da validade. ACTIVE
-- tem os dois cifrados e nenhum fim; REMOVED e PURGED não têm nenhum dos dois e têm o fim (ended_by nulo é o
-- sistema). purge_after é o prazo de expurgo pelo fim do dono (gravado pela retenção da finalidade); o teto pela
-- validade do cartão é calculado pelo job no fuso do hotel.
CREATE TABLE payments.card_token
(
    id                UUID                     NOT NULL,
    owner_type        VARCHAR(20)              NOT NULL,
    owner_id          UUID                     NOT NULL,
    provider          VARCHAR(30)              NOT NULL,
    environment       VARCHAR(20)              NOT NULL,
    token_ciphertext  TEXT,
    holder_ciphertext TEXT,
    brand             VARCHAR(20)              NOT NULL,
    last4             CHAR(4)                  NOT NULL,
    expiry_month      SMALLINT                 NOT NULL,
    expiry_year       SMALLINT                 NOT NULL,
    status            VARCHAR(10)              NOT NULL,
    purge_after       TIMESTAMP WITH TIME ZONE,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    created_by        UUID,
    ended_at          TIMESTAMP WITH TIME ZONE,
    ended_by          UUID,
    CONSTRAINT card_token_pk PRIMARY KEY (id),
    CONSTRAINT card_token_owner_type_ck CHECK (owner_type IN ('RESERVATION')),
    CONSTRAINT card_token_provider_ck CHECK (provider ~ '^[A-Z][A-Z0-9_]{0,29}$'),
    CONSTRAINT card_token_environment_ck CHECK (environment IN ('HOMOLOGATION', 'PRODUCTION')),
    -- Só o valor cifrado pelo FieldCipher entra: um token ou um nome em claro é recusado pelo banco.
    CONSTRAINT card_token_token_ck CHECK (token_ciphertext IS NULL
        OR token_ciphertext ~ '^v1:[A-Za-z0-9_-]{1,32}:[A-Za-z0-9_-]+$'),
    CONSTRAINT card_token_holder_ck CHECK (holder_ciphertext IS NULL
        OR holder_ciphertext ~ '^v1:[A-Za-z0-9_-]{1,32}:[A-Za-z0-9_-]+$'),
    -- Os formatos do M3 e da E03: bandeira só de letras maiúsculas e espaços, exatamente 4 dígitos finais.
    CONSTRAINT card_token_brand_ck CHECK (brand ~ '^[A-Z][A-Z ]{0,19}$'),
    CONSTRAINT card_token_last4_ck CHECK (last4 ~ '^[0-9]{4}$'),
    CONSTRAINT card_token_expiry_month_ck CHECK (expiry_month BETWEEN 1 AND 12),
    CONSTRAINT card_token_expiry_year_ck CHECK (expiry_year BETWEEN 2000 AND 2099),
    CONSTRAINT card_token_status_ck CHECK (status IN ('ACTIVE', 'REMOVED', 'PURGED')),
    CONSTRAINT card_token_coherence_ck CHECK (
        (status = 'ACTIVE' AND token_ciphertext IS NOT NULL AND holder_ciphertext IS NOT NULL AND ended_at IS NULL)
            OR (status <> 'ACTIVE' AND token_ciphertext IS NULL AND holder_ciphertext IS NULL
            AND ended_at IS NOT NULL))
);

-- A listagem do dono, do mais novo ao mais antigo.
CREATE INDEX card_token_owner_idx ON payments.card_token (owner_type, owner_id, created_at);

-- O expurgo pelo teto: o mês da validade (ano × 12 + mês) dos tokens ativos, comparado ao mês de corte do job.
CREATE INDEX card_token_expiry_purge_idx ON payments.card_token ((expiry_year * 12 + expiry_month))
    WHERE status = 'ACTIVE';

-- O expurgo pela finalidade: o prazo gravado no fim do dono, dos tokens ativos.
CREATE INDEX card_token_purge_after_idx ON payments.card_token (purge_after)
    WHERE status = 'ACTIVE' AND purge_after IS NOT NULL;

-- O dono, o provedor, o ambiente, a bandeira, os 4 últimos, a validade e a criação nunca mudam, nem pelo dono do
-- schema; um token REMOVED ou PURGED nunca volta a ACTIVE, não muda de situação nem de fim. Os valores cifrados de um
-- token ativo podem ser trocados (a re-cifragem na rotação da chave, M8 E15).
CREATE FUNCTION payments.check_card_token_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.owner_type IS DISTINCT FROM OLD.owner_type
        OR NEW.owner_id IS DISTINCT FROM OLD.owner_id
        OR NEW.provider IS DISTINCT FROM OLD.provider
        OR NEW.environment IS DISTINCT FROM OLD.environment
        OR NEW.brand IS DISTINCT FROM OLD.brand
        OR NEW.last4 IS DISTINCT FROM OLD.last4
        OR NEW.expiry_month IS DISTINCT FROM OLD.expiry_month
        OR NEW.expiry_year IS DISTINCT FROM OLD.expiry_year
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.created_by IS DISTINCT FROM OLD.created_by THEN
        RAISE EXCEPTION 'Coluna fixa do token de cartão (payments.card_token) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    IF OLD.status <> 'ACTIVE' AND (NEW.status IS DISTINCT FROM OLD.status
        OR NEW.ended_at IS DISTINCT FROM OLD.ended_at
        OR NEW.ended_by IS DISTINCT FROM OLD.ended_by) THEN
        RAISE EXCEPTION 'Token de cartão removido ou expurgado (payments.card_token) não muda de situação'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER card_token_update_checked
    BEFORE UPDATE
    ON payments.card_token
    FOR EACH ROW
EXECUTE FUNCTION payments.check_card_token_update();

-- A linha nunca é apagada (a remoção e o expurgo apagam só o token e o titular), nem pelo dono do schema. O papel da
-- aplicação não tem TRUNCATE (o GRANT e o ALTER DEFAULT PRIVILEGES da pasta dão só SELECT, INSERT, UPDATE e DELETE).
CREATE TRIGGER card_token_never_deleted
    BEFORE DELETE
    ON payments.card_token
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();
