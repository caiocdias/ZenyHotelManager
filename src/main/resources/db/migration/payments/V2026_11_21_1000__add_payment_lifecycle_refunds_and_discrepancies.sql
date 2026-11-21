-- Ciclo de vida da intenção, confirmação idempotente, devoluções e divergências (M7 E01, decisões D1 a D3 do plano;
-- RN-03, RNF-10). Aplica sobre a tabela com dados: as intenções anteriores (PENDING, SUCCEEDED e FAILED, estas com o
-- motivo em texto, e as do MANUAL com referência repetida) atravessam a migração intactas.
--
-- D1: a intenção ganha a situação EXPIRED (PENDING -> SUCCEEDED | FAILED | EXPIRED; nenhuma sai de um estado final,
-- pelo trigger payment_intent_settled_immutable, que já cobre EXPIRED), a validade expires_at escolhida por quem cria
-- a intenção (nula no MANUAL) e o instante expired_at, nunca antes da validade. O motivo de falha passa a ser só
-- código estável: o CHECK entra NOT VALID, sem reescrever nem recusar as linhas antigas.
--
-- D2: o endToEndId do Pix (a prova da confirmação) fica em coluna própria, com o padrão estrito do BCB, só na intenção
-- confirmada. A chave de confirmação é a referência dos provedores integrados, única por provedor; o MANUAL repete
-- referência por desenho (caução capturada em partes, autorização de 6 dígitos) e fica fora do índice.
ALTER TABLE payments.payment_intent
    ADD COLUMN expires_at    TIMESTAMP WITH TIME ZONE,
    ADD COLUMN expired_at    TIMESTAMP WITH TIME ZONE,
    ADD COLUMN end_to_end_id VARCHAR(32);

ALTER TABLE payments.payment_intent
    DROP CONSTRAINT payment_intent_status_ck,
    DROP CONSTRAINT payment_intent_outcome_ck;

