-- Pré-autorização de cartão no terminal Smart POS pelo provedor (M7 E23, D6 e D7 do plano; ARCHITECTURE §12 e §12.2).
--
-- 1. payments.card_authorization aceita o modo SMART_POS e ganha provider_payment_id (id do pagamento da order no
--    adquirente, ^[A-Z0-9]{1,40}$, anulável, só no Smart POS). O CHECK de aprovação passa a exigir o NSU só no TEF e o
--    id do pagamento só no Smart POS (o terminal_id do Smart POS é o apelido). As linhas que já existem (todas TEF, com
--    o id do pagamento nulo) continuam válidas e nenhuma é reescrita.
-- 2. payments.terminal_authorization é o estado da verificação da pré-autorização Smart POS, no molde de
--    payments.terminal_operation: uma por pré-autorização (PK = FK), com o apelido (terminal_alias) e o id do terminal
--    no adquirente (terminal_ref) gravados na criação, a cadência da consulta (next_check_at, checks, requested_at), a
--    última situação vista da order (last_state e last_final, nunca texto do provedor) e o motivo de estar segura
--    (held_reason). Sem número de cartão. Colunas fixas por gatilho e sem DELETE.
--
-- Custo aceito do rollback: a versão anterior da api sobe com a migração aplicada (nada que ela lê some), mas não lê a
-- terminal_authorization, e o job payments-tef-expiry dela venceria uma pré-autorização Smart POS pendente sem cancelar
-- a order no terminal. Nenhum caminho HTTP cria pré-autorização antes da E04, então só há linhas Smart POS depois do
-- uso do código desta etapa; voltar a api com uma delas pendente exige antes cancelá-la no terminal.
ALTER TABLE payments.card_authorization
    ADD COLUMN provider_payment_id VARCHAR(40),
    DROP CONSTRAINT card_authorization_mode_ck,
    ADD CONSTRAINT card_authorization_mode_ck CHECK (mode IN ('TEF', 'SMART_POS')),
    ADD CONSTRAINT card_authorization_payment_id_ck CHECK (
        provider_payment_id IS NULL OR (mode = 'SMART_POS' AND provider_payment_id ~ '^[A-Z0-9]{1,40}$')),
    DROP CONSTRAINT card_authorization_approval_ck,
    -- Os dados do terminal e a validade só existem depois da aprovação; o NSU a identifica no TEF e o id do pagamento
    -- no Smart POS.
    ADD CONSTRAINT card_authorization_approval_ck CHECK (
        (status IN ('PENDING', 'DECLINED')
            AND valid_until IS NULL AND terminal_id IS NULL AND nsu IS NULL AND provider_payment_id IS NULL)
            OR (status = 'EXPIRED'
            AND (valid_until IS NULL) = (terminal_id IS NULL)
            AND (terminal_id IS NULL) = (nsu IS NULL AND provider_payment_id IS NULL))
            OR (status IN ('AUTHORIZED', 'CAPTURED', 'RELEASED')
            AND valid_until IS NOT NULL AND terminal_id IS NOT NULL
            AND ((mode = 'TEF' AND nsu IS NOT NULL) OR (mode = 'SMART_POS' AND provider_payment_id IS NOT NULL))));

CREATE TABLE payments.terminal_authorization
(
    authorization_id UUID                     NOT NULL,
    terminal_alias   VARCHAR(32)              NOT NULL,
    terminal_ref     VARCHAR(64)              NOT NULL,
    next_check_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    checks           INTEGER                  NOT NULL,
    requested_at     TIMESTAMP WITH TIME ZONE,
    last_state       VARCHAR(20),
    last_final       BOOLEAN,
    held_reason      VARCHAR(20),
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT terminal_authorization_pk PRIMARY KEY (authorization_id),
    CONSTRAINT terminal_authorization_authorization_fk FOREIGN KEY (authorization_id)
        REFERENCES payments.card_authorization (id),
    -- O apelido do M3 (terminal_id da card_transaction): até 32 de [A-Z0-9_-], com no máximo 12 dígitos no total.
    CONSTRAINT terminal_authorization_alias_ck CHECK (
        terminal_alias ~ '^[A-Z0-9_-]{1,32}$'
            AND length(regexp_replace(terminal_alias, '[^0-9]', '', 'g')) <= 12),
    CONSTRAINT terminal_authorization_ref_ck CHECK (terminal_ref ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT terminal_authorization_checks_ck CHECK (checks >= 0),
    CONSTRAINT terminal_authorization_state_ck CHECK (
        last_state IS NULL OR last_state IN ('PENDING', 'APPROVED', 'AUTHORIZED', 'DECLINED', 'CANCELED')),
    CONSTRAINT terminal_authorization_last_final_ck CHECK ((last_state IS NULL) = (last_final IS NULL)),
    CONSTRAINT terminal_authorization_held_ck CHECK (
        held_reason IS NULL OR held_reason IN ('MISMATCH', 'UNKNOWN_STATE', 'ORDER_NOT_RECORDED'))
);

-- A seleção das verificações devidas, por próximo instante.
CREATE INDEX terminal_authorization_next_idx ON payments.terminal_authorization (next_check_at);

-- O apelido, o id do terminal e a criação nunca mudam, nem pelo dono: é contra o id gravado que a order é conferida.
CREATE FUNCTION payments.check_terminal_authorization_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.authorization_id IS DISTINCT FROM OLD.authorization_id
        OR NEW.terminal_alias IS DISTINCT FROM OLD.terminal_alias
        OR NEW.terminal_ref IS DISTINCT FROM OLD.terminal_ref
        OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Coluna fixa da pré-autorização no terminal (payments.terminal_authorization) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER terminal_authorization_update_checked
    BEFORE UPDATE
    ON payments.terminal_authorization
    FOR EACH ROW
EXECUTE FUNCTION payments.check_terminal_authorization_update();

CREATE TRIGGER terminal_authorization_never_deleted
    BEFORE DELETE
    ON payments.terminal_authorization
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();
