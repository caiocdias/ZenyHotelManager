-- Cartão no terminal Smart POS pelo provedor (M7 E18, D1, D4 e D8 do plano; ARCHITECTURE §12 e §12.2).
--
-- payments.terminal_operation é a operação de terminal de uma intenção: uma por intenção (PK = FK da intenção). Guarda o
-- apelido que o cliente escolheu (terminal_alias, o que vai à card_transaction.terminal_id) e o id do terminal no
-- adquirente resolvido na criação da intenção (terminal_ref, o que o envio manda e a verificação confere): a
-- configuração repontada depois não muda a operação que já nasceu. Os dois, e a criação, nunca mudam. O resto é a
-- cadência da verificação pela consulta (next_check_at, checks, requested_at, como a de payments.pix_charge_check), a
-- última situação vista da order (last_state e last_final, nunca texto do provedor) e o motivo de a intenção estar
-- segura (held_reason: MISMATCH ou UNKNOWN_STATE), à espera da conciliação. Sem número de cartão: só apelido, id do
-- terminal e situação. A linha nasce com a intenção e nunca é apagada.
CREATE TABLE payments.terminal_operation
(
    intent_id      UUID                     NOT NULL,
    terminal_alias VARCHAR(32)              NOT NULL,
    terminal_ref   VARCHAR(64)              NOT NULL,
    next_check_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    checks         INTEGER                  NOT NULL,
    requested_at   TIMESTAMP WITH TIME ZONE,
    last_state     VARCHAR(20),
    last_final     BOOLEAN,
    held_reason    VARCHAR(20),
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT terminal_operation_pk PRIMARY KEY (intent_id),
    CONSTRAINT terminal_operation_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    -- O apelido do M3 (terminal_id da card_transaction): até 32 de [A-Z0-9_-], com no máximo 12 dígitos no total.
    CONSTRAINT terminal_operation_alias_ck CHECK (
        terminal_alias ~ '^[A-Z0-9_-]{1,32}$'
            AND length(regexp_replace(terminal_alias, '[^0-9]', '', 'g')) <= 12),
    CONSTRAINT terminal_operation_ref_ck CHECK (terminal_ref ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT terminal_operation_checks_ck CHECK (checks >= 0),
    CONSTRAINT terminal_operation_state_ck CHECK (
        last_state IS NULL OR last_state IN ('PENDING', 'APPROVED', 'DECLINED', 'CANCELED')),
    CONSTRAINT terminal_operation_last_final_ck CHECK ((last_state IS NULL) = (last_final IS NULL)),
    CONSTRAINT terminal_operation_held_ck CHECK (held_reason IS NULL OR held_reason IN ('MISMATCH', 'UNKNOWN_STATE'))
);

-- A seleção das verificações devidas, por próximo instante.
CREATE INDEX terminal_operation_next_idx ON payments.terminal_operation (next_check_at);

-- O apelido, o id do terminal e a criação nunca mudam, nem pelo dono: é contra o id gravado que a operação é conferida.
CREATE FUNCTION payments.check_terminal_operation_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.intent_id IS DISTINCT FROM OLD.intent_id
        OR NEW.terminal_alias IS DISTINCT FROM OLD.terminal_alias
        OR NEW.terminal_ref IS DISTINCT FROM OLD.terminal_ref
        OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Coluna fixa da operação de terminal (payments.terminal_operation) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER terminal_operation_update_checked
    BEFORE UPDATE
    ON payments.terminal_operation
    FOR EACH ROW
EXECUTE FUNCTION payments.check_terminal_operation_update();

CREATE TRIGGER terminal_operation_never_deleted
    BEFORE DELETE
    ON payments.terminal_operation
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();

-- Um pedido START_TERMINAL_OPERATION por intenção (D4): o índice recusa o segundo, e o enfileiramento repetido devolve
-- o mesmo pedido.
CREATE UNIQUE INDEX provider_request_terminal_uk ON payments.provider_request (payment_intent_id)
    WHERE operation = 'START_TERMINAL_OPERATION';

-- O id da order do adquirente (ORD + 1 a 32 letras maiúsculas ou dígitos) entra como formato explícito do id remoto do
-- pedido. O CHECK de payments.integration_call, append-only, é alargado na mesma versão (a coluna não muda).
ALTER TABLE payments.provider_request
    DROP CONSTRAINT provider_request_remote_ref_ck,
    ADD CONSTRAINT provider_request_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^ORD[0-9A-Z]{1,32}$');

ALTER TABLE payments.integration_call
    DROP CONSTRAINT integration_call_remote_ref_ck,
    ADD CONSTRAINT integration_call_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^ORD[0-9A-Z]{1,32}$');