ALTER TABLE payments.payment_intent
    ADD CONSTRAINT payment_intent_status_ck CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'EXPIRED')),
    ADD CONSTRAINT payment_intent_outcome_ck CHECK (
        (status = 'PENDING' AND succeeded_at IS NULL AND failed_at IS NULL AND failure_reason IS NULL
            AND expired_at IS NULL)
            OR (status = 'SUCCEEDED' AND succeeded_at IS NOT NULL AND failed_at IS NULL AND failure_reason IS NULL
            AND expired_at IS NULL)
            OR (status = 'FAILED' AND failed_at IS NOT NULL AND succeeded_at IS NULL AND failure_reason IS NOT NULL
            AND expired_at IS NULL)
            OR (status = 'EXPIRED' AND expired_at IS NOT NULL AND expires_at IS NOT NULL AND expired_at >= expires_at
            AND succeeded_at IS NULL AND failed_at IS NULL AND failure_reason IS NULL)),
    ADD CONSTRAINT payment_intent_expiry_ck CHECK (expires_at IS NULL OR
        (provider <> 'MANUAL' AND expires_at > created_at)),
    ADD CONSTRAINT payment_intent_end_to_end_ck CHECK (end_to_end_id IS NULL OR
        (status = 'SUCCEEDED' AND end_to_end_id ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'));

ALTER TABLE payments.payment_intent
    ADD CONSTRAINT payment_intent_failure_code_ck CHECK (failure_reason IS NULL OR
        failure_reason ~ '^[A-Z][A-Z0-9_]{0,39}$') NOT VALID;

CREATE UNIQUE INDEX payment_intent_provider_reference_uk ON payments.payment_intent (provider, provider_reference)
    WHERE provider <> 'MANUAL' AND provider_reference IS NOT NULL;

-- As colunas fixas da intenção não mudam, nem pelo dono (a situação e o resultado mudam só da pendente).
CREATE FUNCTION payments.check_payment_intent_fixed_columns() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.purpose IS DISTINCT FROM OLD.purpose
        OR NEW.target_type IS DISTINCT FROM OLD.target_type
        OR NEW.target_id IS DISTINCT FROM OLD.target_id
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.provider IS DISTINCT FROM OLD.provider
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.created_by IS DISTINCT FROM OLD.created_by
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'Coluna fixa da intenção de pagamento (payments.payment_intent) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_intent_fixed_columns
    BEFORE UPDATE
    ON payments.payment_intent
    FOR EACH ROW
EXECUTE FUNCTION payments.check_payment_intent_fixed_columns();

-- D2: as observações de pagamento que não casaram com a intenção, para a conciliação (E05). Fatos append-only, sem
-- texto livre do provedor: o motivo (kind, extensível pela E05 trocando o CHECK), o valor e o endToEndId observados e
-- o instante em que o servidor os recebeu.
CREATE TABLE payments.confirmation_discrepancy
(
    id                     UUID                     NOT NULL,
    intent_id              UUID                     NOT NULL,
    kind                   VARCHAR(40)              NOT NULL,
    observed_amount        NUMERIC(14, 2)           NOT NULL,
    observed_end_to_end_id VARCHAR(32)              NOT NULL,
    observed_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT confirmation_discrepancy_pk PRIMARY KEY (id),
    CONSTRAINT confirmation_discrepancy_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT confirmation_discrepancy_kind_ck CHECK (kind IN
        ('AMOUNT_MISMATCH', 'PAID_AFTER_EXPIRY', 'PAID_AFTER_FAILURE', 'DIFFERENT_END_TO_END_ID')),
    CONSTRAINT confirmation_discrepancy_amount_ck CHECK (observed_amount > 0),
    CONSTRAINT confirmation_discrepancy_end_to_end_ck CHECK (
        observed_end_to_end_id ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$')
);

CREATE INDEX confirmation_discrepancy_intent_idx ON payments.confirmation_discrepancy (intent_id, observed_at);

CREATE FUNCTION payments.refuse_change() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'Registros de payments.% não mudam nem são apagados', TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER confirmation_discrepancy_immutable
    BEFORE UPDATE OR DELETE
    ON payments.confirmation_discrepancy
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.confirmation_discrepancy FROM "${app_role}";

-- D3: a devolução como linha, com o estado "devolvida" derivado da soma das confirmadas (a intenção continua
-- SUCCEEDED). A referência idempotente é gerada pelo servidor ([a-z]{32}). A situação vai de REQUESTED a SUCCEEDED
-- ou FAILED e não muda mais; as colunas fixas nunca mudam; a linha nunca é apagada; e a soma das pedidas e
-- confirmadas de uma intenção nunca passa do valor confirmado dela. O papel da aplicação mantém UPDATE (a situação) e
-- DELETE (recusado pelo trigger, como na intenção).
CREATE TABLE payments.refund
(
    id           UUID                     NOT NULL,
    intent_id    UUID                     NOT NULL,
    amount       NUMERIC(14, 2)           NOT NULL,
    reference    VARCHAR(32)              NOT NULL,
    status       VARCHAR(20)              NOT NULL,
    failure_code VARCHAR(40),
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    succeeded_at TIMESTAMP WITH TIME ZONE,
    failed_at    TIMESTAMP WITH TIME ZONE,
    version      BIGINT                   NOT NULL,
    CONSTRAINT refund_pk PRIMARY KEY (id),
    CONSTRAINT refund_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT refund_reference_uk UNIQUE (reference),
    CONSTRAINT refund_amount_ck CHECK (amount > 0),
    CONSTRAINT refund_reference_ck CHECK (reference ~ '^[a-z]{32}$'),
    CONSTRAINT refund_status_ck CHECK (status IN ('REQUESTED', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT refund_outcome_ck CHECK (
        (status = 'REQUESTED' AND succeeded_at IS NULL AND failed_at IS NULL AND failure_code IS NULL)
            OR (status = 'SUCCEEDED' AND succeeded_at IS NOT NULL AND failed_at IS NULL AND failure_code IS NULL)
            OR (status = 'FAILED' AND failed_at IS NOT NULL AND succeeded_at IS NULL AND failure_code IS NOT NULL)),
    CONSTRAINT refund_failure_code_ck CHECK (failure_code IS NULL OR failure_code ~ '^[A-Z][A-Z0-9_]{0,39}$')
);

CREATE INDEX refund_intent_idx ON payments.refund (intent_id);

-- A devolução nasce pedida, só de uma intenção confirmada, e a soma das pedidas e confirmadas nunca passa do valor
-- confirmado. A trava consultiva por intenção enfileira duas devoluções da mesma intenção (a aplicação já as enfileira
-- pela trava da intenção; esta vale também para SQL direto).
CREATE FUNCTION payments.check_refund_insert() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    confirmed payments.payment_intent%ROWTYPE;
    committed NUMERIC(14, 2);
BEGIN
    IF NEW.status <> 'REQUESTED' THEN
        RAISE EXCEPTION 'Devolução nasce pedida (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtext('payments.refund:' || NEW.intent_id::text));
    SELECT * INTO confirmed FROM payments.payment_intent WHERE id = NEW.intent_id;
    IF confirmed.status IS DISTINCT FROM 'SUCCEEDED' THEN
        RAISE EXCEPTION 'Devolução só de intenção confirmada (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT COALESCE(sum(amount), 0) INTO committed FROM payments.refund
    WHERE intent_id = NEW.intent_id AND status IN ('REQUESTED', 'SUCCEEDED');
    IF committed + NEW.amount > confirmed.amount THEN
        RAISE EXCEPTION 'Devoluções acima do valor confirmado (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER refund_insert_checked
    BEFORE INSERT
    ON payments.refund
    FOR EACH ROW
EXECUTE FUNCTION payments.check_refund_insert();

-- Só REQUESTED -> SUCCEEDED | FAILED, e as colunas fixas nunca mudam, nem pelo dono.
CREATE FUNCTION payments.check_refund_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.intent_id IS DISTINCT FROM OLD.intent_id
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.reference IS DISTINCT FROM OLD.reference
        OR NEW.requested_at IS DISTINCT FROM OLD.requested_at THEN
        RAISE EXCEPTION 'Coluna fixa da devolução (payments.refund) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    IF OLD.status <> 'REQUESTED' OR NEW.status NOT IN ('SUCCEEDED', 'FAILED') THEN
        RAISE EXCEPTION 'Transição inválida da devolução (payments.refund)'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER refund_update_checked
    BEFORE UPDATE
    ON payments.refund
    FOR EACH ROW
EXECUTE FUNCTION payments.check_refund_update();

CREATE TRIGGER refund_never_deleted
    BEFORE DELETE
    ON payments.refund
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();
