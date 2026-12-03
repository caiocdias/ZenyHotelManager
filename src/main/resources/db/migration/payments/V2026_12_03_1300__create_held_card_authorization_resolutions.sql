-- Resolução das pré-autorizações Smart POS seguras (M7 E30; RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- Só uma tabela nova (aditiva): a `api` anterior sobe com ela aplicada e não a lê. *Append-only*:
--
--   payments.held_card_authorization_resolution  a decisão sobre uma pré-autorização segura (confirmar o que a order
--                                                mostra ou encerrar com a prova de que nada ficou retido), a prova e
--                                                a situação a que ela levou; várias por pré-autorização, porque a que
--                                                volta a `AUTHORIZED` pode ficar segura de novo.
--
-- A marca de segura (`terminal_authorization.held_reason`) é limpa na mesma transação (a coluna não é fixa por
-- gatilho); a pré-autorização só muda pelas transições do domínio, e a intenção de captura pendente, pela falha.
-- Sem texto livre do provedor nem número de cartão: só ids, situações e o motivo do operador (a guarda de número de
-- cartão é da aplicação).
CREATE TABLE payments.held_card_authorization_resolution
(
    id                     UUID                     NOT NULL,
    authorization_id       UUID                     NOT NULL,
    action                 VARCHAR(10)              NOT NULL,
    hold_reason            VARCHAR(20)              NOT NULL,
    status_before          VARCHAR(10)              NOT NULL,
    status_after           VARCHAR(10)              NOT NULL,
    capture_intent_id      UUID,
    reconciliation_run_id  UUID                     NOT NULL,
    reconciliation_item_id UUID,
    reason                 VARCHAR(500)             NOT NULL,
    resolved_by            UUID                     NOT NULL,
    approved_by            UUID,
    resolved_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT held_card_authorization_resolution_pk PRIMARY KEY (id),
    CONSTRAINT held_card_authorization_resolution_authorization_fk FOREIGN KEY (authorization_id)
        REFERENCES payments.card_authorization (id),
    CONSTRAINT held_card_authorization_resolution_intent_fk FOREIGN KEY (capture_intent_id)
        REFERENCES payments.payment_intent (id),
    CONSTRAINT held_card_authorization_resolution_run_fk FOREIGN KEY (reconciliation_run_id)
        REFERENCES payments.reconciliation_run (id),
    CONSTRAINT held_card_authorization_resolution_item_fk FOREIGN KEY (reconciliation_item_id)
        REFERENCES payments.reconciliation_item (id),
    CONSTRAINT held_card_authorization_resolution_action_ck CHECK (action IN ('CONFIRMED', 'CLOSED')),
    CONSTRAINT held_card_authorization_resolution_hold_reason_ck CHECK (hold_reason IN ('MISMATCH',
        'UNKNOWN_STATE', 'ORDER_NOT_RECORDED')),
    CONSTRAINT held_card_authorization_resolution_status_ck CHECK (
        status_before IN ('PENDING', 'AUTHORIZED', 'EXPIRED')
            AND status_after IN ('AUTHORIZED', 'DECLINED', 'EXPIRED', 'CAPTURED', 'RELEASED')),
    -- A captura confirmada leva o item da prova.
    CONSTRAINT held_card_authorization_resolution_item_ck CHECK (
        status_after <> 'CAPTURED' OR reconciliation_item_id IS NOT NULL),
    CONSTRAINT held_card_authorization_resolution_reason_ck CHECK (length(btrim(reason)) BETWEEN 3 AND 500)
);

CREATE INDEX held_card_authorization_resolution_authorization_ix
    ON payments.held_card_authorization_resolution (authorization_id);

CREATE TRIGGER held_card_authorization_resolution_immutable
    BEFORE UPDATE OR DELETE
    ON payments.held_card_authorization_resolution
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.held_card_authorization_resolution
    FROM "${app_role}";
